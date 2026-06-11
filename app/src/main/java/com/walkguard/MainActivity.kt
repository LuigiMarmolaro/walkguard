package com.walkguard

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.walkguard.alert.AlertManager
import com.walkguard.detection.Keypoints
import com.walkguard.detection.YoloV8Detector
import com.walkguard.logic.CollisionAnalyzer
import com.walkguard.logic.DistanceEstimator
import com.walkguard.logic.GaitState
import com.walkguard.logic.ThreatLevel
import com.walkguard.logic.WalkSensor
import com.walkguard.tracking.Facing
import com.walkguard.tracking.PersonTracker
import com.walkguard.ui.DebugOverlay
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "WalkGuard"
        // Fallback when lens intrinsics are unavailable: assumes a typical
        // phone main camera (~58 degrees vertical FOV in portrait).
        private const val FALLBACK_FOCAL_FACTOR = 0.9f
    }

    private lateinit var previewView: PreviewView
    private lateinit var debugOverlay: DebugOverlay
    private lateinit var statusText: TextView
    private lateinit var toggleButton: Button

    private lateinit var alerts: AlertManager
    private lateinit var walkSensor: WalkSensor
    private val tracker = PersonTracker()
    private val analyzer = CollisionAnalyzer()

    private lateinit var analysisExecutor: ExecutorService
    private var detector: YoloV8Detector? = null
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile
    private var running = false

    // Lens intrinsics, read once after the camera binds.
    @Volatile
    private var focalMm: Float? = null
    @Volatile
    private var sensorWidthMm: Float? = null
    @Volatile
    private var sensorHeightMm: Float? = null
    private var estimator: DistanceEstimator? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants[Manifest.permission.CAMERA] == true) {
                startGuidance()
            } else {
                alerts.announce(getString(R.string.camera_permission_needed))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        debugOverlay = findViewById(R.id.debugOverlay)
        statusText = findViewById(R.id.statusText)
        toggleButton = findViewById(R.id.toggleButton)

        alerts = AlertManager(this)
        walkSensor = WalkSensor(this)
        analysisExecutor = Executors.newSingleThreadExecutor()

        toggleButton.setOnClickListener {
            if (running) stopGuidance() else requestPermissionsAndStart()
        }
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 29) {
            needed.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startGuidance() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startGuidance() {
        if (running) return
        running = true
        tracker.reset()
        walkSensor.start()
        toggleButton.text = getString(R.string.stop_guidance)
        statusText.text = getString(R.string.status_running)

        // Load the model off the main thread, then bind the camera.
        analysisExecutor.execute {
            if (detector == null) {
                detector = try {
                    YoloV8Detector(this)
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to load model", t)
                    null
                }
            }
            runOnUiThread {
                if (!running) return@runOnUiThread
                if (detector == null) {
                    alerts.announce(getString(R.string.model_missing))
                    stopGuidance()
                } else {
                    bindCamera()
                    alerts.announce(
                        "Guidance started. Hold your phone upright with the camera facing forward.",
                    )
                }
            }
        }
    }

    private fun stopGuidance() {
        if (!running) return
        running = false
        walkSensor.stop()
        cameraProvider?.unbindAll()
        toggleButton.text = getString(R.string.start_guidance)
        statusText.text = getString(R.string.status_idle)
        debugOverlay.update(1, 1, emptyList())
        alerts.announce("Guidance stopped.")
    }

    private fun bindCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(analysisExecutor) { proxy -> processFrame(proxy) }

            provider.unbindAll()
            try {
                val camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
                )
                readLensIntrinsics(camera)
            } catch (t: Throwable) {
                Log.e(TAG, "Camera bind failed", t)
                alerts.announce("Could not start the camera.")
                stopGuidance()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun readLensIntrinsics(camera: Camera) {
        try {
            val info = Camera2CameraInfo.from(camera.cameraInfo)
            focalMm = info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS,
            )?.firstOrNull()
            val size = info.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE,
            )
            sensorWidthMm = size?.width
            sensorHeightMm = size?.height
        } catch (t: Throwable) {
            Log.w(TAG, "Lens intrinsics unavailable, using FOV fallback", t)
        }
    }

    private fun obtainEstimator(frameWidth: Int, frameHeight: Int, rotationDegrees: Int): DistanceEstimator {
        estimator?.let { return it }
        val f = focalMm
        val sw = sensorWidthMm
        val sh = sensorHeightMm
        val created = if (f != null && sw != null && sh != null && sw > 0 && sh > 0) {
            // For 90/270 rotations the upright frame's vertical axis maps onto
            // the sensor's horizontal axis, and vice versa.
            val rotated = rotationDegrees == 90 || rotationDegrees == 270
            val focalPxY = f * frameHeight / (if (rotated) sw else sh)
            val focalPxX = f * frameWidth / (if (rotated) sh else sw)
            DistanceEstimator(focalPxX, focalPxY, frameWidth, frameHeight)
        } else {
            val focalPx = frameHeight * FALLBACK_FOCAL_FACTOR
            DistanceEstimator(focalPx, focalPx, frameWidth, frameHeight)
        }
        estimator = created
        return created
    }

    private fun processFrame(proxy: ImageProxy) {
        proxy.use {
            val det = detector
            if (!running || det == null) return

            val rotation = proxy.imageInfo.rotationDegrees
            val frame = rgbaToUprightBitmap(proxy, rotation)
            val est = obtainEstimator(frame.width, frame.height, rotation)

            val detections = det.detect(frame)
            val timeNs = SystemClock.elapsedRealtimeNanos()
            val distances = detections.map { est.distanceMeters(it) }
            val tracks = tracker.update(detections, distances, timeNs)

            val isWalking = walkSensor.isWalking
            val userSpeed = walkSensor.speedMps
            val threat = analyzer.assess(tracks, userSpeed, isWalking, est)

            val boxes = tracks.map { track ->
                val closing = track.closingSpeedMps()
                val gait = when (track.gait) {
                    GaitState.WALKING -> "walk"
                    GaitState.STATIONARY -> "still"
                    GaitState.UNKNOWN -> "?"
                }
                val facing = when (track.facing) {
                    Facing.TOWARD -> ">me"
                    Facing.AWAY -> "<away"
                    Facing.UNKNOWN -> ""
                }
                val points = ArrayList<Float>(Keypoints.COUNT * 2)
                for (k in 0 until Keypoints.COUNT) {
                    if (track.keypoints[k * 3 + 2] >= Keypoints.MIN_CONF) {
                        points.add(track.keypoints[k * 3])
                        points.add(track.keypoints[k * 3 + 1])
                    }
                }
                DebugOverlay.Box(
                    rect = track.box,
                    label = "#%d %.1fm %+.1fm/s %s%s"
                        .format(track.id, track.smoothedDistance, closing, gait, facing),
                    isThreat = threat.level != ThreatLevel.NONE &&
                        track.smoothedDistance <= threat.distanceM + 0.01f,
                    points = points.toFloatArray(),
                )
            }
            val status = buildString {
                append(if (isWalking) "walking %.1f m/s".format(userSpeed) else "standing")
                append("  |  persons: ${tracks.size}")
                if (threat.level != ThreatLevel.NONE) {
                    append("  |  ${threat.level} %.1fm ttc %.1fs".format(threat.distanceM, threat.ttcS))
                }
            }

            runOnUiThread {
                if (!running) return@runOnUiThread
                alerts.onThreat(threat)
                statusText.text = status
                debugOverlay.update(frame.width, frame.height, boxes)
            }
        }
    }

    /** RGBA_8888 ImageProxy -> upright ARGB bitmap, handling row stride and rotation. */
    private fun rgbaToUprightBitmap(proxy: ImageProxy, rotationDegrees: Int): Bitmap {
        val plane = proxy.planes[0]
        val rowStridePx = plane.rowStride / plane.pixelStride
        var bitmap = Bitmap.createBitmap(rowStridePx, proxy.height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(plane.buffer)
        if (rowStridePx != proxy.width) {
            bitmap = Bitmap.createBitmap(bitmap, 0, 0, proxy.width, proxy.height)
        }
        if (rotationDegrees != 0) {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
        return bitmap
    }

    override fun onDestroy() {
        super.onDestroy()
        stopGuidance()
        analysisExecutor.shutdown()
        detector?.close()
        detector = null
        alerts.shutdown()
    }
}
