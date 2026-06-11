package com.walkguard.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Draws detection boxes for sighted testers/developers. Invisible to the
 * primary (blind) user; excluded from accessibility.
 */
class DebugOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class Box(
        val rect: RectF,
        val label: String,
        val isThreat: Boolean,
        /** Flat x,y pairs of confident keypoints, frame coordinates. */
        val points: FloatArray = FloatArray(0),
    )

    private var frameWidth = 1
    private var frameHeight = 1
    private var boxes: List<Box> = emptyList()

    private val safePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.GREEN
    }
    private val threatPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        color = Color.RED
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 36f
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }
    private val pointPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.YELLOW
    }

    fun update(frameWidth: Int, frameHeight: Int, boxes: List<Box>) {
        this.frameWidth = frameWidth.coerceAtLeast(1)
        this.frameHeight = frameHeight.coerceAtLeast(1)
        this.boxes = boxes
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Same center-crop mapping as PreviewView's default FILL_CENTER.
        val scale = maxOf(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
        val dx = (width - frameWidth * scale) / 2f
        val dy = (height - frameHeight * scale) / 2f
        for (box in boxes) {
            val r = RectF(
                box.rect.left * scale + dx,
                box.rect.top * scale + dy,
                box.rect.right * scale + dx,
                box.rect.bottom * scale + dy,
            )
            canvas.drawRect(r, if (box.isThreat) threatPaint else safePaint)
            canvas.drawText(box.label, r.left + 8f, r.top + 40f, textPaint)
            var i = 0
            while (i + 1 < box.points.size) {
                canvas.drawCircle(
                    box.points[i] * scale + dx,
                    box.points[i + 1] * scale + dy,
                    6f, pointPaint,
                )
                i += 2
            }
        }
    }
}
