package com.walkguard.logic

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Estimates whether the user is walking and how fast, from the step detector
 * (cadence * stride length). Falls back to accelerometer activity with an
 * assumed speed if the step detector is missing or its permission was denied.
 */
class WalkSensor(context: Context) : SensorEventListener {

    companion object {
        private const val STRIDE_M = 0.70f
        private const val FALLBACK_WALK_SPEED_MPS = 1.2f
        private const val STEP_TIMEOUT_MS = 1600L
        private const val CADENCE_WINDOW = 6
        private const val ACCEL_WALK_THRESHOLD = 0.6f // m/s^2 of dynamic acceleration
    }

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val stepDetector = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val stepTimesMs = ArrayDeque<Long>()
    private var gravityEma = 9.81f
    private var activityEma = 0f

    fun start() {
        stepDetector?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        accelerometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        synchronized(stepTimesMs) { stepTimesMs.clear() }
        activityEma = 0f
    }

    private val stepWalking: Boolean
        get() {
            val now = SystemClock.elapsedRealtime()
            synchronized(stepTimesMs) {
                if (stepTimesMs.size < 3) return false
                if (now - stepTimesMs.last() > STEP_TIMEOUT_MS) return false
                return true
            }
        }

    private val accelWalking: Boolean
        get() = activityEma > ACCEL_WALK_THRESHOLD

    val isWalking: Boolean
        get() = stepWalking || accelWalking

    /** Estimated forward speed in m/s; 0 when not walking. */
    val speedMps: Float
        get() {
            if (stepWalking) {
                val intervals = synchronized(stepTimesMs) {
                    stepTimesMs.toList().zipWithNext { a, b -> (b - a).toFloat() }
                }
                val valid = intervals.filter { it in 200f..1500f }
                if (valid.isNotEmpty()) {
                    val medianMs = valid.sorted()[valid.size / 2]
                    return (STRIDE_M * 1000f / medianMs).coerceIn(0.4f, 2.2f)
                }
                return FALLBACK_WALK_SPEED_MPS
            }
            return if (accelWalking) FALLBACK_WALK_SPEED_MPS else 0f
        }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_STEP_DETECTOR -> {
                val now = SystemClock.elapsedRealtime()
                synchronized(stepTimesMs) {
                    stepTimesMs.addLast(now)
                    while (stepTimesMs.size > CADENCE_WINDOW) stepTimesMs.removeFirst()
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val mag = sqrt(
                    event.values[0] * event.values[0] +
                        event.values[1] * event.values[1] +
                        event.values[2] * event.values[2],
                )
                gravityEma += 0.02f * (mag - gravityEma)
                activityEma += 0.05f * (abs(mag - gravityEma) - activityEma)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
