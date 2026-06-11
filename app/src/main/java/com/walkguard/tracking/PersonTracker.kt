package com.walkguard.tracking

import android.graphics.RectF
import com.walkguard.detection.Detection
import com.walkguard.detection.Keypoints
import com.walkguard.detection.iou
import com.walkguard.detection.torsoLengthPx
import com.walkguard.logic.GaitDetector
import com.walkguard.logic.GaitState
import kotlin.math.abs

/** Which way the person's body is oriented relative to the camera. */
enum class Facing { TOWARD, AWAY, UNKNOWN }

/** One person followed across frames, with distance, gait and pose history. */
class Track(val id: Int, detection: Detection, distance: Float, timeNs: Long) {

    private data class Sample(val timeNs: Long, val distance: Float)

    companion object {
        private const val BOX_SMOOTHING = 0.45f
        private const val KPT_SMOOTHING = 0.5f
        private const val DISTANCE_SMOOTHING = 0.35f
        private const val WINDOW_NS = 1_500_000_000L  // regression window
        private const val MIN_SPAN_NS = 400_000_000L  // need this much history for a speed
        private const val MIN_SAMPLES = 5
        private const val MIN_TORSO_PX = 8f
        // Shoulders closer together than this fraction of torso length means
        // the person is seen from the side — orientation is ambiguous.
        private const val SIDEWAYS_RATIO = 0.25f
    }

    val box = RectF(detection.box)

    /** EMA-smoothed keypoints; confidence reflects the latest detection. */
    val keypoints = detection.keypoints.copyOf()

    var smoothedDistance = distance
        private set
    var lastSeenNs = timeNs
        private set
    private val firstSeenNs = timeNs
    private val samples = ArrayDeque<Sample>().apply { addLast(Sample(timeNs, distance)) }
    private val gaitDetector = GaitDetector()

    init {
        feedGait(detection, timeNs)
    }

    val ageNs: Long get() = lastSeenNs - firstSeenNs

    fun update(detection: Detection, distance: Float, timeNs: Long) {
        val newBox = detection.box
        box.left += BOX_SMOOTHING * (newBox.left - box.left)
        box.top += BOX_SMOOTHING * (newBox.top - box.top)
        box.right += BOX_SMOOTHING * (newBox.right - box.right)
        box.bottom += BOX_SMOOTHING * (newBox.bottom - box.bottom)

        val k = detection.keypoints
        for (i in 0 until Keypoints.COUNT) {
            val newConf = k[i * 3 + 2]
            if (newConf >= 0.2f) {
                if (keypoints[i * 3 + 2] >= 0.2f) {
                    keypoints[i * 3] += KPT_SMOOTHING * (k[i * 3] - keypoints[i * 3])
                    keypoints[i * 3 + 1] += KPT_SMOOTHING * (k[i * 3 + 1] - keypoints[i * 3 + 1])
                } else {
                    keypoints[i * 3] = k[i * 3]
                    keypoints[i * 3 + 1] = k[i * 3 + 1]
                }
            }
            keypoints[i * 3 + 2] = newConf
        }

        smoothedDistance += DISTANCE_SMOOTHING * (distance - smoothedDistance)
        lastSeenNs = timeNs
        samples.addLast(Sample(timeNs, smoothedDistance))
        while (samples.isNotEmpty() && timeNs - samples.first().timeNs > WINDOW_NS) {
            samples.removeFirst()
        }
        feedGait(detection, timeNs)
    }

    /** Gait runs on raw (unsmoothed) keypoints so the oscillation survives. */
    private fun feedGait(detection: Detection, timeNs: Long) {
        val torso = torsoLengthPx(detection.keypoints) ?: return
        if (torso < MIN_TORSO_PX) return
        val separation =
            jointSeparationX(detection.keypoints, Keypoints.LEFT_ANKLE, Keypoints.RIGHT_ANKLE)
                ?: jointSeparationX(detection.keypoints, Keypoints.LEFT_KNEE, Keypoints.RIGHT_KNEE)
                ?: return
        gaitDetector.addSample(separation / torso, timeNs)
    }

