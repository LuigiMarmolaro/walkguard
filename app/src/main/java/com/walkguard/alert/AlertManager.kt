package com.walkguard.alert

import android.content.Context
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import com.walkguard.logic.Threat
import com.walkguard.logic.ThreatLevel
import java.util.Locale
import kotlin.math.roundToInt

/**
 * All user feedback is non-visual: speech plus distinct vibration patterns.
 * Urgent and warning alerts are rate-limited separately so urgent alerts can
 * always interrupt.
 */
class AlertManager(context: Context) : TextToSpeech.OnInitListener {

    companion object {
        private const val URGENT_REPEAT_MS = 1500L
        private const val WARNING_REPEAT_MS = 3000L
        private const val CLEAR_AFTER_MS = 2500L
    }

    private val tts = TextToSpeech(context.applicationContext, this)

    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

    @Volatile
    private var ready = false
    private var lastUrgentMs = 0L
    private var lastWarningMs = 0L
    private var lastAlertMs = 0L
    private var alerting = false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.getDefault()
            tts.setSpeechRate(1.15f)
            ready = true
        }
    }

    /** General announcements (start/stop, errors). Queued behind any alert. */
    fun announce(text: String) {
        if (ready) tts.speak(text, TextToSpeech.QUEUE_ADD, null, "announce")
    }

    fun onThreat(threat: Threat) {
        val now = SystemClock.elapsedRealtime()
        when (threat.level) {
            ThreatLevel.URGENT -> {
                if (now - lastUrgentMs < URGENT_REPEAT_MS) return
                lastUrgentMs = now
                lastAlertMs = now
                alerting = true
                vibrator.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0, 350, 100, 350), -1),
                )
                if (ready) {
                    tts.speak(
                        "Stop! Person ${spokenDistance(threat.distanceM)} ahead",
                        TextToSpeech.QUEUE_FLUSH, null, "urgent",
                    )
                }
            }

            ThreatLevel.WARNING -> {
                if (now - lastWarningMs < WARNING_REPEAT_MS) return
                if (now - lastUrgentMs < URGENT_REPEAT_MS) return
                lastWarningMs = now
                lastAlertMs = now
                alerting = true
                vibrator.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0, 120, 80, 120), -1),
                )
                if (ready) {
                    tts.speak(
                        "Person ahead, ${spokenDistance(threat.distanceM)}",
                        TextToSpeech.QUEUE_ADD, null, "warning",
                    )
                }
            }

            ThreatLevel.NONE -> {
                if (alerting && now - lastAlertMs > CLEAR_AFTER_MS) {
                    alerting = false
                    vibrator.vibrate(
                        VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE),
                    )
                    if (ready) tts.speak("Path clear", TextToSpeech.QUEUE_ADD, null, "clear")
                }
            }
        }
    }

    private fun spokenDistance(meters: Float): String {
        val rounded = meters.roundToInt().coerceAtLeast(1)
        return if (rounded == 1) "one meter" else "$rounded meters"
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }
}
