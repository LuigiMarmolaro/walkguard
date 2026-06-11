package com.walkguard.detection

import android.graphics.RectF
import kotlin.math.hypot

/** COCO-17 keypoint indices as produced by YOLOv8-pose. */
object Keypoints {
    const val NOSE = 0
    const val LEFT_SHOULDER = 5
    const val RIGHT_SHOULDER = 6
    const val LEFT_HIP = 11
    const val RIGHT_HIP = 12
    const val LEFT_KNEE = 13
    const val RIGHT_KNEE = 14
    const val LEFT_ANKLE = 15
    const val RIGHT_ANKLE = 16
    const val COUNT = 17

    const val MIN_CONF = 0.35f
}

/**
 * A detected person in upright frame pixel coordinates.
 * [keypoints] is a flat array of COUNT * 3 floats: x, y, confidence per joint.
 */
data class Detection(
    val box: RectF,
    val score: Float,
    val keypoints: FloatArray = FloatArray(Keypoints.COUNT * 3),
) {
    fun kpX(i: Int) = keypoints[i * 3]
    fun kpY(i: Int) = keypoints[i * 3 + 1]
    fun kpConf(i: Int) = keypoints[i * 3 + 2]

    override fun equals(other: Any?) = this === other
    override fun hashCode() = System.identityHashCode(this)
}

/**
 * Torso length in pixels: shoulder midpoint to hip midpoint. Falls back to a
 * single visible joint on either end; null if a whole end is missing.
 */
fun torsoLengthPx(kpts: FloatArray): Float? {
    val shoulders = midpoint(kpts, Keypoints.LEFT_SHOULDER, Keypoints.RIGHT_SHOULDER) ?: return null
    val hips = midpoint(kpts, Keypoints.LEFT_HIP, Keypoints.RIGHT_HIP) ?: return null
    return hypot(shoulders.first - hips.first, shoulders.second - hips.second)
}

private fun midpoint(kpts: FloatArray, a: Int, b: Int): Pair<Float, Float>? {
    val aOk = kpts[a * 3 + 2] >= Keypoints.MIN_CONF
    val bOk = kpts[b * 3 + 2] >= Keypoints.MIN_CONF
    return when {
        aOk && bOk -> (kpts[a * 3] + kpts[b * 3]) / 2f to (kpts[a * 3 + 1] + kpts[b * 3 + 1]) / 2f
        aOk -> kpts[a * 3] to kpts[a * 3 + 1]
        bOk -> kpts[b * 3] to kpts[b * 3 + 1]
        else -> null
    }
}

fun iou(a: RectF, b: RectF): Float {
    val left = maxOf(a.left, b.left)
    val top = maxOf(a.top, b.top)
    val right = minOf(a.right, b.right)
    val bottom = minOf(a.bottom, b.bottom)
    if (right <= left || bottom <= top) return 0f
    val inter = (right - left) * (bottom - top)
    val union = a.width() * a.height() + b.width() * b.height() - inter
    return if (union <= 0f) 0f else inter / union
}
