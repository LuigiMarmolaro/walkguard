package com.walkguard.logic

import com.walkguard.tracking.Facing
import com.walkguard.tracking.Track
import kotlin.math.abs

enum class ThreatLevel { NONE, WARNING, URGENT }

data class Threat(
    val level: ThreatLevel,
    val distanceM: Float,
    val ttcS: Float,
) {
    companion object {
        val NONE = Threat(ThreatLevel.NONE, Float.MAX_VALUE, Float.MAX_VALUE)
    }
}

/**
 * Decides whether any tracked person is a collision risk.
 *
 * A person walking toward the user is assumed to be a sighted pedestrian who
 * will step aside, and is ignored by design. The primary evidence is the
 * person's own gait and body orientation read from pose keypoints:
 *
 *  - no gait              -> stationary -> obstacle
 *  - gait, facing camera  -> walking toward the user -> ignored
 *  - gait, back turned    -> user is overtaking someone who cannot see them
 *                            -> treated as an obstacle
 *
 * When the legs are occluded or orientation is ambiguous, falls back to the
 * kinematic rule: a stationary person closes at about the user's own walking
 * speed, an approaching walker closes clearly faster.
 *
 * No warnings are produced while the user stands still — without the user's
 * own motion there is no collision risk by definition.
 */
class CollisionAnalyzer {

    companion object {
        /** Person must be inside this half-width corridor ahead to be a threat. */
        private const val CORRIDOR_HALF_WIDTH_M = 0.8f

        /** Fallback rule: closing faster than user speed by this margin => approaching walker. */
        private const val APPROACHING_MARGIN_MPS = 0.55f

        /** Below this closing speed nothing is converging — ignore. */
        private const val MIN_CLOSING_MPS = 0.25f

        private const val WARNING_TTC_S = 4.0f
        private const val URGENT_TTC_S = 1.8f
        private const val WARNING_MAX_DISTANCE_M = 7f
        private const val URGENT_MAX_DISTANCE_M = 2.0f
        private const val MIN_TRACK_AGE_NS = 600_000_000L
    }

    fun assess(
        tracks: List<Track>,
        userSpeedMps: Float,
        userIsWalking: Boolean,
        estimator: DistanceEstimator,
    ): Threat {
        if (!userIsWalking) return Threat.NONE

        var worst = Threat.NONE
        for (track in tracks) {
            if (track.ageNs < MIN_TRACK_AGE_NS) continue

            val closing = track.closingSpeedMps()
            if (closing < MIN_CLOSING_MPS) continue

            if (isApproachingWalker(track, closing, userSpeedMps)) continue

            val distance = track.smoothedDistance
            if (abs(estimator.lateralOffsetMeters(track.box, distance)) > CORRIDOR_HALF_WIDTH_M) continue

            val ttc = distance / closing
            val level = when {
                ttc < URGENT_TTC_S || distance < URGENT_MAX_DISTANCE_M -> ThreatLevel.URGENT
                ttc < WARNING_TTC_S && distance < WARNING_MAX_DISTANCE_M -> ThreatLevel.WARNING
                else -> ThreatLevel.NONE
            }
            if (level == ThreatLevel.NONE) continue

            val moreSevere = level.ordinal > worst.level.ordinal ||
                (level == worst.level && distance < worst.distanceM)
            if (moreSevere) worst = Threat(level, distance, ttc)
        }
        return worst
    }

    private fun isApproachingWalker(track: Track, closing: Float, userSpeedMps: Float): Boolean {
        // Fallback when pose evidence is inconclusive: the person's own ground
        // speed along our path is roughly closing speed minus our speed.
        val kinematicSaysApproaching = closing - userSpeedMps > APPROACHING_MARGIN_MPS
        return when (track.gait) {
            GaitState.WALKING -> when (track.facing) {
                Facing.TOWARD -> true
                Facing.AWAY -> false // overtaking someone who cannot see the user
                Facing.UNKNOWN -> kinematicSaysApproaching
            }
            GaitState.STATIONARY -> false
            GaitState.UNKNOWN -> kinematicSaysApproaching
        }
    }
}
