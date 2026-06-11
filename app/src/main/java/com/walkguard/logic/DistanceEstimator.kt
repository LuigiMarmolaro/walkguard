package com.walkguard.logic

import android.graphics.RectF
import com.walkguard.detection.Detection
import com.walkguard.detection.torsoLengthPx

/**
 * Monocular distance estimation using the pinhole model:
 * distance = focal_px * real_size / size_px.
 *
 * The primary measuring stick is the skeletal torso length (shoulder midpoint
 * to hip midpoint): it is visible even when feet are out of frame, unaffected
 * by raised arms or gait spread, and valid for seated people. When the torso
 * keypoints are not confident, falls back to bounding-box height against an
 * average standing height, or box width when the box is clipped at the frame
 * edge.
 */
class DistanceEstimator(
    private val focalPxX: Float,
    private val focalPxY: Float,
    private val frameWidth: Int,
    private val frameHeight: Int,
) {
    companion object {
        const val TORSO_M = 0.50f
        const val PERSON_HEIGHT_M = 1.70f
        const val PERSON_WIDTH_M = 0.50f
        private const val MIN_TORSO_PX = 4f
    }

    fun distanceMeters(detection: Detection): Float {
        val torsoPx = torsoLengthPx(detection.keypoints)
        val distance = if (torsoPx != null && torsoPx > MIN_TORSO_PX) {
            focalPxY * TORSO_M / torsoPx
        } else {
            fromBox(detection.box)
        }
        return distance.coerceIn(0.3f, 50f)
    }

    private fun fromBox(box: RectF): Float {
        val clippedBottom = box.bottom > frameHeight * 0.97f
        val clippedTop = box.top < frameHeight * 0.03f
        return if ((clippedBottom || clippedTop) && box.width() > 1f) {
            focalPxX * PERSON_WIDTH_M / box.width()
        } else {
            focalPxY * PERSON_HEIGHT_M / box.height()
        }
    }

    /** Sideways offset of the person from the camera axis at [distance], in meters. */
    fun lateralOffsetMeters(box: RectF, distance: Float): Float =
        (box.centerX() - frameWidth / 2f) / focalPxX * distance
}
