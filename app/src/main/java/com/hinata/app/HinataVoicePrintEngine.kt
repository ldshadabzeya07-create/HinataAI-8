package com.hinata.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Shared Live Speech Telemetry & Wake Diagnostics State (v41.0).
 * Lightweight lock-free state holder (zero background AudioRecord / mic locking).
 */
object HinataVoicePrintEngine {

    data class EnrollSaveResult(
        val ok: Boolean,
        val message: String
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var lastHeardPhrase: String = ""
        private set

    @Volatile
    var lastMatchScore: Float = -1f
        private set

    @Volatile
    var lastVoiceMatchUsed: Boolean = false
        private set

    @Volatile
    var lastMatchPassed: Boolean = false
        private set

    @Volatile
    var lastWakeTestAtMs: Long = 0L
        private set

    @Volatile
    var liveMicLevel: Int = 0
        private set

    @Volatile
    var liveHeardText: String = ""
        private set

    @Volatile
    var wakeEngineState: String = "Idle"
        private set

    @Volatile
    var wakeEngineError: String = ""
        private set

    @Volatile
    private var lastLiveMicNotifyMs: Long = 0L

    @Volatile
    var onWakeTestListener: (() -> Unit)? = null

    @Volatile
    var onLiveMicListener: (() -> Unit)? = null

    fun updateLiveMicStats(
        level: Int,
        heardText: String? = null,
        engineState: String? = null,
        errorMsg: String? = null
    ) {
        liveMicLevel = level.coerceIn(0, 100)
        if (!heardText.isNullOrBlank()) {
            liveHeardText = heardText.trim().take(72)
        }
        if (engineState != null) {
            wakeEngineState = engineState
        }
        if (errorMsg != null) {
            wakeEngineError = errorMsg.trim().take(120)
        }
        val now = System.currentTimeMillis()
        val listener = onLiveMicListener
        if (listener != null && (now - lastLiveMicNotifyMs >= 95L || !heardText.isNullOrBlank() || errorMsg != null || engineState != null)) {
            lastLiveMicNotifyMs = now
            mainHandler.post { try { listener() } catch (_: Exception) {} }
        }
    }

    fun setWakeEngineStatus(state: String, errorMsg: String = "") {
        wakeEngineState = state
        wakeEngineError = errorMsg.trim().take(120)
        val listener = onLiveMicListener
        if (listener != null) {
            mainHandler.post { try { listener() } catch (_: Exception) {} }
        }
    }

    fun recordWakeTest(heard: String, score: Float, voiceMatchUsed: Boolean, passed: Boolean) {
        lastHeardPhrase = heard.trim().take(64)
        if (lastHeardPhrase.isNotEmpty()) {
            liveHeardText = lastHeardPhrase
        }
        lastMatchScore = score
        lastVoiceMatchUsed = voiceMatchUsed
        lastMatchPassed = passed
        lastWakeTestAtMs = System.currentTimeMillis()
        val listener = onWakeTestListener
        if (listener != null) {
            mainHandler.post { try { listener() } catch (_: Exception) {} }
        }
    }

    fun getStatusJson(@Suppress("UNUSED_PARAMETER") context: Context): JSONObject {
        return JSONObject().apply {
            put("enabled", false)
            put("enrolled", false)
            put("sensitivity", "balanced")
            put("threshold", 0.55)
            put("thresholdPct", 55)
            put("pendingSamples", 0)
            put("lastHeard", lastHeardPhrase)
            put("lastScorePct", -1)
            put("lastVoiceMatchUsed", false)
            put("lastPassed", lastMatchPassed)
            put("lastTestAtMs", lastWakeTestAtMs)
            put("liveMicLevel", liveMicLevel)
            put("liveHeardText", liveHeardText.ifEmpty { lastHeardPhrase })
            put("wakeEngineState", wakeEngineState)
            put("wakeEngineError", wakeEngineError)
        }
    }

    fun isEnabled(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false
    fun setEnabled(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {}
    fun isEnrolled(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false
    fun getSensitivity(@Suppress("UNUSED_PARAMETER") context: Context): String = "balanced"
    fun setSensitivity(@Suppress("UNUSED_PARAMETER") context: Context, level: String): String = level.ifBlank { "balanced" }
    fun clearVoicePrint(@Suppress("UNUSED_PARAMETER") context: Context) {}
    fun saveEnrolledVoicePrint(@Suppress("UNUSED_PARAMETER") context: Context): EnrollSaveResult =
        EnrollSaveResult(false, "SpeechRecognizer wake mode active")

    @Suppress("UNUSED_PARAMETER")
    fun startEnrollmentSample(
        context: Context,
        sampleIndex: Int,
        onLevel: (Int, Int) -> Unit,
        onComplete: (Int, Boolean, String) -> Unit
    ): Boolean {
        onComplete(sampleIndex, false, "SpeechRecognizer wake mode mein voice training ki zaroorat nahi hai.")
        return false
    }
}
