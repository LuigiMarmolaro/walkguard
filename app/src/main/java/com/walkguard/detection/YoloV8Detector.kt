package com.walkguard.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs a YOLOv8-pose TFLite model and returns person detections with COCO-17
 * keypoints.
 *
 * Expects the standard Ultralytics export: input [1, 320, 320, 3] float,
 * output [1, 56, N] where channels are xywh (0..3), person confidence (4) and
 * 17 keypoints * (x, y, conf) (5..55). TFLite exports emit normalized
 * coordinates; pixel-space exports are detected and handled too.
 */
class YoloV8Detector(
    context: Context,
    modelAsset: String = "yolov8n-pose_float16.tflite",
) : AutoCloseable {

    companion object {
        private const val TAG = "YoloV8Detector"
        const val INPUT_SIZE = 320
        private const val SCORE_THRESHOLD = 0.40f
        private const val NMS_IOU = 0.45f
        private const val CONF_CHANNEL = 4
        private const val KPT_CHANNEL = 5
    }

    private var gpuDelegate: GpuDelegate? = null
    private val interpreter: Interpreter
    private val numChannels: Int
    private val numAnchors: Int
    private val output: Array<Array<FloatArray>>

    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())
    private val letterboxBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
    private val letterboxCanvas = Canvas(letterboxBitmap)
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    init {
        val bytes = context.assets.open(modelAsset).use { it.readBytes() }
        val modelBuffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        modelBuffer.put(bytes)
        modelBuffer.rewind()

        val options = Interpreter.Options()
        try {
            val compat = CompatibilityList()
            if (compat.isDelegateSupportedOnThisDevice) {
                gpuDelegate = GpuDelegate(compat.bestOptionsForThisDevice)
                options.addDelegate(gpuDelegate)
            } else {
                options.setNumThreads(4)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GPU delegate unavailable, using CPU", t)
            gpuDelegate = null
            options.setNumThreads(4)
        }

        interpreter = try {
            Interpreter(modelBuffer, options)
        } catch (t: Throwable) {
            // GPU delegate can fail at interpreter creation for unsupported ops.
            Log.w(TAG, "Falling back to CPU interpreter", t)
            gpuDelegate?.close()
            gpuDelegate = null
            Interpreter(modelBuffer, Interpreter.Options().setNumThreads(4))
        }

        val outShape = interpreter.getOutputTensor(0).shape() // [1, 56, N]
        numChannels = outShape[1]
        numAnchors = outShape[2]
        require(numChannels >= KPT_CHANNEL + Keypoints.COUNT * 3) {
            "Expected a YOLOv8-pose model (56 channels), got $numChannels"
        }
        output = Array(1) { Array(numChannels) { FloatArray(numAnchors) } }
    }

    /** Detects persons in an upright frame. Coordinates are frame pixels. */
    fun detect(frame: Bitmap): List<Detection> {
        val scale = minOf(
            INPUT_SIZE.toFloat() / frame.width,
            INPUT_SIZE.toFloat() / frame.height,
        )
        val padX = (INPUT_SIZE - frame.width * scale) / 2f
        val padY = (INPUT_SIZE - frame.height * scale) / 2f

        letterboxCanvas.drawColor(Color.BLACK)
        letterboxCanvas.drawBitmap(
            frame, null,
            RectF(padX, padY, padX + frame.width * scale, padY + frame.height * scale),
            paint,
        )

        letterboxBitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        inputBuffer.rewind()
        for (p in pixels) {
            inputBuffer.putFloat(((p shr 16) and 0xFF) / 255f)
            inputBuffer.putFloat(((p shr 8) and 0xFF) / 255f)
            inputBuffer.putFloat((p and 0xFF) / 255f)
        }
        inputBuffer.rewind()

        interpreter.run(inputBuffer, output)

        val out = output[0]
        var maxCoord = 0f
        for (i in 0 until numAnchors) if (out[2][i] > maxCoord) maxCoord = out[2][i]
        val coordScale = if (maxCoord <= 2f) INPUT_SIZE.toFloat() else 1f

        fun toFrameX(x: Float) = (x * coordScale - padX) / scale
        fun toFrameY(y: Float) = (y * coordScale - padY) / scale

        val candidates = ArrayList<Detection>()
        for (i in 0 until numAnchors) {
            val score = out[CONF_CHANNEL][i]
            if (score < SCORE_THRESHOLD) continue
            val cx = out[0][i] * coordScale
            val cy = out[1][i] * coordScale
            val w = out[2][i] * coordScale
            val h = out[3][i] * coordScale
            val box = RectF(
                ((cx - w / 2f - padX) / scale).coerceIn(0f, frame.width.toFloat()),
                ((cy - h / 2f - padY) / scale).coerceIn(0f, frame.height.toFloat()),
                ((cx + w / 2f - padX) / scale).coerceIn(0f, frame.width.toFloat()),
                ((cy + h / 2f - padY) / scale).coerceIn(0f, frame.height.toFloat()),
            )
            if (box.width() < 2f || box.height() < 2f) continue

            val kpts = FloatArray(Keypoints.COUNT * 3)
            for (k in 0 until Keypoints.COUNT) {
                kpts[k * 3] = toFrameX(out[KPT_CHANNEL + k * 3][i])
                kpts[k * 3 + 1] = toFrameY(out[KPT_CHANNEL + k * 3 + 1][i])
                kpts[k * 3 + 2] = out[KPT_CHANNEL + k * 3 + 2][i]
            }
            candidates.add(Detection(box, score, kpts))
        }
        return nms(candidates)
    }

    private fun nms(detections: List<Detection>): List<Detection> {
        val sorted = detections.sortedByDescending { it.score }.toMutableList()
        val kept = ArrayList<Detection>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            kept.add(best)
            sorted.removeAll { iou(it.box, best.box) > NMS_IOU }
        }
        return kept
    }

    override fun close() {
        interpreter.close()
        gpuDelegate?.close()
    }
}
