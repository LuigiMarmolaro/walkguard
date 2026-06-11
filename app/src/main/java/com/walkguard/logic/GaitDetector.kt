package com.walkguard.logic

import kotlin.math.sqrt

enum class GaitState { UNKNOWN, STATIONARY, WALKING }

/**
 * Detects whether a tracked person is walking from their leg keypoints.
 *
 * Input is the horizontal ankle (or knee) separation normalized by torso
 * length, which is scale-invariant: it oscillates strongly at gait frequency
 * for a walker and stays nearly constant for a standing person. The standard
 * deviation over a short window separates the two, with hysteresis so the
 * state does not flicker around the threshold.
 */
class GaitDetector {

    companion object {
        private const val WINDOW_NS = 1_800_000_000L
        private const val MIN_SAMPLES = 8
        private const val MIN_SPAN_NS = 800_000_000L
        private const val WALKING_STDDEV = 0.10f
        private const val STATIONARY_STDDEV = 0.06f
    }

    private data class Sample(val timeNs: Long, val value: Float)

    private val samples = ArrayDeque<Sample>()
    var state: GaitState = GaitState.UNKNOWN
        private set

    fun addSample(normalizedSeparation: Float, timeNs: Long) {
        samples.addLast(Sample(timeNs, normalizedSeparation))
        while (samples.isNotEmpty() && timeNs - samples.first().timeNs > WINDOW_NS) {
            samples.removeFirst()
        }
        state = classify()
    }

    private fun classify(): GaitState {
        if (samples.size < MIN_SAMPLES) return GaitState.UNKNOWN
        if (samples.last().timeNs - samples.first().timeNs < MIN_SPAN_NS) return GaitState.UNKNOWN

        var sum = 0.0
        for (s in samples) sum += s.value
        val mean = sum / samples.size
        var varSum = 0.0
        for (s in samples) {
            val d = s.value - mean
            varSum += d * d
        }
        val stddev = sqrt(varSum / samples.size).toFloat()

        return when {
            stddev > WALKING_STDDEV -> GaitState.WALKING
            stddev < STATIONARY_STDDEV -> GaitState.STATIONARY
            else -> if (state == GaitState.UNKNOWN) GaitState.UNKNOWN else state
        }
    }
}