    val gait: GaitState get() = gaitDetector.state

    /**
     * Body orientation from shoulder ordering: a person facing the camera has
     * their left shoulder on the image's right side.
     */
    val facing: Facing
        get() {
            val lConf = keypoints[Keypoints.LEFT_SHOULDER * 3 + 2]
            val rConf = keypoints[Keypoints.RIGHT_SHOULDER * 3 + 2]
            if (lConf < Keypoints.MIN_CONF || rConf < Keypoints.MIN_CONF) return Facing.UNKNOWN
            val torso = torsoLengthPx(keypoints) ?: return Facing.UNKNOWN
            val dx = keypoints[Keypoints.LEFT_SHOULDER * 3] - keypoints[Keypoints.RIGHT_SHOULDER * 3]
            if (abs(dx) < SIDEWAYS_RATIO * torso) return Facing.UNKNOWN
            return if (dx > 0) Facing.TOWARD else Facing.AWAY
        }

    private fun jointSeparationX(kpts: FloatArray, a: Int, b: Int): Float? {
        if (kpts[a * 3 + 2] < Keypoints.MIN_CONF || kpts[b * 3 + 2] < Keypoints.MIN_CONF) return null
        return abs(kpts[a * 3] - kpts[b * 3])
    }

    /**
     * How fast this person and the camera are getting closer, in m/s.
     * Positive = closing. Least-squares slope over the recent distance history;
     * returns 0 until there is enough history to be trustworthy.
     */
    fun closingSpeedMps(): Float {
        if (samples.size < MIN_SAMPLES) return 0f
        if (samples.last().timeNs - samples.first().timeNs < MIN_SPAN_NS) return 0f
        val t0 = samples.first().timeNs
        var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (s in samples) {
            val x = (s.timeNs - t0) / 1e9
            val y = s.distance.toDouble()
            sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        val n = samples.size
        val denom = n * sxx - sx * sx
        if (denom < 1e-9) return 0f
        val slope = (n * sxy - sx * sy) / denom
        return (-slope).toFloat()
    }
}

/** Greedy IoU tracker — sufficient for a handful of pedestrians per frame. */
class PersonTracker {

    companion object {
        private const val MATCH_IOU = 0.25f
        private const val DROP_AFTER_NS = 700_000_000L
    }

    private var nextId = 1
    private val tracks = mutableListOf<Track>()

    /**
     * Matches detections to existing tracks and returns the tracks visible in
     * this frame. [distances] must be parallel to [detections].
     */
    fun update(detections: List<Detection>, distances: List<Float>, timeNs: Long): List<Track> {
        tracks.removeAll { timeNs - it.lastSeenNs > DROP_AFTER_NS }

        data class Pairing(val track: Track, val detIndex: Int, val iou: Float)

        val pairings = ArrayList<Pairing>()
        for (track in tracks) {
            for (i in detections.indices) {
                val overlap = iou(track.box, detections[i].box)
                if (overlap >= MATCH_IOU) pairings.add(Pairing(track, i, overlap))
            }
        }
        pairings.sortByDescending { it.iou }

        val usedTracks = HashSet<Int>()
        val usedDets = HashSet<Int>()
        val visible = ArrayList<Track>()
        for (p in pairings) {
            if (p.track.id in usedTracks || p.detIndex in usedDets) continue
            usedTracks.add(p.track.id)
            usedDets.add(p.detIndex)
            p.track.update(detections[p.detIndex], distances[p.detIndex], timeNs)
            visible.add(p.track)
        }

        for (i in detections.indices) {
            if (i in usedDets) continue
            val track = Track(nextId++, detections[i], distances[i], timeNs)
            tracks.add(track)
            visible.add(track)
        }
        return visible
    }

    fun reset() {
        tracks.clear()
    }
}
