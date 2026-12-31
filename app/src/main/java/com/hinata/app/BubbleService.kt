package com.hinata.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.core.content.ContextCompat
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.animation.ValueAnimator
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

class BubbleService : Service() {

    companion object {
        const val ACTION_CALL_ALERT = "com.hinata.app.ACTION_CALL_ALERT"
        const val ACTION_SCAM_ALERT = "com.hinata.app.ACTION_SCAM_ALERT"
        const val ACTION_EXECUTE_VOICE_CMD = "com.hinata.app.ACTION_EXECUTE_VOICE_CMD"
        const val ACTION_REMINDER_ALERT = "com.hinata.app.ACTION_REMINDER_ALERT"
        const val ACTION_MORNING_BRIEFING = "com.hinata.app.ACTION_MORNING_BRIEFING"
        const val ACTION_TOGGLE_WAKE_WORD = "com.hinata.app.ACTION_TOGGLE_WAKE_WORD"
        const val ACTION_UPDATE_WAKE_NAME = "com.hinata.app.ACTION_UPDATE_WAKE_NAME"
        const val ACTION_RELOAD_WAKE_ENGINE = "com.hinata.app.ACTION_RELOAD_WAKE_ENGINE"
        const val ACTION_PAUSE_WAKE_FOR_APP = "com.hinata.app.ACTION_PAUSE_WAKE_FOR_APP"
        const val ACTION_RESUME_WAKE_AFTER_APP = "com.hinata.app.ACTION_RESUME_WAKE_AFTER_APP"
        const val ACTION_SET_BUBBLE_VISIBLE = "com.hinata.app.ACTION_SET_BUBBLE_VISIBLE"
        const val ACTION_SYNC_HOME_WAKE = "com.hinata.app.ACTION_SYNC_HOME_WAKE"
        const val ACTION_UPDATE_ACCESSIBILITY_PREFS = "com.hinata.app.ACTION_UPDATE_ACCESSIBILITY_PREFS"

        @Volatile
        var isServiceRunning: Boolean = false

        @Volatile
        private var activeInstance: BubbleService? = null

        fun isBubbleUserEnabled(prefs: android.content.SharedPreferences): Boolean =
            prefs.getBoolean("bubble_user_enabled", false)

        fun getLastSherpaReleasedAtMs(): Long = activeInstance?.sherpaWakeEngine?.getLastReleasedAtMs() ?: 0L

        fun getKwsDiagnosticSnapshot(): Pair<Boolean, Long> {
            val eng = activeInstance?.sherpaWakeEngine
            return if (eng != null) {
                eng.isActivelyListening() to eng.getFramesProcessedCount()
            } else {
                false to 0L
            }
        }

        fun getAirWaveDiagnosticSnapshot(): String {
            val inst = activeInstance
            return if (inst != null) {
                val luxPart = if (inst.diagLastLux >= 0f) {
                    " | lux=${inst.diagLastLux.toInt()} (base=${inst.diagBaselineLux.toInt()})"
                } else ""
                "${inst.diagAirWaveSensors}$luxPart | triggers=${inst.diagAirWaveHits}"
            } else {
                "Service inactive (Proximity + Light armed when Bubble/Air Wave starts)"
            }
        }

        private val PHONE_EXTRACT_RX = Regex("(?:\\+91[\\s-]?)?[6-9]\\d{4}[\\s-]?\\d{5}|\\b\\d{10}\\b")
        private val PHONE_CLEAN_RX = Regex("[\\s-]")
        private val TIME_HM_RX = Regex("(\\d{1,2})(?:[:.](\\d{2}))?")
        private val PM_RX = Regex("(pm|shaam|sham|raat|dopahar|शाम|रात|दोपहर)", RegexOption.IGNORE_CASE)
        private val AM_RX = Regex("(am|subah|सुबह|सवेरे)", RegexOption.IGNORE_CASE)
        private val SLEEP_INT_RX = Regex("(\\d{1,3})")
        private val NON_DIGITS_PLUS_RX = Regex("[^0-9+]")
        private val NON_DIGITS_RX = Regex("[^0-9]")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CALL_ALERT -> {
                val callerName = intent.getStringExtra("caller_name") ?: "Unknown Caller"
                val callerNumber = intent.getStringExtra("caller_number") ?: ""
                val isMissed = intent.getBooleanExtra("is_missed", false)
                val autoSmsSent = intent.getBooleanExtra("auto_sms_sent", false)
                val isSpam = intent.getBooleanExtra("is_suspected_spam", false)
                val spamReason = intent.getStringExtra("spam_reason") ?: ""
                mainHandler.post {
                    handleIncomingOrMissedCallAlert(callerName, callerNumber, isMissed, autoSmsSent, isSpam, spamReason)
                }
            }
            ACTION_EXECUTE_VOICE_CMD -> {
                val spoken = intent.getStringExtra("spoken_text")?.trim().orEmpty()
                mainHandler.post {
                    if (spoken.isNotEmpty()) {
                        state = BubbleVoiceState.EXECUTING
                        handleUniversalBubbleCommand(spoken)
                        if (state == BubbleVoiceState.EXECUTING) state = BubbleVoiceState.IDLE
                    } else {
                        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
                        if (!inGameNow && !HinataTaskNotifier.isAnyHinataScreenActive()) {
                            showPopup("Lucy", "Kuch sunai nahi diya, fir bolein.", autoHide = true, hideDelayMs = 2400L)
                        } else {
                            removePopup(stopAudio = false)
                        }
                    }
                    scheduleOfflineWakeResume(900L)
                }
            }
            ACTION_TOGGLE_WAKE_WORD -> {
                val en = intent.getBooleanExtra("enabled", false)
                mainHandler.post {
                    if (en) ensureMicrophoneForegroundService()
                    setWakeWordMode(en, announce = false)
                }
            }
            ACTION_UPDATE_WAKE_NAME -> {
                val rawName = intent.getStringExtra("wake_name")?.trim().orEmpty()
                mainHandler.post {
                    wakeWordName = rawName.ifEmpty { "Lucy" }
                    sherpaWakeEngine?.updateWakeWordName(wakeWordName)
                    updateBubbleVisualState(activeListening = isCaptureActive())
                    if (isServiceRunning) {
                        startForegroundNotification()
                    }
                    if ((wakeWordEnabled || (MainActivity.isMainActivityForeground && isUnifiedInAppWakeWanted(getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)))) && state == BubbleVoiceState.IDLE) {
                        scheduleOfflineWakeResume(280L)
                    }
                }
            }
            ACTION_RELOAD_WAKE_ENGINE -> {
                mainHandler.post {
                    val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    wakeWordEnabled = prefs.getBoolean("wake_word_enabled", false)
                    wakeWordName = prefs.getString("wake_word_name", "Lucy")?.trim()?.ifEmpty { "Lucy" } ?: "Lucy"
                    sherpaWakeEngine?.updateWakeWordName(wakeWordName)
                    updateBubbleVisualState(activeListening = isCaptureActive())
                    if (wakeWordEnabled || (MainActivity.isMainActivityForeground && isUnifiedInAppWakeWanted(prefs))) {
                        scheduleOfflineWakeResume(350L)
                    } else {
                        stopOfflineWakeStandby(releaseEngine = true)
                        state = BubbleVoiceState.IDLE
                    }
                }
            }
            ACTION_PAUSE_WAKE_FOR_APP -> {
                mainHandler.post {
                    val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    syncFloatingBubbleOverlayVisibility()
                    wakeHandler.removeCallbacksAndMessages(null)
                    mainHandler.removeCallbacks(externalMicResumeRunnable)
                    // Rule A: If user is NOT inside MainActivity and bubble_user_enabled is false, stop SherpaWakeEngine & Service completely!
                    if (!MainActivity.isMainActivityForeground && !isBubbleUserEnabled(prefsNow)) {
                        hardStopAllMicAndLoops(stopServiceToo = true)
                        return@post
                    }
                    stopOfflineWakeStandby(releaseEngine = false)
                    if (!hasPromotedMicFgs) ensureMicrophoneForegroundService()
                    if (isCaptureActive() && !currentCaptureIsManualTap) {
                        captureToken++
                        state = BubbleVoiceState.IDLE
                        destroyOneShotCommandRecognizer()
                        setBubbleListeningGlow(false)
                        removePopup(stopAudio = false)
                    } else if (state == BubbleVoiceState.WAKE_LISTENING) {
                        state = BubbleVoiceState.IDLE
                    }
                    HinataVoicePrintEngine.setWakeEngineStatus("Paused (Mic/Audio Active)", "")
                }
            }
            ACTION_RESUME_WAKE_AFTER_APP, ACTION_SYNC_HOME_WAKE -> {
                mainHandler.post {
                    val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    val bubbleUserOn = isBubbleUserEnabled(prefsNow)
                    wakeWordEnabled = prefsNow.getBoolean("wake_word_enabled", wakeWordEnabled)
                    airWaveEnabled = prefsNow.getBoolean("air_wave_wake_enabled", true)
                    wakeWordName = prefsNow.getString("wake_word_name", "Lucy")?.trim()?.ifEmpty { "Lucy" } ?: "Lucy"
                    sherpaWakeEngine?.updateWakeWordName(wakeWordName)
                    if (!MainActivity.isMainActivityForeground && !bubbleUserOn) {
                        hardStopAllMicAndLoops(stopServiceToo = true)
                        return@post
                    }
                    syncFloatingBubbleOverlayVisibility()
                    if (airWaveEnabled && isScreenInteractive()) {
                        registerAirWaveSensor()
                    } else {
                        unregisterAirWaveSensor()
                    }
                    val wantWakeHere = if (MainActivity.isMainActivityForeground) {
                        isUnifiedInAppWakeWanted(prefsNow) && MainActivity.canUnifiedSherpaArmInMain()
                    } else {
                        bubbleUserOn && wakeWordEnabled && !HinataTaskNotifier.isCameraVisionForeground
                    }
                    if (wantWakeHere && !hasPromotedMicFgs) {
                        ensureMicrophoneForegroundService()
                    }
                    if (!isServiceDestroyed &&
                        wantWakeHere &&
                        !externalMicBusy &&
                        !isCaptureOrExecuting() &&
                        !HinataTaskNotifier.isCameraVisionForeground &&
                        sherpaWakeEngine?.isActivelyListening() != true
                    ) {
                        scheduleOfflineWakeResume(280L)
                    } else if (!wantWakeHere && state == BubbleVoiceState.WAKE_LISTENING) {
                        stopOfflineWakeStandby(releaseEngine = false)
                        state = BubbleVoiceState.IDLE
                    }
                }
            }
            ACTION_UPDATE_ACCESSIBILITY_PREFS -> {
                mainHandler.post {
                    val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    airWaveEnabled = prefsNow.getBoolean("air_wave_wake_enabled", true)
                    if (airWaveEnabled && isScreenInteractive()) {
                        registerAirWaveSensor()
                    } else {
                        unregisterAirWaveSensor()
                    }
                }
            }
            ACTION_SET_BUBBLE_VISIBLE -> {
                val show = intent.getBooleanExtra("visible", true)
                mainHandler.post {
                    val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    val ed = prefsNow.edit()
                        .putBoolean("bubble_user_enabled", show)
                        .putBoolean("floating_bubble_enabled", show)
                    if (!show) ed.putBoolean("wake_word_enabled", false)
                    ed.apply()
                    if (show) {
                        showFloatingBubble()
                        scheduleGameBubbleDim()
                        updateBubbleVisualState(activeListening = isCaptureActive())
                    } else {
                        val keepInAppWake = MainActivity.isMainActivityForeground &&
                            prefsNow.getBoolean("in_app_wake_enabled", false)
                        if (keepInAppWake) {
                            wakeWordEnabled = false
                            hideFloatingBubble()
                            removePopup(stopAudio = false)
                            scheduleOfflineWakeResume(300L)
                        } else {
                            hardStopAllMicAndLoops(stopServiceToo = true)
                        }
                    }
                }
            }
            ACTION_REMINDER_ALERT -> {
                val rId = intent.getIntExtra("reminder_id", 2001)
                val rTitle = intent.getStringExtra("reminder_title") ?: "Aapka zaroori kaam"
                mainHandler.post {
                    handleReminderAlert(rId, rTitle)
                }
            }
            ACTION_MORNING_BRIEFING -> {
                mainHandler.post { handleMorningBriefing() }
            }
            ACTION_SCAM_ALERT -> {
                val sender = intent.getStringExtra("scam_sender") ?: "Unknown"
                val reason = intent.getStringExtra("scam_reason") ?: "Suspicious Bank/OTP/KYC Request"
                val preview = intent.getStringExtra("scam_preview") ?: ""
                mainHandler.post {
                    handleScamAlert(sender, reason, preview)
                }
            }
        }
        val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val keepAlive = isBubbleUserEnabled(prefsNow) ||
            (MainActivity.isMainActivityForeground && isUnifiedInAppWakeWanted(prefsNow)) ||
            intent?.action == ACTION_REMINDER_ALERT ||
            intent?.action == ACTION_MORNING_BRIEFING ||
            intent?.action == ACTION_SCAM_ALERT ||
            intent?.action == ACTION_CALL_ALERT ||
            intent?.action == ACTION_SYNC_HOME_WAKE
        if (intent == null && !keepAlive) {
            hardStopAllMicAndLoops(stopServiceToo = true)
            return START_NOT_STICKY
        }
        return if (keepAlive) START_STICKY else START_NOT_STICKY
    }

    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleRingBg: GradientDrawable? = null
    private var popupView: LinearLayout? = null
    private var popupTitleView: TextView? = null
    private var popupBodyView: TextView? = null
    private var voiceHelper: HinataVoiceHelper? = null
    private var memoryDb: HinataMemoryDb? = null
    private var miniPlayer: MiniPlayerOverlay? = null
    private var lastSpokenCommand: String = ""
    private var commandRecognizer: SpeechRecognizer? = null
    private var sherpaWakeEngine: SherpaWakeEngine? = null

    private var clipVaultListener: android.content.ClipboardManager.OnPrimaryClipChangedListener? = null
    private sealed class UndoAction {
        data class Flashlight(val prevEnabled: Boolean) : UndoAction()
        data class Dnd(val prevEnabled: Boolean) : UndoAction()
        data class Volume(val prevMusicVol: Int) : UndoAction()
        data class EditableText(val prevText: String) : UndoAction()
        data class MemorySaved(val content: String) : UndoAction()
        data class ReminderSaved(val title: String) : UndoAction()
    }
    @Volatile
    private var lastUndoAction: UndoAction? = null

    private enum class BubbleVoiceState {
        IDLE,
        WAKE_LISTENING,
        COMMAND_LISTENING,
        EXECUTING,
        SPEAKING,
        FOLLOWUP_LISTENING
    }

    private data class PendingWhatsAppConfirm(
        val recipient: String,
        val messageText: String,
        val expiresAtMs: Long
    )

    private data class PendingDisambiguation(
        val intentType: String,
        val matches: List<Pair<String, String>>,
        val messageBody: String,
        val remainingActions: List<LucyBrainEngine.StructuredAction>,
        val expiresAtMs: Long
    )

    private data class PendingIrreversibleConfirm(
        val intentType: String,
        val recipientName: String,
        val recipientNumber: String,
        val messageBody: String,
        val remainingActions: List<LucyBrainEngine.StructuredAction>,
        val expiresAtMs: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val wakeHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var state: BubbleVoiceState = BubbleVoiceState.IDLE
    private var wakeWordEnabled: Boolean = false
    private var wakeWordName: String = "Lucy"
    @Volatile
    private var lastRecognizerDestroyedAtMs: Long = 0L
    @Volatile
    private var currentCaptureIsManualTap: Boolean = false
    @Volatile
    private var currentCaptureWasWakeFollowUp: Boolean = false
    @Volatile
    private var currentCaptureIsFollowUpWindow: Boolean = false
    @Volatile
    private var lastCommandHadBubbleVoiceOrigin: Boolean = false
    @Volatile
    private var suppressNextFollowUp: Boolean = false
    @Volatile
    private var followUpCycleCountForTurn: Int = 0
    @Volatile
    private var pendingWhatsAppConfirm: PendingWhatsAppConfirm? = null
    @Volatile
    private var pendingDisambiguation: PendingDisambiguation? = null
    @Volatile
    private var pendingIrreversibleConfirm: PendingIrreversibleConfirm? = null
    @Volatile
    private var wasMediaPlayingBeforeCapture: Boolean = false
    @Volatile
    private var wakeCooldownUntilMs: Long = 0L
    private var captureWakeLock: PowerManager.WakeLock? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null

    private fun acquireCaptureWakeLock(timeoutMs: Long = 15_000L) {
        try {
            val wl = captureWakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Lucy:VoiceCaptureLock")
                ?.apply { setReferenceCounted(false) }
                ?.also { captureWakeLock = it }
            if (wl != null && !wl.isHeld) {
                wl.acquire(timeoutMs)
            }
        } catch (_: Exception) {}
    }

    private fun releaseCaptureWakeLock() {
        try {
            val wl = captureWakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        } catch (_: Exception) {}
    }

    private fun armWakeCooldown(ms: Long = 350L) {
        val target = SystemClock.elapsedRealtime() + ms
        if (target > wakeCooldownUntilMs) {
            wakeCooldownUntilMs = target
        }
    }

    private fun isWakeInCooldown(): Boolean {
        return SystemClock.elapsedRealtime() < wakeCooldownUntilMs ||
            HinataVoiceHelper.isWithinPostTtsCooldown(350L)
    }
    @Volatile
    private var externalMicBusy: Boolean = false
    @Volatile
    private var waitingMediaClearSinceMs: Long = 0L
    private val mediaClearWatchRunnable: Runnable = object : Runnable {
        override fun run() {
            if (isServiceDestroyed || !shouldKeepWakeArmedHere()) return
            val am = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
            val musicOn = try { am?.isMusicActive == true } catch (_: Exception) { false }
            val recBusy = isExternalAppUsingMic()
            if (musicOn || recBusy) {
                waitingMediaClearSinceMs = 0L
                externalMicBusy = recBusy
                stopOfflineWakeStandby(releaseEngine = false)
                if (state == BubbleVoiceState.WAKE_LISTENING) state = BubbleVoiceState.IDLE
                HinataVoicePrintEngine.setWakeEngineStatus(
                    if (recBusy) "Paused (Other App Mic)" else "Paused (Media Playing)",
                    ""
                )
                wakeHandler.removeCallbacks(this)
                wakeHandler.postDelayed(this, 1000L)
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (waitingMediaClearSinceMs == 0L) {
                waitingMediaClearSinceMs = now
            }
            val elapsedClear = now - waitingMediaClearSinceMs
            if (elapsedClear < 3000L) {
                val rem = (3000L - elapsedClear).coerceIn(250L, 1000L)
                wakeHandler.removeCallbacks(this)
                wakeHandler.postDelayed(this, rem)
                return
            }
            waitingMediaClearSinceMs = 0L
            externalMicBusy = false
            if (!isCaptureOrExecuting() && !isWakeBlockedNow()) {
                scheduleOfflineWakeResume(80L)
            }
        }
    }
    private val externalMicResumeRunnable = Runnable {
        if (isServiceDestroyed || !externalMicBusy) return@Runnable
        val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val allowHere = if (MainActivity.isMainActivityForeground) {
            isUnifiedInAppWakeWanted(prefsNow) && MainActivity.canUnifiedSherpaArmInMain()
        } else {
            isBubbleUserEnabled(prefsNow) && wakeWordEnabled && !HinataTaskNotifier.isCameraVisionForeground
        }
        val am = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        val musicOn = try { am?.isMusicActive == true } catch (_: Exception) { false }
        if (allowHere && !isExternalAppUsingMic() && !musicOn && !isCaptureOrExecuting()) {
            externalMicBusy = false
            waitingMediaClearSinceMs = 0L
            scheduleOfflineWakeResume(80L)
        } else if (musicOn || isExternalAppUsingMic()) {
            waitingMediaClearSinceMs = 0L
            wakeHandler.removeCallbacks(mediaClearWatchRunnable)
            wakeHandler.postDelayed(mediaClearWatchRunnable, 1000L)
        }
    }
    private var pendingSingleTapRunnable: Runnable? = null
    private var longPressBubbleRunnable: Runnable? = null
    private var oneShotRetryCount: Int = 0
    private var oneShotUseFallbackLocale: Boolean = false
    private var commandStartedAtMs: Long = 0L
    private var pendingCommandDispatchRunnable: Runnable? = null
    private var lastCommandPartial: String = ""
    private var captureToken: Int = 0
    @Volatile
    private var keepCustomBubblePill: Boolean = false

    private var activeSnapAnimator: ValueAnimator? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    @Volatile
    private var isServiceDestroyed: Boolean = false
    @Volatile
    private var hasPromotedMicFgs: Boolean = false
    private val ioExecutor = Executors.newFixedThreadPool(2)

    private var commandFocusReq: AudioFocusRequest? = null
    @Volatile
    private var airWaveEnabled: Boolean = true
    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var proximityListener: SensorEventListener? = null
    private var lightSensor: Sensor? = null
    private var lightListener: SensorEventListener? = null
    private val recentLuxSamples = ArrayDeque<Pair<Long, Float>>()
    @Volatile
    private var lightDipStartedMs: Long = 0L
    @Volatile
    private var lightDipBaselineLux: Float = 0f
    @Volatile
    private var diagAirWaveSensors: String = "Off"
    @Volatile
    private var diagLastLux: Float = -1f
    @Volatile
    private var diagBaselineLux: Float = -1f
    @Volatile
    private var diagAirWaveHits: Int = 0
    private var proximityNearStartedMs: Long = 0L
    private var proximityIsNear: Boolean = false
    @Volatile
    private var airWaveFirstCompletedAtMs: Long = 0L
    @Volatile
    private var lastAirWaveTriggerMs: Long = 0L

    private val bubbleChatLock = Any()
    private val bubbleChatHistory = ArrayDeque<Pair<String, String>>()
    @Volatile
    private var lastBubbleTurnAtMs: Long = 0L

    private fun isUnifiedInAppWakeWanted(prefs: android.content.SharedPreferences): Boolean {
        return prefs.getBoolean("in_app_wake_enabled", prefs.getBoolean("wake_word_enabled", false))
    }

    private fun shouldKeepWakeArmedHere(): Boolean {
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        return if (MainActivity.isMainActivityForeground) {
            isUnifiedInAppWakeWanted(prefs) && MainActivity.canUnifiedSherpaArmInMain()
        } else {
            isBubbleUserEnabled(prefs) && wakeWordEnabled && !HinataTaskNotifier.isCameraVisionForeground
        }
    }

    private fun appendBubbleTurn(role: String, rawText: String) {
        val clean = CommandParser.normalizeDigitsToEnglish(rawText).replace(Regex("\\s+"), " ").trim().take(260)
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(bubbleChatLock) {
            if (lastBubbleTurnAtMs > 0L && (now - lastBubbleTurnAtMs) > 20L * 60L * 1000L) {
                bubbleChatHistory.clear()
            }
            lastBubbleTurnAtMs = now
            bubbleChatHistory.addLast(role to clean)
            while (bubbleChatHistory.size > 10) {
                bubbleChatHistory.removeFirst()
            }
        }
    }

    private fun clearBubbleChatHistory() {
        synchronized(bubbleChatLock) {
            bubbleChatHistory.clear()
            lastBubbleTurnAtMs = 0L
        }
    }

    private fun buildBubbleHistoryContext(): String {
        val now = System.currentTimeMillis()
        val lines = mutableListOf<String>()
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val visAt = prefs.getLong("last_vision_at_ms", 0L)
        val visSum = prefs.getString("last_vision_summary", "")?.trim().orEmpty()
        if (visSum.isNotEmpty() && (now - visAt) <= 20L * 60L * 1000L) {
            lines.add("Recent Camera Vision Scan: $visSum")
        }
        val scrAt = prefs.getLong("last_screen_at_ms", 0L)
        val scrSum = prefs.getString("last_screen_summary", "")?.trim().orEmpty()
        if (scrSum.isNotEmpty() && (now - scrAt) <= 20L * 60L * 1000L) {
            lines.add("Recent Screen Scan: $scrSum")
        }
        synchronized(bubbleChatLock) {
            if (lastBubbleTurnAtMs > 0L && (now - lastBubbleTurnAtMs) > 20L * 60L * 1000L) {
                bubbleChatHistory.clear()
            }
            for ((role, txt) in bubbleChatHistory) {
                lines.add("${if (role == "user") "User" else "Hinata"}: $txt")
            }
        }
        return lines.joinToString("\n")
    }

    private fun isCaptureActive(): Boolean =
        state == BubbleVoiceState.COMMAND_LISTENING || state == BubbleVoiceState.FOLLOWUP_LISTENING

    private fun isCaptureOrExecuting(): Boolean =
        isCaptureActive() || state == BubbleVoiceState.EXECUTING

    private val wakeResumeRunnable = Runnable {
        if (state != BubbleVoiceState.WAKE_LISTENING || externalMicBusy) return@Runnable
        startOfflineWakeIfEligible()
    }
    private val fgsMicRetryRunnable: Runnable = Runnable {
        if (!isServiceDestroyed && !hasPromotedMicFgs && (wakeWordEnabled || isCaptureActive())) {
            ensureMicrophoneForegroundService()
        }
    }
    private val externalMicPollRunnable = Runnable {
        // Yielding & cooldown resume are driven by AudioRecordingCallback; do not restart while externalMicBusy == true.
        if (isServiceDestroyed || externalMicBusy || !shouldKeepWakeArmedHere() || state != BubbleVoiceState.WAKE_LISTENING) return@Runnable
        if (!isExternalAppUsingMic()) {
            scheduleOfflineWakeResume(280L)
        }
    }
    private val commandTimeoutRunnable = Runnable {
        if (!isCaptureActive()) return@Runnable
        val cmd = lastCommandPartial.trim()
        finishOneShotCommandCapture(cmd)
    }
    private val gameBubbleDimRunnable = Runnable {
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) {
            removePopup(stopAudio = false)
            bubbleView?.let { bv ->
                try { bv.animate().cancel() } catch (_: Exception) {}
                if (bv.visibility != View.GONE) bv.visibility = View.GONE
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        isServiceRunning = true
        activeInstance = this
        startForegroundNotification()
        voiceHelper = HinataVoiceHelper(
            this,
            onSpeakingFinished = {
                if (state == BubbleVoiceState.SPEAKING) state = BubbleVoiceState.IDLE
                voiceHelper?.releaseAudioFocusNow()
                armWakeCooldown(350L)
                if (isServiceDestroyed) return@HinataVoiceHelper
                val fgNow = HinataAccessibilityService.getCurrentForegroundPackage()
                val amNow = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
                val musicActive = try { amNow?.isMusicActive == true } catch (_: Exception) { false }
                val canOpenFollowUp = !MainActivity.isMainActivityForeground &&
                    !HinataTaskNotifier.isCameraVisionForeground &&
                    !suppressNextFollowUp &&
                    lastCommandHadBubbleVoiceOrigin &&
                    followUpCycleCountForTurn < 1 &&
                    isScreenInteractive() &&
                    !CommandParser.isGamePackage(fgNow) &&
                    !AppLauncher.isPaymentOrBankingPackage(fgNow) &&
                    !HinataMusicPlayer.isPlaying() &&
                    !musicActive &&
                    isBubbleUserEnabled(getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE))
                suppressNextFollowUp = false
                if (canOpenFollowUp) {
                    followUpCycleCountForTurn++
                    mainHandler.postDelayed({
                        if (!isServiceDestroyed && !isCaptureOrExecuting() && !MainActivity.isMainActivityForeground) {
                            startInServiceVoiceCapture(fromWakeFollowUp = false, isFollowUpWindow = true)
                        }
                    }, 350L)
                } else if (shouldKeepWakeArmedHere() && isScreenInteractive()) {
                    scheduleOfflineWakeResume(360L)
                }
            }
        )
        memoryDb = HinataMemoryDb(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        miniPlayer = MiniPlayerOverlay(this, windowManager)
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val listener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
                ClipboardVault.captureFromSystemClipboard(
                    this@BubbleService,
                    HinataAccessibilityService.getCurrentForegroundPackage()
                )
            }
            clipVaultListener = listener
            cm?.addPrimaryClipChangedListener(listener)
            ClipboardVault.captureFromSystemClipboard(this@BubbleService, HinataAccessibilityService.getCurrentForegroundPackage())
        } catch (_: Exception) {}
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        wakeWordEnabled = prefs.getBoolean("wake_word_enabled", false)
        airWaveEnabled = prefs.getBoolean("air_wave_wake_enabled", true)
        wakeWordName = prefs.getString("wake_word_name", "Lucy")?.trim()?.ifEmpty { "Lucy" } ?: "Lucy"
        HinataAccessibilityService.onForegroundPackageChanged = { pkg ->
            mainHandler.post {
                if (!isServiceDestroyed) {
                    syncFloatingBubbleOverlayVisibility()
                    if (CommandParser.isGamePackage(pkg)) {
                        HinataAccessibilityService.stopAutoScrollReels()
                        scheduleGameBubbleDim()
                    } else {
                        restoreBubbleFullOpacity()
                    }
                    if (AppLauncher.isPaymentOrBankingPackage(pkg)) {
                        HinataAccessibilityService.stopAutoScrollReels()
                    }
                    val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    val wantInMain = MainActivity.isMainActivityForeground &&
                        isUnifiedInAppWakeWanted(prefsNow) &&
                        MainActivity.canUnifiedSherpaArmInMain()
                    if (wakeWordEnabled || wantInMain) {
                        val blockedScreen = HinataTaskNotifier.isCameraVisionForeground ||
                            CommandParser.isGamePackage(pkg) ||
                            AppLauncher.isPaymentOrBankingPackage(pkg)
                        if (blockedScreen || (MainActivity.isMainActivityForeground && !wantInMain)) {
                            wakeHandler.removeCallbacksAndMessages(null)
                            stopOfflineWakeStandby(releaseEngine = false)
                            if (isCaptureActive() && !currentCaptureIsManualTap) {
                                captureToken++
                                state = BubbleVoiceState.IDLE
                                destroyOneShotCommandRecognizer()
                                setBubbleListeningGlow(false)
                                removePopup(stopAudio = false)
                            } else if (state == BubbleVoiceState.WAKE_LISTENING) {
                                state = BubbleVoiceState.IDLE
                            }
                            HinataVoicePrintEngine.setWakeEngineStatus(
                                if (MainActivity.isMainActivityForeground) "Paused (In Lucy App)" else "Paused (Game/Protected)",
                                ""
                            )
                        } else if (!isCaptureOrExecuting() && isScreenInteractive() && sherpaWakeEngine?.isActivelyListening() != true) {
                            scheduleOfflineWakeResume(320L)
                        }
                    }
                }
            }
        }
        HinataSleepTimer.closeMiniPlayerCallback = {
            mainHandler.post {
                try { miniPlayer?.close() } catch (_: Exception) {}
            }
        }
        try {
            val br = HinataBatteryMonitor.createBatteryAlertReceiver { alertMsg ->
                mainHandler.post {
                    if (!isServiceDestroyed) {
                        showPopup("🔋 Battery Alert", alertMsg, autoHide = true, hideDelayMs = 4500L)
                        speakHindi(alertMsg)
                    }
                }
            }
            batteryReceiver = br
            registerReceiver(br, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {}
        try {
            val sr = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> mainHandler.post {
                            captureToken++
                            HinataAccessibilityService.stopAutoScrollReels()
                            unregisterAirWaveSensor()
                            wakeHandler.removeCallbacksAndMessages(null)
                            stopOfflineWakeStandby(releaseEngine = false)
                            destroyOneShotCommandRecognizer()
                            state = BubbleVoiceState.IDLE
                            setBubbleListeningGlow(false)
                            if (wakeWordEnabled || MainActivity.isMainActivityForeground) {
                                HinataVoicePrintEngine.setWakeEngineStatus("Paused (Screen Locked)", "")
                            }
                        }
                        Intent.ACTION_USER_PRESENT -> mainHandler.post {
                            val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                            wakeWordEnabled = prefsNow.getBoolean("wake_word_enabled", wakeWordEnabled)
                            airWaveEnabled = prefsNow.getBoolean("air_wave_wake_enabled", true)
                            if (airWaveEnabled) registerAirWaveSensor()
                            val wantNow = if (MainActivity.isMainActivityForeground) {
                                isUnifiedInAppWakeWanted(prefsNow) && MainActivity.canUnifiedSherpaArmInMain()
                            } else {
                                wakeWordEnabled && !HinataTaskNotifier.isCameraVisionForeground
                            }
                            if (!isServiceDestroyed && wantNow && !isCaptureOrExecuting()) {
                                scheduleOfflineWakeResume(450L)
                            }
                        }
                    }
                }
            }
            screenStateReceiver = sr
            val sf = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(sr, sf, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(sr, sf)
            }
        } catch (_: Exception) {}
        val showBubblePref = isBubbleUserEnabled(prefs)
        if (showBubblePref) {
            showFloatingBubble()
            scheduleGameBubbleDim()
            updateBubbleVisualState(activeListening = isCaptureActive())
        }
        if ((showBubblePref && wakeWordEnabled) || (MainActivity.isMainActivityForeground && isUnifiedInAppWakeWanted(prefs))) {
            registerAudioRecordingMonitor()
            scheduleOfflineWakeResume(650L)
        }
        if (airWaveEnabled && isScreenInteractive() && (showBubblePref || MainActivity.isMainActivityForeground)) {
            registerAirWaveSensor()
        }
    }

    private fun registerAirWaveSensor() {
        if (isServiceDestroyed || !airWaveEnabled) return
        val sm = (sensorManager ?: (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)).also {
            sensorManager = it
        } ?: return
        val activeTags = mutableListOf<String>()

        if (proximityListener == null) {
            try {
                val prox = (proximitySensor ?: sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)).also {
                    proximitySensor = it
                }
                if (prox != null) {
                    val nearThreshold = minOf(prox.maximumRange, 5.0f).coerceAtLeast(1.0f)
                    proximityIsNear = false
                    proximityNearStartedMs = 0L
                    val listener = object : SensorEventListener {
                        override fun onSensorChanged(event: SensorEvent?) {
                            if (isServiceDestroyed || !airWaveEnabled || event == null || event.values.isEmpty()) return
                            val dist = event.values[0]
                            val now = SystemClock.elapsedRealtime()
                            val nowNear = dist == 0f || dist < nearThreshold
                            if (nowNear) {
                                if (!proximityIsNear) {
                                    proximityIsNear = true
                                    proximityNearStartedMs = now
                                } else if ((now - proximityNearStartedMs) > 900L) {
                                    // Reject sustained cover / pocket dark (> 900ms)
                                    airWaveFirstCompletedAtMs = 0L
                                }
                            } else if (proximityIsNear) {
                                proximityIsNear = false
                                val heldMs = now - proximityNearStartedMs
                                proximityNearStartedMs = 0L
                                if (heldMs > 900L) {
                                    airWaveFirstCompletedAtMs = 0L
                                } else if (heldMs in 100L..650L && (now - lastAirWaveTriggerMs) >= 4000L) {
                                    recordCloseWaveCompleted(now)
                                }
                            }
                        }
                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                    }
                    proximityListener = listener
                    sm.registerListener(listener, prox, SensorManager.SENSOR_DELAY_UI)
                    activeTags.add("PROXIMITY")
                }
            } catch (_: Exception) {}
        } else {
            activeTags.add("PROXIMITY")
        }

        if (lightListener == null) {
            try {
                val lgt = (lightSensor ?: sm.getDefaultSensor(Sensor.TYPE_LIGHT)).also {
                    lightSensor = it
                }
                if (lgt != null) {
                    synchronized(recentLuxSamples) { recentLuxSamples.clear() }
                    lightDipStartedMs = 0L
                    lightDipBaselineLux = 0f
                    val listener = object : SensorEventListener {
                        override fun onSensorChanged(event: SensorEvent?) {
                            if (isServiceDestroyed || !airWaveEnabled || event == null || event.values.isEmpty()) return
                            val now = SystemClock.elapsedRealtime()
                            if (!isScreenInteractive()) {
                                lightDipStartedMs = 0L
                                return
                            }
                            val lux = event.values[0].coerceAtLeast(0f)
                            diagLastLux = lux

                            var baseline = 0f
                            synchronized(recentLuxSamples) {
                                while (recentLuxSamples.isNotEmpty() && (now - recentLuxSamples.first().first) > 2200L) {
                                    recentLuxSamples.removeFirst()
                                }
                                if (recentLuxSamples.isNotEmpty()) {
                                    baseline = recentLuxSamples.map { it.second }.average().toFloat()
                                }
                            }
                            diagBaselineLux = if (baseline > 0f) baseline else lux

                            if (lightDipStartedMs == 0L) {
                                synchronized(recentLuxSamples) {
                                    recentLuxSamples.addLast(now to lux)
                                }
                                // Very close cover dip: >= 88% drop or < 2.5 lux from stable baseline >= 20 lux
                                if (baseline >= 20.0f && (lux <= baseline * 0.12f || lux < 2.5f)) {
                                    lightDipStartedMs = now
                                    lightDipBaselineLux = baseline
                                }
                            } else {
                                val dt = now - lightDipStartedMs
                                if (dt > 900L) {
                                    // Sustained dark / pocket or desk shadow (> 900ms) — reject & reset wave sequence
                                    lightDipStartedMs = 0L
                                    airWaveFirstCompletedAtMs = 0L
                                    synchronized(recentLuxSamples) {
                                        recentLuxSamples.clear()
                                        recentLuxSamples.addLast(now to lux)
                                    }
                                } else if (lux >= lightDipBaselineLux * 0.45f && lux >= 8.0f) {
                                    lightDipStartedMs = 0L
                                    synchronized(recentLuxSamples) {
                                        recentLuxSamples.addLast(now to lux)
                                    }
                                    if (dt in 100L..650L && (now - lastAirWaveTriggerMs) >= 4000L) {
                                        recordCloseWaveCompleted(now)
                                    }
                                }
                            }
                        }
                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                    }
                    lightListener = listener
                    sm.registerListener(listener, lgt, SensorManager.SENSOR_DELAY_UI)
                    activeTags.add("LIGHT")
                }
            } catch (_: Exception) {}
        } else {
            activeTags.add("LIGHT")
        }

        diagAirWaveSensors = if (activeTags.isEmpty()) "Unavailable" else activeTags.joinToString(" + ")
    }

    private fun unregisterAirWaveSensor() {
        proximityListener?.let { listener ->
            try { sensorManager?.unregisterListener(listener) } catch (_: Exception) {}
        }
        proximityListener = null
        proximityIsNear = false
        proximityNearStartedMs = 0L
        lightListener?.let { listener ->
            try { sensorManager?.unregisterListener(listener) } catch (_: Exception) {}
        }
        lightListener = null
        lightDipStartedMs = 0L
        lightDipBaselineLux = 0f
        airWaveFirstCompletedAtMs = 0L
        synchronized(recentLuxSamples) { recentLuxSamples.clear() }
        diagAirWaveSensors = "Off"
    }

    private fun recordCloseWaveCompleted(now: Long) {
        if (isServiceDestroyed || !airWaveEnabled || !isScreenInteractive()) return
        if ((now - lastAirWaveTriggerMs) < 4000L) {
            airWaveFirstCompletedAtMs = 0L
            return
        }
        val firstAt = airWaveFirstCompletedAtMs
        if (firstAt == 0L || (now - firstAt) > 1300L) {
            // Wave 1 complete — single wave never triggers; await Wave 2 within 1300ms
            airWaveFirstCompletedAtMs = now
            return
        }
        if ((now - firstAt) < 180L) {
            // Ignore simultaneous Proximity + Light firing for the same single hand pass
            return
        }
        airWaveFirstCompletedAtMs = 0L
        triggerAirWaveCaptureIfSafe(now)
    }

    private fun isNotificationShadeOrFocusBlocked(): Boolean {
        val fg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (fg.equals("com.android.systemui", ignoreCase = true)) return true
        if (MainActivity.isMainActivityForeground && (!MainActivity.isMainWindowFocused || MainActivity.isWithinColdStartGrace())) {
            return true
        }
        return false
    }

    private fun triggerAirWaveCaptureIfSafe(now: Long) {
        if (isServiceDestroyed || !airWaveEnabled || !isScreenInteractive()) return
        if ((now - lastAirWaveTriggerMs) < 4000L) return
        if (isCaptureOrExecuting() || HinataTaskNotifier.isCameraVisionForeground) return
        if (isNotificationShadeOrFocusBlocked()) return
        val am = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        val mode = try { am?.mode ?: AudioManager.MODE_NORMAL } catch (_: Exception) { AudioManager.MODE_NORMAL }
        if (mode != AudioManager.MODE_NORMAL) return
        if (isExternalAppUsingMic()) return
        val fg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (CommandParser.isGamePackage(fg) || AppLauncher.isPaymentOrBankingPackage(fg)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

        lastAirWaveTriggerMs = now
        diagAirWaveHits++
        mainHandler.post {
            if (isServiceDestroyed) return@post
            performBubbleHaptic(35L)
            requestCommandDuckFocus()
            if (MainActivity.isMainActivityForeground) {
                if (MainActivity.canUnifiedSherpaArmInMain()) {
                    stopOfflineWakeStandby(releaseEngine = false)
                    state = BubbleVoiceState.IDLE
                    MainActivity.onUnifiedSherpaWakeDetectedForHome(wakeWordName)
                }
            } else {
                restoreBubbleFullOpacity()
                stopSpeaking()
                voiceHelper?.releaseAudioFocusNow()
                startInServiceVoiceCapture(fromWakeFollowUp = false)
            }
        }
    }

    private fun restoreBubbleFullOpacity() {
        mainHandler.removeCallbacks(gameBubbleDimRunnable)
        val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val fgNow = HinataAccessibilityService.getCurrentForegroundPackage()
        if (isBubbleUserEnabled(prefsNow) &&
            !MainActivity.isMainActivityForeground &&
            !HinataTaskNotifier.isCameraVisionForeground &&
            !CommandParser.isGamePackage(fgNow)
        ) {
            bubbleView?.let { bv ->
                if (bv.visibility != View.VISIBLE) bv.visibility = View.VISIBLE
                bv.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)?.setDuration(150L)?.withLayer()?.start()
            }
        }
    }

    private fun scheduleGameBubbleDim() {
        mainHandler.removeCallbacks(gameBubbleDimRunnable)
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) {
            removePopup(stopAudio = false)
            bubbleView?.let { bv ->
                try { bv.animate().cancel() } catch (_: Exception) {}
                if (bv.visibility != View.GONE) bv.visibility = View.GONE
            }
        }
    }

    private fun isScreenInteractive(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive != false
        } catch (_: Exception) {
            true
        }
    }

    private fun isOwnOrHandoffSession(sessionId: Int, nowMs: Long): Boolean {
        if (sessionId == AudioManager.AUDIO_SESSION_ID_GENERATE) return true
        val engine = sherpaWakeEngine
        if (engine != null) {
            if (sessionId == engine.getActiveAudioSessionId()) return true
            if (sessionId == engine.getLastClosedAudioSessionId() &&
                (nowMs - engine.getLastReleasedAtMs()) < 1200L
            ) {
                return true
            }
        }
        if (sessionId == MainActivity.lastInAppAudioSessionId && (nowMs - MainActivity.lastHandoffFromMainAtMs) < 1200L) return true
        return false
    }

    private fun isInHandoffGrace(nowMs: Long): Boolean {
        val engine = sherpaWakeEngine
        val lastKwsRelease = engine?.getLastReleasedAtMs() ?: 0L
        val lastKwsStart = engine?.getLastStartedAtMs() ?: 0L
        val inStartGrace = lastKwsStart > 0L && (nowMs - lastKwsStart) < 1500L
        val inReleaseGrace = lastKwsRelease > 0L && (nowMs - lastKwsRelease) < 900L
        return inStartGrace ||
            inReleaseGrace ||
            (nowMs - lastRecognizerDestroyedAtMs) < 1200L ||
            (nowMs - MainActivity.lastHandoffFromMainAtMs) < 1300L
    }

    private fun hasActiveExternalRecording(configs: List<android.media.AudioRecordingConfiguration>?, nowMs: Long): Boolean {
        if (configs.isNullOrEmpty()) return false
        return configs.any { cfg ->
            if (isOwnOrHandoffSession(cfg.clientAudioSessionId, nowMs)) return@any false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cfg.isClientSilenced) return@any false
            true
        }
    }

    private fun isExternalAppUsingMic(): Boolean {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            val mode = am.mode
            if (mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_RINGTONE
            ) {
                return true
            }
            val nowMs = SystemClock.elapsedRealtime()
            if (isCaptureOrExecuting() || isInHandoffGrace(nowMs)) {
                return false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                if (hasActiveExternalRecording(am.activeRecordingConfigurations, nowMs)) {
                    return true
                }
            }
        } catch (_: Exception) {}
        return false
    }

    private fun isMicBusyWithCallOrGame(): Boolean = isExternalAppUsingMic()

    private fun scheduleExternalMicPoll() {
        wakeHandler.removeCallbacks(externalMicPollRunnable)
        if (!isServiceDestroyed && state == BubbleVoiceState.WAKE_LISTENING && shouldKeepWakeArmedHere()) {
            wakeHandler.postDelayed(externalMicPollRunnable, 1500L)
        }
    }

    private fun registerAudioRecordingMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || audioRecordingCallback != null) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            externalMicBusy = isExternalAppUsingMic()
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<android.media.AudioRecordingConfiguration>?) {
                    if (isServiceDestroyed) return
                    val modeNow = try { am.mode } catch (_: Exception) { AudioManager.MODE_NORMAL }
                    val callBusy = modeNow == AudioManager.MODE_IN_CALL ||
                        modeNow == AudioManager.MODE_IN_COMMUNICATION ||
                        modeNow == AudioManager.MODE_RINGTONE
                    val nowMs = SystemClock.elapsedRealtime()
                    val externalActive = callBusy || hasActiveExternalRecording(configs, nowMs)
                    if (externalActive) {
                        mainHandler.removeCallbacks(externalMicResumeRunnable)
                        externalMicBusy = true
                        wakeHandler.removeCallbacksAndMessages(null)
                        stopOfflineWakeStandby(releaseEngine = false)
                        if (state == BubbleVoiceState.WAKE_LISTENING) state = BubbleVoiceState.IDLE
                        HinataVoicePrintEngine.setWakeEngineStatus("Paused (Other App Mic)", "")
                        return
                    }
                    // Zero external recordings & not in phone call: enforce 3000ms safe cooldown before resuming SherpaWakeEngine
                    if (externalMicBusy) {
                        mainHandler.removeCallbacks(externalMicResumeRunnable)
                        mainHandler.postDelayed(externalMicResumeRunnable, 3000L)
                    } else if (shouldKeepWakeArmedHere() && !isCaptureOrExecuting() && sherpaWakeEngine?.isActivelyListening() != true) {
                        scheduleOfflineWakeResume(250L)
                    }
                }
            }
            audioRecordingCallback = cb
            am.registerAudioRecordingCallback(cb, mainHandler)
        } catch (_: Exception) {}
    }

    private fun unregisterAudioRecordingMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val cb = audioRecordingCallback ?: return
        audioRecordingCallback = null
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.unregisterAudioRecordingCallback(cb)
        } catch (_: Exception) {}
    }

    private fun updateBubbleVisualState(activeListening: Boolean) {
        val bg = bubbleRingBg
        val wrap = bubbleView
        val hearingWords = lastCommandPartial.isNotEmpty()
        when {
            activeListening -> {
                restoreBubbleFullOpacity()
                val ringColor = if (hearingWords || state == BubbleVoiceState.EXECUTING) {
                    Color.parseColor("#FACC15")
                } else {
                    Color.parseColor("#22C55E")
                }
                bg?.setColor(Color.parseColor("#E60B1E14"))
                bg?.setStroke(dp(4), ringColor)
                bg?.invalidateSelf()
                wrap?.invalidate()
                wrap?.animate()?.scaleX(1.12f)?.scaleY(1.12f)?.setDuration(140L)?.withLayer()?.start()
            }
            wakeWordEnabled -> {
                restoreBubbleFullOpacity()
                bg?.setColor(Color.parseColor("#E60A1815"))
                bg?.setStroke(dp(2), Color.parseColor("#10B981"))
                bg?.invalidateSelf()
                wrap?.invalidate()
                wrap?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(160L)?.withLayer()?.start()
            }
            else -> {
                bg?.setColor(Color.parseColor("#E60E1015"))
                bg?.setStroke(dp(2), Color.parseColor("#64748B"))
                bg?.invalidateSelf()
                wrap?.invalidate()
                wrap?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(160L)?.withLayer()?.start()
            }
        }
    }

    private fun setBubbleListeningGlow(active: Boolean) {
        updateBubbleVisualState(activeListening = active)
    }

    private fun isWakeBlockedNow(): Boolean {
        if (isServiceDestroyed || !shouldKeepWakeArmedHere() || isCaptureOrExecuting()) return true
        if (HinataTaskNotifier.isCameraVisionForeground) return true
        if (!isScreenInteractive()) return true
        if (isNotificationShadeOrFocusBlocked()) return true
        if (isMicBusyWithCallOrGame()) return true
        if (isWakeInCooldown()) return true
        val am = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        if (try { am?.isMusicActive == true } catch (_: Exception) { false }) return true
        if (!MainActivity.isMainActivityForeground) {
            val fg = HinataAccessibilityService.getCurrentForegroundPackage()
            if (CommandParser.isGamePackage(fg) ||
                AppLauncher.isPaymentOrBankingPackage(fg) ||
                HinataMusicPlayer.isActiveGameInForeground(this)
            ) {
                return true
            }
        }
        return false
    }

    private fun ensureSherpaWakeEngine(): SherpaWakeEngine {
        sherpaWakeEngine?.let {
            it.updateWakeWordName(wakeWordName)
            return it
        }
        val created = SherpaWakeEngine(
            context = this,
            onWakeDetected = { detectedName ->
                onSherpaWakeDetected(detectedName)
            },
            onErrorOrBlocked = { reason, isOsZeroBlock ->
                if (isServiceDestroyed || !wakeWordEnabled || state != BubbleVoiceState.WAKE_LISTENING) {
                    return@SherpaWakeEngine
                }
                if (isExternalAppUsingMic()) {
                    HinataVoicePrintEngine.setWakeEngineStatus("Paused (Other App Mic)", "")
                    scheduleExternalMicPoll()
                } else if (isOsZeroBlock) {
                    state = BubbleVoiceState.WAKE_LISTENING
                    HinataVoicePrintEngine.setWakeEngineStatus("Retrying (OS Mic Block)", reason)
                    scheduleOfflineWakeResume(3000L)
                } else {
                    HinataVoicePrintEngine.setWakeEngineStatus("Retrying", reason)
                    scheduleOfflineWakeResume(2200L)
                }
            }
        ).apply {
            updateWakeWordName(wakeWordName)
        }
        sherpaWakeEngine = created
        return created
    }

    private fun onSherpaWakeDetected(detectedName: String) {
        if (isServiceDestroyed || !shouldKeepWakeArmedHere()) return
        if (isCaptureOrExecuting() || HinataTaskNotifier.isCameraVisionForeground) return
        val candidateName = detectedName.ifBlank { wakeWordName }
        if (!CommandParser.matchesStrictWakePhrase(candidateName, wakeWordName)) {
            scheduleOfflineWakeResume(800L)
            return
        }
        val isInterruptingSpeech = (state == BubbleVoiceState.SPEAKING || voiceHelper?.isSpeaking() == true)
        if (!isInterruptingSpeech && isWakeInCooldown()) {
            val rem = (wakeCooldownUntilMs - SystemClock.elapsedRealtime() + 100L).coerceIn(150L, 600L)
            scheduleOfflineWakeResume(rem)
            return
        }
        if (isInterruptingSpeech) {
            stopSpeaking()
            voiceHelper?.releaseAudioFocusNow()
        }
        val amSnap = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        val mediaPlayingNow = try { amSnap?.isMusicActive == true } catch (_: Exception) { false }
        if (!isInterruptingSpeech && (mediaPlayingNow || isExternalAppUsingMic())) {
            // Pause cleanly without reopening AudioRecord until media & recorder stay OFF for 3000ms
            waitingMediaClearSinceMs = 0L
            stopOfflineWakeStandby(releaseEngine = false)
            state = BubbleVoiceState.IDLE
            HinataVoicePrintEngine.setWakeEngineStatus(if (mediaPlayingNow) "Paused (Media Playing)" else "Paused (Other App Mic)", "")
            wakeHandler.removeCallbacks(mediaClearWatchRunnable)
            wakeHandler.postDelayed(mediaClearWatchRunnable, 1000L)
            return
        }
        if (MainActivity.isMainActivityForeground) {
            if (!MainActivity.canUnifiedSherpaArmInMain()) {
                state = BubbleVoiceState.IDLE
                HinataVoicePrintEngine.setWakeEngineStatus("Paused (Mic/Audio Active)", "")
                return
            }
            stopOfflineWakeStandby(releaseEngine = false)
            state = BubbleVoiceState.IDLE
            performBubbleHaptic()
            val delivered = MainActivity.onUnifiedSherpaWakeDetectedForHome(candidateName)
            if (!delivered) {
                scheduleOfflineWakeResume(500L)
            }
            return
        }
        if (!isInterruptingSpeech && isWakeBlockedNow()) {
            state = BubbleVoiceState.WAKE_LISTENING
            scheduleOfflineWakeResume(1500L)
            return
        }
        wasMediaPlayingBeforeCapture = false
        performBubbleHaptic()
        restoreBubbleFullOpacity()
        startInServiceVoiceCapture(fromWakeFollowUp = true)
    }

    private fun setWakeWordMode(enable: Boolean, announce: Boolean = true) {
        wakeWordEnabled = enable
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        wakeWordName = prefs.getString("wake_word_name", "Lucy")?.trim()?.ifEmpty { "Lucy" } ?: "Lucy"
        prefs.edit().putBoolean("wake_word_enabled", enable).apply()
        updateBubbleVisualState(activeListening = isCaptureActive())
        if (enable) {
            sherpaWakeEngine?.updateWakeWordName(wakeWordName)
            registerAudioRecordingMonitor()
            startForegroundNotification()
            scheduleOfflineWakeResume(280L)
            if (announce) {
                showPopup("Hands-Free ON", "Silent offline wake active: \"$wakeWordName\"", autoHide = true, hideDelayMs = 2800L)
                speakHindi("Hands-free mode chalu hai — bas $wakeWordName bolein.")
            }
        } else {
            hardStopAllMicAndLoops(stopServiceToo = false)
            startForegroundNotification()
            if (announce) {
                showPopup("Hands-Free OFF", "Mic band hai — Bubble tap karke command dein.", autoHide = true, hideDelayMs = 2600L)
                speakHindi("Hands-free mode band kar diya.")
            }
            val keepForBubble = isBubbleUserEnabled(prefs)
            if (!keepForBubble && bubbleView == null) {
                hardStopAllMicAndLoops(stopServiceToo = true)
            }
        }
    }

    private fun scheduleOfflineWakeResume(delayMs: Long = 350L) {
        wakeHandler.removeCallbacks(wakeResumeRunnable)
        if (isServiceDestroyed || externalMicBusy || !shouldKeepWakeArmedHere() || isCaptureOrExecuting()) return
        val cooldownRem = (wakeCooldownUntilMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        val effDelay = maxOf(delayMs, if (cooldownRem > 0L) cooldownRem + 40L else 0L)
        state = BubbleVoiceState.WAKE_LISTENING
        wakeHandler.postDelayed(wakeResumeRunnable, effDelay)
    }

    private fun stopOfflineWakeStandby(releaseEngine: Boolean = false) {
        wakeHandler.removeCallbacks(wakeResumeRunnable)
        wakeHandler.removeCallbacks(externalMicPollRunnable)
        if (releaseEngine) {
            try { sherpaWakeEngine?.release() } catch (_: Exception) {}
            sherpaWakeEngine = null
        } else {
            try { sherpaWakeEngine?.pauseForCommand() } catch (_: Exception) {}
        }
        if (!shouldKeepWakeArmedHere()) {
            HinataVoicePrintEngine.updateLiveMicStats(level = 0, engineState = "OFF")
        } else {
            HinataVoicePrintEngine.updateLiveMicStats(level = 0)
        }
    }

    private fun hardStopAllMicAndLoops(stopServiceToo: Boolean = false) {
        wakeWordEnabled = false
        captureToken++
        state = BubbleVoiceState.IDLE
        currentCaptureWasWakeFollowUp = false
        lastCommandPartial = ""

        wakeHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        pendingCommandDispatchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCommandDispatchRunnable = null
        pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
        longPressBubbleRunnable?.let { mainHandler.removeCallbacks(it) }
        longPressBubbleRunnable = null

        HinataAccessibilityService.stopAutoScrollReels()
        unregisterAudioRecordingMonitor()
        stopOfflineWakeStandby(releaseEngine = true)
        destroyOneShotCommandRecognizer()
        abandonCommandDuckFocus()
        releaseCaptureWakeLock()
        stopSpeaking()
        HinataVoicePrintEngine.updateLiveMicStats(level = 0, heardText = "", engineState = "OFF")
        updateBubbleVisualState(activeListening = false)

        if (stopServiceToo) {
            unregisterAirWaveSensor()
            hideFloatingBubble()
            removePopup(stopAudio = true)
            hasPromotedMicFgs = false
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (_: Exception) {}
            try { stopSelf() } catch (_: Exception) {}
        }
    }

    private fun startOfflineWakeIfEligible() {
        if (state != BubbleVoiceState.WAKE_LISTENING || externalMicBusy) return
        if (isWakeBlockedNow()) {
            stopOfflineWakeStandby(releaseEngine = false)
            val fg = HinataAccessibilityService.getCurrentForegroundPackage()
            val inMain = MainActivity.isMainActivityForeground
            val inHinataBlocked = inMain && !shouldKeepWakeArmedHere()
            val externalMic = isExternalAppUsingMic()
            val musicActive = try { (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isMusicActive == true } catch (_: Exception) { false }
            if (externalMic || musicActive) {
                externalMicBusy = externalMic
                waitingMediaClearSinceMs = 0L
                state = BubbleVoiceState.IDLE
                HinataVoicePrintEngine.setWakeEngineStatus(
                    if (externalMic) "Paused (Other App Mic)" else "Paused (Media Playing)",
                    ""
                )
                wakeHandler.removeCallbacks(mediaClearWatchRunnable)
                wakeHandler.postDelayed(mediaClearWatchRunnable, 1000L)
                return
            }
            val statusTxt = when {
                !shouldKeepWakeArmedHere() -> if (inMain) "Paused (In Lucy App)" else "OFF"
                inHinataBlocked -> "Paused (Mic/Audio Active)"
                !isScreenInteractive() -> "Paused (Screen OFF)"
                isNotificationShadeOrFocusBlocked() -> "Paused (Shade / Focus)"
                isWakeInCooldown() -> "Cooldown (350ms)"
                else -> "Paused (Game/Call)"
            }
            HinataVoicePrintEngine.setWakeEngineStatus(statusTxt, "")
            if (!isServiceDestroyed && !externalMicBusy && shouldKeepWakeArmedHere() && state == BubbleVoiceState.WAKE_LISTENING && isScreenInteractive()) {
                if (!CommandParser.isGamePackage(fg) && !AppLauncher.isPaymentOrBankingPackage(fg)) {
                    scheduleOfflineWakeResume(1800L)
                }
            }
            return
        }
        if (voiceHelper?.isSpeaking() == true) {
            scheduleOfflineWakeResume(450L)
            return
        }
        if (sherpaWakeEngine?.isActivelyListening() == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            HinataVoicePrintEngine.setWakeEngineStatus("Permission Needed", "Microphone permission allow karein")
            return
        }
        ensureMicrophoneForegroundService()
        stopSpeaking()
        voiceHelper?.releaseAudioFocusNow()
        abandonCommandDuckFocus()

        // Ensure previous SpeechRecognizer binder teardown has completely settled before opening AudioRecord.
        val sinceSrDestroy = SystemClock.elapsedRealtime() - lastRecognizerDestroyedAtMs
        if (sinceSrDestroy < 180L) {
            scheduleOfflineWakeResume((180L - sinceSrDestroy).coerceAtLeast(50L))
            return
        }

        ensureSherpaWakeEngine().resumeAfterCommand(wakeWordName)
    }

    private fun performBubbleHaptic(durationMs: Long = 40L) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(durationMs)
                }
            }
        } catch (_: Exception) {}
    }

    private fun ensureMicrophoneForegroundService() {
        mainHandler.removeCallbacks(fgsMicRetryRunnable)
        if (isServiceDestroyed || hasPromotedMicFgs) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (hasMic) {
                startForegroundNotification()
                if (!hasPromotedMicFgs && (wakeWordEnabled || isCaptureActive())) {
                    mainHandler.postDelayed(fgsMicRetryRunnable, 3000L)
                }
            }
        }
    }

    private fun requestCommandDuckFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (am.mode == AudioManager.MODE_IN_CALL) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setWillPauseWhenDucked(false)
                    .build()
                commandFocusReq = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) {}
    }

    private fun abandonCommandDuckFocus() {
        val req = commandFocusReq ?: return
        commandFocusReq = null
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private fun destroyOneShotCommandRecognizer() {
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        pendingCommandDispatchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCommandDispatchRunnable = null
        if (commandRecognizer != null) {
            try { commandRecognizer?.setRecognitionListener(null) } catch (_: Exception) {}
            try { commandRecognizer?.cancel() } catch (_: Exception) {}
            try { commandRecognizer?.destroy() } catch (_: Exception) {}
            commandRecognizer = null
            lastRecognizerDestroyedAtMs = SystemClock.elapsedRealtime()
        }
        abandonCommandDuckFocus()
        releaseCaptureWakeLock()
    }

    private fun startInServiceVoiceCapture(fromWakeFollowUp: Boolean = false, isFollowUpWindow: Boolean = false) {
        if (isServiceDestroyed) return
        val isManualTap = !fromWakeFollowUp && !isFollowUpWindow
        if (!isManualTap && (MainActivity.isMainActivityForeground || HinataTaskNotifier.isAnyHinataScreenActive())) {
            state = BubbleVoiceState.IDLE
            setBubbleListeningGlow(false)
            removePopup(stopAudio = false)
            return
        }
        val fg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (AppLauncher.isPaymentOrBankingPackage(fg) || CommandParser.isGamePackage(fg)) {
            state = BubbleVoiceState.IDLE
            scheduleGameBubbleDim()
            return
        }
        val tappedInsideHinata = isManualTap && MainActivity.isMainActivityForeground
        if (tappedInsideHinata) {
            MainActivity.notifyBubbleManualCaptureStarted()
        }
        if (!isFollowUpWindow) {
            followUpCycleCountForTurn = 0
        }
        suppressNextFollowUp = false
        val wasSpeaking = voiceHelper?.isSpeaking() == true
        state = if (isFollowUpWindow) BubbleVoiceState.FOLLOWUP_LISTENING else BubbleVoiceState.COMMAND_LISTENING
        val myToken = ++captureToken
        wakeHandler.removeCallbacksAndMessages(null)
        restoreBubbleFullOpacity()
        stopSpeaking()
        voiceHelper?.releaseAudioFocusNow()
        stopOfflineWakeStandby(releaseEngine = false)
        destroyOneShotCommandRecognizer()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (tappedInsideHinata) MainActivity.notifyBubbleManualCaptureFinished()
            state = BubbleVoiceState.IDLE
            setBubbleListeningGlow(false)
            showPopup("Mic Permission", "Settings mein Lucy ko Mic permission allow karein.", autoHide = true, hideDelayMs = 3200L)
            speakHindi("Mic permission allow kar dijiye.")
            return
        }
        ensureMicrophoneForegroundService()

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (tappedInsideHinata) MainActivity.notifyBubbleManualCaptureFinished()
            state = BubbleVoiceState.IDLE
            setBubbleListeningGlow(false)
            showPopup("Speech Service", "Device mein Google Voice Recognition ON karein.", autoHide = true, hideDelayMs = 3000L)
            speakHindi("Is phone par Google Speech service ON karein.")
            return
        }

        if (!fromWakeFollowUp && !isFollowUpWindow) {
            val amSnap = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
            wasMediaPlayingBeforeCapture = try { amSnap?.isMusicActive == true } catch (_: Exception) { false }
        }
        currentCaptureIsManualTap = isManualTap
        currentCaptureWasWakeFollowUp = fromWakeFollowUp
        currentCaptureIsFollowUpWindow = isFollowUpWindow
        lastCommandPartial = ""
        oneShotRetryCount = 0
        oneShotUseFallbackLocale = false
        acquireCaptureWakeLock(15_000L)
        setBubbleListeningGlow(true)
        showListeningPillNearBubble(if (isFollowUpWindow) "Bolo..." else "Sun rahi hoon...")

        val now = SystemClock.elapsedRealtime()
        val kwsReleaseMs = sherpaWakeEngine?.getLastReleasedAtMs() ?: 0L
        val kwsSettle = if (kwsReleaseMs > 0L) (450L - (now - kwsReleaseMs)).coerceAtLeast(0L) else 0L
        val srSettle = (220L - (now - lastRecognizerDestroyedAtMs)).coerceAtLeast(0L)
        val ttsSettle = if (wasSpeaking) 140L else 0L
        val handoffSettle = if (tappedInsideHinata) 220L else 0L
        val settleDelay = max(max(kwsSettle, handoffSettle), max(srSettle, ttsSettle)).coerceIn(0L, 650L)

        val starter = Runnable {
            pendingCommandDispatchRunnable = null
            if (!isServiceDestroyed && isCaptureActive() && captureToken == myToken) {
                launchOneShotRecognizerAttempt(myToken)
            }
        }
        pendingCommandDispatchRunnable = starter
        if (settleDelay > 0L) {
            mainHandler.postDelayed(starter, settleDelay)
        } else {
            starter.run()
        }
    }

    private fun launchOneShotRecognizerAttempt(token: Int = captureToken) {
        if (isServiceDestroyed || captureToken != token) return
        if (!isCaptureActive()) return
        val isFollowUp = currentCaptureIsFollowUpWindow
        val captureLimitMs = if (isFollowUp) 8000L else 10500L
        stopSpeaking()
        voiceHelper?.releaseAudioFocusNow()
        try { sherpaWakeEngine?.pauseForCommand() } catch (_: Exception) {}
        destroyOneShotCommandRecognizer()
        acquireCaptureWakeLock(15_000L)
        commandStartedAtMs = SystemClock.elapsedRealtime()

        try {
            val cr = SpeechRecognizer.createSpeechRecognizer(this@BubbleService)
            commandRecognizer = cr
            cr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!isCaptureActive() || commandRecognizer !== cr || captureToken != token) return
                    mainHandler.removeCallbacks(commandTimeoutRunnable)
                    mainHandler.postDelayed(commandTimeoutRunnable, captureLimitMs)
                }
                override fun onBeginningOfSpeech() {
                    if (!isCaptureActive() || commandRecognizer !== cr || captureToken != token) return
                    mainHandler.removeCallbacks(commandTimeoutRunnable)
                    mainHandler.postDelayed(commandTimeoutRunnable, if (isFollowUp) 8000L else 9500L)
                }
                override fun onRmsChanged(rmsdB: Float) {
                    val lvl = (((rmsdB + 2f) / 12f) * 100f).toInt().coerceIn(0, 100)
                    HinataVoicePrintEngine.updateLiveMicStats(level = lvl)
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    if (!isCaptureActive() || commandRecognizer !== cr || captureToken != token) return
                    val partial = lastCommandPartial.trim()
                    if (partial.isNotBlank()) {
                        finishOneShotCommandCapture(partial)
                        return
                    }
                    val elapsed = SystemClock.elapsedRealtime() - commandStartedAtMs
                    val isFollowUpNow = currentCaptureIsFollowUpWindow
                    if (!(isFollowUpNow && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT))) {
                        HinataBlackBoxLogger.record(
                            this@BubbleService,
                            "BUBBLE_CMD",
                            "CMD_SR_ERR_$error",
                            "Bubble command capture failed (elapsed=${elapsed}ms, attempt=$oneShotRetryCount)"
                        )
                    }
                    val isLocaleErr = error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                    val isInstantFailureErr = error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

                    if (oneShotRetryCount == 0 && !isFollowUpNow && ((elapsed < 1200L && isInstantFailureErr) || isLocaleErr)) {
                        oneShotRetryCount = 1
                        if (isLocaleErr) oneShotUseFallbackLocale = !oneShotUseFallbackLocale
                        destroyOneShotCommandRecognizer()
                        acquireCaptureWakeLock(15_000L)
                        showListeningPillNearBubble("Sun rahi hoon...")
                        val retryTask = Runnable {
                            pendingCommandDispatchRunnable = null
                            if (!isServiceDestroyed && isCaptureActive() && captureToken == token) {
                                launchOneShotRecognizerAttempt(token)
                            }
                        }
                        pendingCommandDispatchRunnable = retryTask
                        mainHandler.postDelayed(retryTask, 320L)
                        return
                    }

                    finishOneShotCommandCapture("")
                    if (!isFollowUpNow) {
                        showListeningPillNearBubble("Mic Err $error", autoHideMs = 1800L)
                    }
                }
                override fun onResults(results: Bundle?) {
                    if (!isCaptureActive() || commandRecognizer !== cr || captureToken != token) return
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                        .ifEmpty { lastCommandPartial.trim() }
                    finishOneShotCommandCapture(spoken)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isCaptureActive() || commandRecognizer !== cr || captureToken != token) return
                    val txt = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        lastCommandPartial = txt
                        HinataVoicePrintEngine.updateLiveMicStats(level = 45, heardText = txt)
                        setBubbleListeningGlow(true)
                        showListeningPillNearBubble(txt)
                        mainHandler.removeCallbacks(commandTimeoutRunnable)
                        mainHandler.postDelayed(commandTimeoutRunnable, 7000L)
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val localeTag = if (oneShotUseFallbackLocale) "en-IN" else "hi-IN"
            val cmdIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, if (isFollowUp) 6500L else 5000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            }
            commandStartedAtMs = SystemClock.elapsedRealtime()
            mainHandler.postDelayed(commandTimeoutRunnable, captureLimitMs)
            requestCommandDuckFocus()
            cr.startListening(cmdIntent)
        } catch (ex: Exception) {
            HinataBlackBoxLogger.record(
                this@BubbleService,
                "BUBBLE_CMD",
                "CMD_INIT_EX",
                ex.message ?: "Command SpeechRecognizer init failed"
            )
            if (oneShotRetryCount == 0 && !isFollowUp) {
                oneShotRetryCount = 1
                destroyOneShotCommandRecognizer()
                acquireCaptureWakeLock(15_000L)
                showListeningPillNearBubble("Sun rahi hoon...")
                val retryTask = Runnable {
                    pendingCommandDispatchRunnable = null
                    if (!isServiceDestroyed && isCaptureActive() && captureToken == token) {
                        launchOneShotRecognizerAttempt(token)
                    }
                }
                pendingCommandDispatchRunnable = retryTask
                mainHandler.postDelayed(retryTask, 320L)
                return
            }
            destroyOneShotCommandRecognizer()
            finishOneShotCommandCapture("")
            if (!isFollowUp) {
                showListeningPillNearBubble("Mic Err -1", autoHideMs = 1800L)
            }
        }
    }

    private fun finishOneShotCommandCapture(spokenCommand: String) {
        if (!isCaptureActive()) return
        val wasManualTap = currentCaptureIsManualTap
        val wasWakeFollowUp = currentCaptureWasWakeFollowUp
        val wasFollowUpWindow = currentCaptureIsFollowUpWindow
        val rawCmd = spokenCommand.trim().ifEmpty { lastCommandPartial.trim() }
        val cleanCmd = if (wasWakeFollowUp && rawCmd.isNotEmpty()) {
            HinataOfflineWakeEngine.stripLeadingWakeWord(rawCmd, wakeWordName).trim().ifEmpty { rawCmd }
        } else {
            rawCmd
        }
        currentCaptureIsManualTap = false
        currentCaptureWasWakeFollowUp = false
        currentCaptureIsFollowUpWindow = false
        lastCommandPartial = ""
        captureToken++
        state = if (cleanCmd.isNotBlank()) BubbleVoiceState.EXECUTING else BubbleVoiceState.IDLE
        destroyOneShotCommandRecognizer()
        setBubbleListeningGlow(false)
        removePopup(stopAudio = false)

        if (cleanCmd.isNotBlank()) {
            lastCommandHadBubbleVoiceOrigin = true
            suppressNextFollowUp = false
            followUpCycleCountForTurn = 0
            val cmdParsed = CommandParser.parse(cleanCmd, hasApiKey = false, inGame = false)
            val isGestureOrNav = cmdParsed is ParsedCommand.SwipeUpScroll ||
                cmdParsed is ParsedCommand.SwipeDownScroll ||
                cmdParsed is ParsedCommand.PerformBack ||
                cmdParsed is ParsedCommand.PerformHome ||
                cmdParsed is ParsedCommand.PerformRecents
            keepCustomBubblePill = false
            handleUniversalBubbleCommand(cleanCmd)
            if (!isGestureOrNav && !keepCustomBubblePill && (popupView == null || popupTitleView?.text == "Hinata Listening")) {
                showListeningPillNearBubble("Done ✓", autoHideMs = 1100L)
            }
        } else if (wasFollowUpWindow) {
            suppressNextFollowUp = true
            lastCommandHadBubbleVoiceOrigin = false
        }
        if (state == BubbleVoiceState.EXECUTING) state = BubbleVoiceState.IDLE
        if (wasManualTap) {
            MainActivity.notifyBubbleManualCaptureFinished()
        }
        if (cleanCmd.isBlank() || wasWakeFollowUp) {
            armWakeCooldown(350L)
        }
        scheduleGameBubbleDim()
        if (state != BubbleVoiceState.SPEAKING && shouldKeepWakeArmedHere() && isScreenInteractive()) {
            scheduleOfflineWakeResume(if (voiceHelper?.isSpeaking() == true || isWakeInCooldown()) 380L else 300L)
        }
    }

    private fun returnToHinataHome(prefix: String = "", speakStep: Boolean = true) {
        captureToken++
        wakeHandler.removeCallbacksAndMessages(null)
        state = BubbleVoiceState.IDLE
        lastCommandPartial = ""
        destroyOneShotCommandRecognizer()
        setBubbleListeningGlow(false)
        restoreBubbleFullOpacity()
        try { miniPlayer?.close() } catch (_: Exception) {}
        removePopup(stopAudio = false)
        try {
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            startActivity(i)
            if (speakStep) speakHindi("Apne home page par wapas aa gayi.")
        } catch (_: Exception) {
            showPopup("Lucy", "${prefix}Home page open nahi ho saka.", autoHide = true)
        }
    }

    private fun speakHindi(text: String) {
        val eng = CommandParser.normalizeDigitsToEnglish(text)
        appendBubbleTurn("assistant", eng)
        state = BubbleVoiceState.SPEAKING
        voiceHelper?.speak(eng)
    }

    private fun stopSpeaking() {
        val wasSpk = state == BubbleVoiceState.SPEAKING || voiceHelper?.isSpeaking() == true
        if (wasSpk) {
            armWakeCooldown(350L)
        }
        voiceHelper?.stop()
        voiceHelper?.releaseAudioFocusNow()
        if (state == BubbleVoiceState.SPEAKING) {
            state = BubbleVoiceState.IDLE
        }
    }

    private fun startForegroundNotification() {
        val channelId = "hinata_bubble_silent_min"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            try { nm?.deleteNotificationChannel("hinata_bubble_channel") } catch (_: Exception) {}
            val ch = NotificationChannel(channelId, "Lucy Background Service", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm?.createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notifDesc = if (wakeWordEnabled) {
            "Hands-Free ON — \"$wakeWordName\" bolein ya Bubble tap karein"
        } else {
            "Floating bubble active — tap to speak (long-press = Hands-Free)"
        }
        val notif = builder
            .setContentTitle("Lucy")
            .setContentText(notifDesc)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            try {
                startForeground(1001, notif, fgsType)
                if (hasMic) hasPromotedMicFgs = true
            } catch (_: Exception) {
                hasPromotedMicFgs = false
                try {
                    startForeground(
                        1001,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } catch (_: Exception) {}
            }
        } else {
            hasPromotedMicFgs = true
            startForeground(1001, notif)
        }
    }

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun syncFloatingBubbleOverlayVisibility() {
        val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        if (!isBubbleUserEnabled(prefsNow)) {
            hideFloatingBubble()
            return
        }
        val bv = bubbleView ?: return
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        val hideNow = MainActivity.isMainActivityForeground || HinataTaskNotifier.isCameraVisionForeground || inGameNow
        if (hideNow) {
            try { bv.animate().cancel() } catch (_: Exception) {}
            if (bv.visibility != View.GONE) bv.visibility = View.GONE
            removePopup(stopAudio = false)
        } else {
            if (bv.visibility != View.VISIBLE) bv.visibility = View.VISIBLE
            restoreBubbleFullOpacity()
        }
    }

    private fun hideFloatingBubble() {
        bubbleView?.let {
            try { it.setOnTouchListener(null) } catch (_: Exception) {}
            try { it.animate().cancel() } catch (_: Exception) {}
            try { windowManager.removeView(it) } catch (_: Exception) {}
            bubbleView = null
        }
        bubbleParams = null
        bubbleRingBg = null
    }

    private fun showFloatingBubble() {
        val prefsBubble = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        if (!isBubbleUserEnabled(prefsBubble)) return
        if (bubbleView != null || !Settings.canDrawOverlays(this)) return
        val bubbleSize = dp(46)
        val params = WindowManager.LayoutParams(
            bubbleSize, bubbleSize,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(14)
            y = dp(220)
        }
        bubbleParams = params

        val ringBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E60F0A1E"))
            setStroke(dp(2), Color.parseColor("#A78BFA"))
        }
        bubbleRingBg = ringBg

        val wrapper = FrameLayout(this).apply {
            background = ringBg
            elevation = dp(8).toFloat()
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        val bubble = ImageView(this).apply {
            setImageResource(R.drawable.bubble_web_icon)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1E1338"))
            }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        wrapper.addView(bubble)

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var downTimeMs = 0L
        var moved = false
        var longPressTriggered = false
        var lastTapUpMs = 0L
        val tapSlopPx = dp(18).toFloat()

        wrapper.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    downTimeMs = System.currentTimeMillis()
                    moved = false
                    longPressTriggered = false
                    activeSnapAnimator?.cancel()
                    activeSnapAnimator = null
                    longPressBubbleRunnable?.let { mainHandler.removeCallbacks(it) }
                    val lpRun = Runnable {
                        if (!isServiceDestroyed && !moved) {
                            longPressTriggered = true
                            pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                            pendingSingleTapRunnable = null
                            performBubbleHaptic()
                            setWakeWordMode(!wakeWordEnabled, announce = true)
                        }
                    }
                    longPressBubbleRunnable = lpRun
                    mainHandler.postDelayed(lpRun, 520L)
                    restoreBubbleFullOpacity()
                    wrapper.animate().cancel()
                    wrapper.animate().scaleX(0.90f).scaleY(0.90f).setDuration(90L).withLayer().start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!moved && (abs(dx) >= tapSlopPx || abs(dy) >= tapSlopPx)) {
                        moved = true
                        longPressBubbleRunnable?.let { mainHandler.removeCallbacks(it) }
                        longPressBubbleRunnable = null
                    }
                    if (moved) {
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - bubbleSize).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - bubbleSize - dp(40)).coerceAtLeast(dp(40))
                        params.x = (initX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (initY + dy.toInt()).coerceIn(dp(24), maxY)
                        try { windowManager.updateViewLayout(wrapper, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressBubbleRunnable?.let { mainHandler.removeCallbacks(it) }
                    longPressBubbleRunnable = null
                    wrapper.animate().cancel()
                    wrapper.animate()
                        .scaleX(if (wakeWordEnabled) 1.02f else 1f)
                        .scaleY(if (wakeWordEnabled) 1.02f else 1f)
                        .setDuration(180L)
                        .setInterpolator(OvershootInterpolator(1.6f))
                        .withLayer()
                        .start()
                    val pressDuration = System.currentTimeMillis() - downTimeMs
                    val totalDx = abs(event.rawX - touchX)
                    val totalDy = abs(event.rawY - touchY)
                    val isCleanTap = !longPressTriggered && event.action == MotionEvent.ACTION_UP &&
                        totalDx < tapSlopPx && totalDy < tapSlopPx &&
                        (pressDuration < 460L || !moved)
                    if (isCleanTap) {
                        if (isCaptureActive()) {
                            lastTapUpMs = 0L
                            pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                            pendingSingleTapRunnable = null
                            onBubbleTapped()
                        } else {
                            val nowTap = SystemClock.elapsedRealtime()
                            if (nowTap - lastTapUpMs <= 240L) {
                                lastTapUpMs = 0L
                                pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                                pendingSingleTapRunnable = null
                                performBubbleHaptic()
                                setWakeWordMode(!wakeWordEnabled, announce = true)
                            } else {
                                lastTapUpMs = nowTap
                                pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                                val singleRun = Runnable {
                                    pendingSingleTapRunnable = null
                                    if (!isServiceDestroyed) onBubbleTapped()
                                }
                                pendingSingleTapRunnable = singleRun
                                mainHandler.postDelayed(singleRun, 215L)
                            }
                        }
                    } else if (moved) {
                        val dm = resources.displayMetrics
                        if (event.rawY >= dm.heightPixels - dp(85) && (params.y - initY) > dp(110)) {
                            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE).edit()
                                .putBoolean("bubble_user_enabled", false)
                                .putBoolean("floating_bubble_enabled", false)
                                .putBoolean("wake_word_enabled", false)
                                .apply()
                            performBubbleHaptic(35L)
                            hardStopAllMicAndLoops(stopServiceToo = true)
                            return@setOnTouchListener true
                        }
                        val margin = dp(10)
                        val targetX = if (params.x + bubbleSize / 2 < dm.widthPixels / 2) {
                            margin
                        } else {
                            (dm.widthPixels - bubbleSize - margin).coerceAtLeast(margin)
                        }
                        val startX = params.x
                        activeSnapAnimator = ValueAnimator.ofInt(startX, targetX).apply {
                            duration = 170L
                            interpolator = DecelerateInterpolator()
                            addUpdateListener { anim ->
                                params.x = anim.animatedValue as Int
                                try { windowManager.updateViewLayout(wrapper, params) } catch (_: Exception) {}
                            }
                            start()
                        }
                        scheduleGameBubbleDim()
                    }
                    true
                }
                else -> false
            }
        }

        wrapper.alpha = 0f
        wrapper.scaleX = 0.75f
        wrapper.scaleY = 0.75f
        bubbleView = wrapper
        windowManager.addView(wrapper, params)
        syncFloatingBubbleOverlayVisibility()
        wrapper.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(220L)
            .setInterpolator(OvershootInterpolator(1.2f))
            .withLayer()
            .start()
    }

    private fun onBubbleTapped(customCommand: String = "") {
        val fg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (AppLauncher.isPaymentOrBankingPackage(fg) || CommandParser.isGamePackage(fg)) {
            scheduleGameBubbleDim()
            return
        }
        performBubbleHaptic()
        if (customCommand.isNotBlank()) {
            stopSpeaking()
            handleUniversalBubbleCommand(customCommand)
            return
        }
        if (isCaptureActive()) {
            val wasManualTap = currentCaptureIsManualTap
            currentCaptureIsManualTap = false
            currentCaptureWasWakeFollowUp = false
            captureToken++
            lastCommandPartial = ""
            state = BubbleVoiceState.IDLE
            wakeHandler.removeCallbacksAndMessages(null)
            destroyOneShotCommandRecognizer()
            setBubbleListeningGlow(false)
            removePopup(stopAudio = false)
            if (wasManualTap) MainActivity.notifyBubbleManualCaptureFinished()
            if (!MainActivity.isMainActivityForeground && !HinataTaskNotifier.isAnyHinataScreenActive()) {
                scheduleOfflineWakeResume(350L)
            }
            return
        }
        startInServiceVoiceCapture()
    }

    private fun runFocusedSummary(screenTxt: String, customCommand: String) {
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim() ?: ""
        val isOwner = prefs.getBoolean("owner_mode", false)
        if (apiKey.isEmpty()) {
            val shortTxt = screenTxt.take(350)
            showPopup("Screen Text (API Key Missing)", shortTxt, autoHide = true, hideDelayMs = 4000L)
            speakHindi(shortTxt)
            return
        }

        val waitMsg = when {
            customCommand.isNotBlank() -> "Sirf '$customCommand' dekh rahi hoon..."
            isOwner -> "Main padh rahi hoon..."
            else -> "Main padh rahi hoon..."
        }
        showPopup("Lucy", waitMsg, autoHide = true, hideDelayMs = 5000L)

        ioExecutor.execute {
            val summary = callGeminiSummary(apiKey, screenTxt, isOwner, customCommand)
            mainHandler.post {
                if (isServiceDestroyed) return@post
                val title = if (customCommand.isNotBlank()) "Lucy • Focused Read" else "Lucy • Screen Summary"
                showPopup(title, summary, autoHide = true, hideDelayMs = 4500L)
                speakHindi(summary)
            }
        }
    }

    private fun startVoiceCommandForScreen() {
        startInServiceVoiceCapture()
    }

    private fun launchCameraVision(question: String) {
        try {
            val i = Intent(this, HinataCameraVisionActivity::class.java).apply {
                putExtra(HinataCameraVisionActivity.EXTRA_USER_QUESTION, question)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
            startActivity(i)
            showPopup("👁️ Lucy Camera", "Camera khol rahi hoon...", autoHide = true, hideDelayMs = 2400L)
            speakHindi("Camera khol rahi hoon, dikhao kya dekhna hai.")
        } catch (_: Exception) {
            showPopup("Lucy Camera", "Camera nahi khul saka.", autoHide = true)
        }
    }

    private fun notifyDone(@Suppress("UNUSED_PARAMETER") resultSummary: String) {
        // Bubble commands intentionally suppress OS completion notifications; feedback stays inside the bubble pill/voice.
    }

    private fun presentLaunchOutcome(outcome: LaunchOutcome, hideDelayMs: Long = 2800L, verify: Boolean = false) {
        if (!outcome.ok) {
            HinataAutoAuditEngine.logIssue(
                context = this,
                category = "COMMAND_BUG",
                source = "AUTO_SYSTEM",
                detail = "Command/Launch failed: ${outcome.popupText.ifBlank { outcome.label }.take(120)}"
            )
        }
        if (outcome.popupText.isNotEmpty()) {
            showPopup(outcome.popupTitle, outcome.popupText, autoHide = true, hideDelayMs = hideDelayMs)
            if (outcome.ok) notifyDone(outcome.popupText)
        }
        if (outcome.speakText.isNotEmpty()) {
            speakHindi(outcome.speakText)
        }
        if (verify && outcome.ok && outcome.packageName.isNotEmpty() && outcome.label.isNotEmpty()) {
            verifyAppOpened(outcome.packageName, outcome.label)
        }
    }

    private fun scheduleBackgroundAlarm(hour: Int, minute: Int): String {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, h)
            set(java.util.Calendar.MINUTE, m)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 5000L) {
                add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
        }
        val ampm = if (h >= 12) "PM" else "AM"
        val h12 = if (h % 12 == 0) 12 else h % 12
        val label = "Alarm ${h12}:${"%02d".format(m)} $ampm"
        HinataReminderManager.scheduleReminder(this, label, cal.timeInMillis)
        return "$label background mein set ho gaya."
    }

    private fun saveTodayJournalSilently(prefix: String, speakStep: Boolean) {
        val db = memoryDb
        if (db == null) {
            val msg = "${prefix}Aaj ka din note save ho gaya."
            showPopup("📝 Daily Note Saved", msg, autoHide = true, hideDelayMs = 3600L)
            if (speakStep) speakHindi("Aaj ka din note save kar liya hai.")
            return
        }
        db.saveTodayJournalAsync { journal ->
            if (isServiceDestroyed) return@saveTodayJournalAsync
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Lucy Daily Note", journal))
            } catch (_: Exception) {}
            val msg = "${prefix}Aaj ka din note save ho gaya (clipboard ready)."
            showPopup("📝 Daily Note Saved", msg, autoHide = true, hideDelayMs = 3600L)
            notifyDone(msg)
            if (speakStep) speakHindi("Aaj ki baatein aur din ka note background mein save kar liya hai.")
        }
    }

    private fun fetchWeatherAndMoodAsync(wantsWeather: Boolean, wantsMood: Boolean, prefix: String, speakStep: Boolean) {
        val db = memoryDb
        if (wantsWeather) {
            showPopup("🌤️ Lucy Weather", "${prefix}Live mausam check kar rahi hoon...", autoHide = true, hideDelayMs = 3500L)
        }
        ioExecutor.execute {
            val moodLine = if (wantsMood) db?.analyzeRecentMood().orEmpty() else ""
            if (!wantsWeather) {
                val reply = prefix + moodLine.ifEmpty { "Aaj aapka mood kaafi achha lag raha hai!" }
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    showPopup("💜 Lucy Mood", reply, autoHide = true, hideDelayMs = 4500L)
                    if (speakStep) speakHindi(reply)
                }
                return@execute
            }
            val report = HinataDeviceControls.fetchOpenMeteoWeatherBlocking(this)
            val combined = listOf(report.summaryText, moodLine).filter { it.isNotBlank() }.joinToString(" ")
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("🌤️ Lucy Weather", prefix + combined, autoHide = true, hideDelayMs = 6000L)
                notifyDone(combined)
                if (speakStep) speakHindi(combined)
            }
        }
    }

    private fun executePlayLocalMusic(
        query: String,
        sleepMinutes: Int,
        lockScreenOnEnd: Boolean = false,
        prefix: String = "",
        speakStep: Boolean = true
    ) {
        HinataMusicPlayer.playLocalMusicAsync(
            this,
            query,
            sleepMinutes,
            lockScreenOnEnd = lockScreenOnEnd,
            onStarted = { ok, msg ->
                if (isServiceDestroyed) return@playLocalMusicAsync
                showPopup(if (ok) "🎵 Local Music" else "Hinata Music", "$prefix$msg", autoHide = true, hideDelayMs = 1800L)
                // Keep local music playback silent when started; speak only errors.
                if (!ok && speakStep) speakHindi(msg)
                if (ok) notifyDone(msg)
            },
            onFinishedCallback = { stopMsg ->
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    showPopup("🌙 Sleep Timer", stopMsg, autoHide = true, hideDelayMs = 3200L)
                    notifyDone(stopMsg)
                }
            }
        )
    }

    private fun executeStopLocalMusic(prefix: String = "", speakStep: Boolean = true) {
        val wasMini = miniPlayer?.isShowing() == true
        if (wasMini) {
            try { miniPlayer?.close() } catch (_: Exception) {}
        }
        val msg = HinataMusicPlayer.stopMusic()
        val finalMsg = if (wasMini && msg.startsWith("Abhi koi")) "Mini player aur music band kar diya." else msg
        showPopup("🎵 Local Music", "$prefix$finalMsg", autoHide = true, hideDelayMs = 2600L)
        if (speakStep) speakHindi(finalMsg)
    }

    private fun executeNextLocalMusic(prefix: String = "", speakStep: Boolean = true) {
        HinataMusicPlayer.nextTrackAsync(this) { ok, msg ->
            if (isServiceDestroyed) return@nextTrackAsync
            showPopup(if (ok) "⏭️ Next Song" else "Hinata Music", "$prefix$msg", autoHide = true, hideDelayMs = 1600L)
            if (!ok && speakStep) speakHindi(msg)
            if (ok) notifyDone(msg)
        }
    }

    private fun executePrevLocalMusic(prefix: String = "", speakStep: Boolean = true) {
        HinataMusicPlayer.previousTrackAsync(this) { ok, msg ->
            if (isServiceDestroyed) return@previousTrackAsync
            showPopup(if (ok) "⏮️ Previous Song" else "Hinata Music", "$prefix$msg", autoHide = true, hideDelayMs = 1600L)
            if (!ok && speakStep) speakHindi(msg)
            if (ok) notifyDone(msg)
        }
    }

    private fun executeLiveTimeCheck(prefix: String = "", speakStep: Boolean = true) {
        val now = java.util.Date()
        val timeStr = java.text.SimpleDateFormat("h:mm a", java.util.Locale.ENGLISH).format(now)
        val dayStr = java.text.SimpleDateFormat("EEEE, d MMM", java.util.Locale.ENGLISH).format(now)
        val hr = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val bucket = when {
            hr < 4 -> "raat ke"
            hr < 12 -> "subah ke"
            hr < 17 -> "dopahar ke"
            hr < 21 -> "shaam ke"
            else -> "raat ke"
        }
        val msg = "Abhi $bucket $timeStr baj rahe hain ($dayStr)."
        showPopup("🕒 Live Time", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
        if (speakStep) speakHindi("Sir, abhi $bucket $timeStr baj rahe hain.")
    }

    private fun executeGoodNight(
        alarmHour: Int?,
        alarmMinute: Int?,
        sleepMinutes: Int,
        inGame: Boolean,
        rawCommand: String = "",
        prefix: String = "",
        speakStep: Boolean = true
    ) {
        HinataRoutines.runGoodNightRoutineAsync(
            context = this,
            memoryDb = memoryDb,
            alarmHour = alarmHour,
            alarmMinute = alarmMinute,
            sleepMinutes = sleepMinutes,
            inGame = inGame,
            rawCommand = rawCommand,
            onMusicAutoStopped = { stopMsg ->
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    showPopup("🌙 Sleep Timer", stopMsg, autoHide = true, hideDelayMs = 3200L)
                    notifyDone(stopMsg)
                }
            }
        ) { outcome ->
            if (isServiceDestroyed) return@runGoodNightRoutineAsync
            showPopup(outcome.title, "$prefix${outcome.popupText}", autoHide = true, hideDelayMs = 4500L)
            notifyDone(outcome.popupText)
            if (speakStep) speakHindi(outcome.speakText)
        }
    }

    private fun executeMorningBrief(prefix: String = "", speakStep: Boolean = true) {
        HinataRoutines.buildMorningBriefAsync(this) { outcome ->
            if (isServiceDestroyed) return@buildMorningBriefAsync
            showPopup(outcome.title, "$prefix${outcome.popupText}", autoHide = true, hideDelayMs = 6500L)
            notifyDone(outcome.popupText)
            if (speakStep) speakHindi(outcome.speakText)
        }
    }

    private fun executeFocusMode(timerSeconds: Int, inGame: Boolean, prefix: String = "", speakStep: Boolean = true) {
        val outcome = HinataRoutines.runFocusModeRoutine(
            context = this,
            timerSeconds = timerSeconds,
            inGame = inGame,
            closeMiniPlayer = { try { miniPlayer?.close() } catch (_: Exception) {} }
        )
        showPopup(outcome.title, "$prefix${outcome.popupText}", autoHide = true, hideDelayMs = 4000L)
        notifyDone(outcome.popupText)
        if (speakStep) speakHindi(outcome.speakText)
    }

    private fun scheduleMediaAutoResumeIfNeeded() {
        val shouldResume = wasMediaPlayingBeforeCapture
        wasMediaPlayingBeforeCapture = false
        if (!shouldResume) return
        mainHandler.postDelayed({
            if (isServiceDestroyed || HinataMusicPlayer.isPlaying() || voiceHelper?.isSpeaking() == true) return@postDelayed
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return@postDelayed
                if (!am.isMusicActive && am.mode == AudioManager.MODE_NORMAL) {
                    val eventTime = SystemClock.uptimeMillis()
                    am.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                    am.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime + 20L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                }
            } catch (_: Exception) {}
        }, 250L)
    }

    private fun executeSwipeGesture(isUp: Boolean, gentle: Boolean = false, prefix: String = "", speakStep: Boolean = true) {
        val blocked = HinataAccessibilityService.getGestureSafetyBlockReason()
        if (blocked != null) {
            showPopup("🛡️ Hinata Safety", "$prefix$blocked", autoHide = true, hideDelayMs = 3200L)
            if (speakStep) speakHindi(blocked)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Scroll karne")
        if (accErr.isNotEmpty()) {
            val isSettingsOn = HinataAccessibilityService.isAccessibilitySettingsEnabled(this)
            showPopup(
                "Hinata Accessibility",
                "$prefix$accErr (Tap karein)",
                autoHide = true,
                hideDelayMs = 5000L,
                onPopupClick = {
                    removePopup(stopAudio = false)
                    try {
                        val intent = if (isSettingsOn) {
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        } else {
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        }
                        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {}
                }
            )
            if (speakStep) speakHindi(accErr)
            return
        }
        // Dismiss any floating overlay pill BEFORE dispatching touch stroke so WindowManager never blocks it.
        removePopup(stopAudio = false)
        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val ok = if (isUp) HinataAccessibilityService.performScrollUp(shortStep = gentle) else HinataAccessibilityService.performScrollDown(shortStep = gentle)
            mainHandler.postDelayed({
                if (isServiceDestroyed) return@postDelayed
                if (ok) {
                    val label = if (isUp) (if (gentle) "Thoda upar" else "Upar ho gaya") else (if (gentle) "Thoda neeche" else "Neeche ho gaya")
                    showPopup("Lucy Gesture", "$prefix$label", autoHide = true, hideDelayMs = 900L)
                    scheduleMediaAutoResumeIfNeeded()
                } else {
                    val msg = "Scroll nahi ho saka"
                    showPopup("Lucy Gesture", "$prefix$msg", autoHide = true, hideDelayMs = 1400L)
                    scheduleMediaAutoResumeIfNeeded()
                }
            }, 340L)
        }, 70L)
    }

    private fun executePerformBack(prefix: String = "", speakStep: Boolean = true) {
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (HinataAccessibilityService.isPaymentOrBankingPackage(fgPkg)) {
            val msg = "Safety rule: Payment apps automate nahi karti."
            showPopup("🛡️ Lucy Safety", "$prefix$msg", autoHide = true, hideDelayMs = 3000L)
            if (speakStep) speakHindi(msg)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Back karne")
        if (accErr.isNotEmpty()) {
            showPopup("Lucy Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        removePopup(stopAudio = false)
        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val ok = HinataAccessibilityService.performBack()
            showPopup("Lucy Navigation", if (ok) "${prefix}Back" else "${prefix}Back nahi hua", autoHide = true, hideDelayMs = 900L)
            scheduleMediaAutoResumeIfNeeded()
        }, 60L)
    }

    private fun executePerformHome(prefix: String = "", speakStep: Boolean = true) {
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Home jaane")
        if (accErr.isNotEmpty()) {
            showPopup("Lucy Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        removePopup(stopAudio = false)
        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val ok = HinataAccessibilityService.performHome()
            showPopup("Lucy Navigation", if (ok) "${prefix}Home" else "${prefix}Home nahi hua", autoHide = true, hideDelayMs = 900L)
        }, 45L)
    }

    private fun executePerformRecents(prefix: String = "", speakStep: Boolean = true) {
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Recent apps kholne")
        if (accErr.isNotEmpty()) {
            showPopup("Lucy Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        removePopup(stopAudio = false)
        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val ok = HinataAccessibilityService.performRecents()
            showPopup("Lucy Navigation", if (ok) "${prefix}Recents" else "${prefix}Recents nahi khula", autoHide = true, hideDelayMs = 900L)
            scheduleMediaAutoResumeIfNeeded()
        }, 45L)
    }

    private fun executeToggleMediaPlayPause(prefix: String = "", speakStep: Boolean = true) {
        val ok = HinataAccessibilityService.toggleMediaPlayPause(this)
        val msg = if (ok) "⏯️ Play / Pause toggle kar diya." else "Media control kaam nahi kiya."
        showPopup("Lucy Media", "$prefix$msg", autoHide = true, hideDelayMs = 1800L)
        if (!ok && speakStep) speakHindi(msg)
    }

    private fun executeSetUniversalSleepTimer(minutes: Int, prefix: String = "", speakStep: Boolean = true) {
        val (ok, msg) = HinataSleepTimer.setTimer(this, minutes) { stopMsg ->
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("🌙 Sleep Timer", stopMsg, autoHide = true, hideDelayMs = 3600L)
                notifyDone(stopMsg)
            }
        }
        showPopup("🌙 Universal Sleep Timer", "$prefix$msg", autoHide = true, hideDelayMs = 3800L)
        if (ok) notifyDone(msg)
        if (speakStep) speakHindi(msg)
    }

    private fun executeCancelUniversalSleepTimer(prefix: String = "", speakStep: Boolean = true) {
        val (_, msg) = HinataSleepTimer.cancelTimer()
        showPopup("🌙 Sleep Timer", "$prefix$msg", autoHide = true, hideDelayMs = 2800L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeReadNotifications(prefix: String = "", speakStep: Boolean = true) {
        val (_, msg) = HinataNotificationListener.readLatestMessages(this)
        showPopup("💬 Lucy Messages", "$prefix$msg", autoHide = true, hideDelayMs = 4800L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeReplyNotification(replyText: String, prefix: String = "", speakStep: Boolean = true) {
        val (ok, msg) = HinataNotificationListener.replyToLatest(this, replyText)
        showPopup(if (ok) "✅ Reply Sent" else "💬 Lucy Reply", "$prefix$msg", autoHide = true, hideDelayMs = 3800L)
        if (ok) notifyDone(msg)
        if (speakStep) speakHindi(msg)
    }

    private fun executeToggleFlashlight(enable: Boolean, prefix: String = "", speakStep: Boolean = true) {
        lastUndoAction = UndoAction.Flashlight(!enable)
        val (_, msg) = HinataDeviceControls.setFlashlight(this, enable)
        showPopup("🔦 Flashlight", "$prefix$msg", autoHide = true, hideDelayMs = 2600L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeTakeScreenshot(prefix: String = "", speakStep: Boolean = true) {
        HinataDeviceControls.takeScreenshot(
            hideUiBefore = { removePopup(stopAudio = false) },
            context = this
        ) { ok, msg ->
            if (isServiceDestroyed) return@takeScreenshot
            showPopup("📸 Screenshot", "$prefix$msg", autoHide = true, hideDelayMs = 2600L)
            if (speakStep && !ok) speakHindi(msg)
        }
    }

    private fun executeAdjustVolume(mode: String, percent: Int, stream: String = "music", prefix: String = "", speakStep: Boolean = true) {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                lastUndoAction = UndoAction.Volume(am.getStreamVolume(AudioManager.STREAM_MUSIC))
            }
        } catch (_: Exception) {}
        val (_, msg) = HinataDeviceControls.adjustVolume(this, mode, percent, stream)
        showPopup("🔊 Volume", "$prefix$msg", autoHide = true, hideDelayMs = 2400L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeToggleDnd(enable: Boolean, prefix: String = "", speakStep: Boolean = true) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null) {
                val prevDnd = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                lastUndoAction = UndoAction.Dnd(prevDnd)
            }
        } catch (_: Exception) {}
        val (_, msg) = HinataDeviceControls.toggleDnd(this, enable)
        showPopup("🔕 Silent / DND", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeOpenWifiPanel(prefix: String = "", speakStep: Boolean = true) {
        val (_, msg) = HinataDeviceControls.openWifiPanel(this)
        showPopup("📶 Internet Panel", "$prefix$msg", autoHide = true, hideDelayMs = 2600L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeOpenBluetoothSettings(prefix: String = "", speakStep: Boolean = true) {
        val (_, msg) = HinataDeviceControls.openBluetoothSettings(this)
        showPopup("🔵 Bluetooth", "$prefix$msg", autoHide = true, hideDelayMs = 2600L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeBatteryStatus(prefix: String = "", speakStep: Boolean = true) {
        HinataBatteryMonitor.getDeviceStatusAsync(this) { statusText ->
            if (isServiceDestroyed) return@getDeviceStatusAsync
            showPopup("🔋 Phone Status", "$prefix$statusText", autoHide = true, hideDelayMs = 4800L)
            if (speakStep) speakHindi(statusText)
        }
    }

    private fun stripOtpOrSensitiveLines(rawText: String): String {
        val otpLineRx = Regex(
            "(?:\\b(?:otp|one[- ]?time\\s*password|verification\\s*code|mpin|cvv|transaction\\s*pin)\\b|\\b\\d{4,8}\\s+is\\s+your\\b)",
            RegexOption.IGNORE_CASE
        )
        return rawText.split('\n')
            .filter { line -> line.isNotBlank() && !otpLineRx.containsMatchIn(line) }
            .joinToString("\n")
            .trim()
    }

    /**
     * Zero-Command Clean Reply Composer wrapper stripper:
     * removes ALL command wrappers ("Lucy", "isme", "reply box kholo aur", "reply likho", "ki", etc.)
     * so ONLY the clean, capitalized user message goes into the input box.
     */
    private fun stripCleanReplyMessage(rawCmd: String): String {
        val keepHindi = Regex("(?:hindi|devanagari|\\u0939\\u093F\\u0902\\u0926\\u0940)\\s+(?:mein|me)\\s+(?:likho|likh)", RegexOption.IGNORE_CASE)
            .containsMatchIn(rawCmd)
        var s = if (keepHindi) rawCmd.trim() else devanagariToHinglish(rawCmd).trim()
        val afterKwMatch = Regex(
            "(?:reply\\s+box\\s+(?:kholo|open)(?:\\s+aur)?\\s*|is\\s*(?:email|mail|post|tweet|page)\\s+(?:mein|me|par|pe)\\s+(?:reply|comment)\\s*|isme\\s+comment\\s*|reply\\s*|comment\\s*)?(?:likh\\s*do|likho|type\\s*karo|type\\s*kar\\s*do|bol\\s*do|bolo)(?:\\s+(?:ki|ke))?[:;,\\-—\\s]+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(s)
        if (afterKwMatch != null) {
            s = afterKwMatch.groupValues[1].trim()
        }
        val leadStrip = Regex(
            "^(?:(?:hinata|heena|lucy|jarvis|mary|ld|hey|ok|please|plz|zara|isme|is\\s*me|is\\s*mein|is\\s*(?:email|mail|post)\\s*(?:mein|me|par|pe)|reply\\s*box|kholo|open|aur|reply|comment|likh\\s*do|likho|type\\s*karo|type\\s*kar\\s*do|bol\\s*do|bolo|ki|ke)[\\s,:;\"'\\-—]+)+",
            RegexOption.IGNORE_CASE
        )
        val trailStrip = Regex(
            "(?:\\s+(?:reply\\s+likho|comment\\s+likho|likh\\s+do|likho|type\\s+karo|type\\s+kar\\s+do|bol\\s+do|please|plz))[\\s\"'.!?]*$",
            RegexOption.IGNORE_CASE
        )
        repeat(4) {
            s = s.replace(leadStrip, "").replace(trailStrip, "").trim(' ', '"', '\'', '\u2018', '\u2019', '\u201C', '\u201D', ':', '-', ',')
        }
        if (!keepHindi && s.isNotBlank()) {
            s = polishHinglishSpellings(s)
        }
        s = s.replace(Regex("\\s{2,}"), " ").trim()
        if (s.isNotEmpty()) {
            val firstLetter = s.indexOfFirst { it.isLetter() }
            if (firstLetter == 0 && s[0].isLowerCase()) {
                s = s[0].uppercaseChar() + s.substring(1)
            }
        }
        return s
    }

    private fun executeCleanComposeReply(rawCmd: String, prefix: String = "", speakStep: Boolean = true) {
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (AppLauncher.isPaymentOrBankingPackage(fgPkg) || HinataAccessibilityService.hasSensitivePasswordOrPaymentUi()) {
            val msg = "Safety rule: Banking, UPI ya OTP screen par reply type nahi karti Boss."
            showPopup("🛡️ Lucy Safety", "$prefix$msg", autoHide = true, hideDelayMs = 3500L)
            if (speakStep) speakHindi(msg)
            return
        }
        val cleanMsg = stripCleanReplyMessage(rawCmd)
        if (cleanMsg.isBlank()) {
            val msg = "Reply mein kya likhna hai woh saaf bolein Boss."
            showPopup("💬 Clean Reply", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
            if (speakStep) speakHindi(msg)
            return
        }
        ioExecutor.execute {
            val (boxReady, errMsg) = HinataAccessibilityService.findAndOpenReplyComposer()
            if (!boxReady) {
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    showPopup("💬 Reply Composer", "$prefix$errMsg", autoHide = true, hideDelayMs = 4500L)
                    if (speakStep) speakHindi(errMsg)
                }
                return@execute
            }
            val prevText = HinataAccessibilityService.readFocusedEditableText()
            lastUndoAction = UndoAction.EditableText(prevText)
            val typed = HinataAccessibilityService.typeTextIntoFocusedField(cleanMsg)
            mainHandler.post {
                if (isServiceDestroyed) return@post
                if (typed) {
                    showPopup("✍️ Clean Reply Ready", "${prefix}Typed (Send manually):\n\"$cleanMsg\"", autoHide = true, hideDelayMs = 5800L)
                    if (speakStep) speakHindi("Maine box mein type kar diya hai: $cleanMsg. Check karke Send daba dijiye Boss.")
                } else {
                    showPopup("📋 Reply Copied", "${prefix}Box ne type reject kiya, clipboard par copy hai:\n\"$cleanMsg\"", autoHide = true, hideDelayMs = 4800L)
                    if (speakStep) speakHindi("Reply clipboard par copy kar diya hai, box par tap karke paste kar dein.")
                }
            }
        }
    }

    private fun executeGmailSmartTriage(apiKey: String, inGame: Boolean, prefix: String = "", speakStep: Boolean = true) {
        if (inGame) {
            val msg = "Game-Safe mode: match ke dauran Gmail nahi kholti Boss."
            showPopup("🎮 Game-Safe Guard", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
            if (speakStep) speakHindi(msg)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Gmail inbox padhne")
        if (accErr.isNotEmpty()) {
            showPopup("Lucy Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3600L)
            if (speakStep) speakHindi(accErr)
            return
        }
        showPopup("📧 Gmail Smart Triage", "${prefix}Inbox check kar rahi hoon Boss...", autoHide = true, hideDelayMs = 4200L)
        ioExecutor.execute {
            val fgNow = HinataAccessibilityService.getCurrentForegroundPackage()
            if (fgNow != "com.google.android.gm") {
                val res = AppLauncher.openPackage(this@BubbleService, "com.google.android.gm", "Gmail")
                if (!res.ok) {
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        showPopup("📧 Gmail", "$prefix${res.popupText}", autoHide = true, hideDelayMs = 3400L)
                        if (speakStep) speakHindi("Phone mein Gmail app open nahi ho saka Boss.")
                    }
                    return@execute
                }
                try { Thread.sleep(1500L) } catch (_: Exception) {}
            } else {
                try { Thread.sleep(350L) } catch (_: Exception) {}
            }

            val collected = LinkedHashSet<String>()
            fun capturePage() {
                val txt = stripOtpOrSensitiveLines(HinataAccessibilityService.readVisibleInboxOrArticleText(3200))
                txt.split('\n').map { it.trim() }.filter { it.length >= 4 }.forEach { collected.add(it) }
            }
            capturePage()
            HinataAccessibilityService.performScrollUp(shortStep = false)
            try { Thread.sleep(750L) } catch (_: Exception) {}
            capturePage()
            HinataAccessibilityService.performScrollUp(shortStep = false)
            try { Thread.sleep(650L) } catch (_: Exception) {}
            capturePage()

            val combined = collected.joinToString("\n").take(4500)
            if (combined.length < 15) {
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    val m = "Gmail screen par koi email rows read nahi ho sake Boss."
                    showPopup("📧 Gmail Triage", "$prefix$m", autoHide = true, hideDelayMs = 3600L)
                    if (speakStep) speakHindi(m)
                }
                return@execute
            }

            val promoLineRx = Regex("(unsubscribe|offer|sale|%\\s*off|promo|newsletter|cashback|win\\s+now|deals?)", RegexOption.IGNORE_CASE)
            val fallbackLines = collected.filter { !promoLineRx.containsMatchIn(it) && it.length in 10..110 }.take(4)
            val offlineDigest = if (fallbackLines.isNotEmpty()) {
                "Important inbox highlights: " + fallbackLines.joinToString(" | ")
            } else {
                "Inbox check complete Boss, top promotional emails skip kar diye hain."
            }

            val finalMsg = if (apiKey.isBlank()) {
                offlineDigest
            } else {
                val prompt = "You are Lucy, sharp personal triage assistant. Look at these scanned Gmail inbox lines. " +
                    "IGNORE promotions, spam, sales/discount newsletters, social notifications, and OTP/banking alerts. " +
                    "Identify ONLY genuinely important personal, work, academic, bill, or reply-needed emails. " +
                    "Lead directly in 1 to 3 crisp Roman Hinglish sentences (NO filler intro like 'Ji sir maine dekha...'). Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9):\n\n$combined"
                val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
                val res = HinataAiRouter.generateContentWithFallback(
                    context = this@BubbleService,
                    apiKey = apiKey,
                    contents = contents,
                    connectTimeoutMs = 4500,
                    readTimeoutMs = 8000,
                    overallBudgetMs = 12500L
                )
                if (res.ok && res.text.isNotBlank()) res.text.trim() else offlineDigest
            }

            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("📧 Important Emails", "$prefix$finalMsg", autoHide = true, hideDelayMs = 7500L)
                if (speakStep) speakHindi(finalMsg)
            }
        }
    }

    private fun executeReadNamedEmail(query: String, apiKey: String, inGame: Boolean, prefix: String = "", speakStep: Boolean = true) {
        if (inGame) {
            val msg = "Game-Safe mode: match ke dauran email nahi kholti Boss."
            showPopup("🎮 Game-Safe Guard", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
            if (speakStep) speakHindi(msg)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Email kholne aur padhne")
        if (accErr.isNotEmpty()) {
            showPopup("Hinata Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3600L)
            if (speakStep) speakHindi(accErr)
            return
        }
        showPopup("📧 Opening Email", "${prefix}'$query' wala email dhoondh rahi hoon...", autoHide = true, hideDelayMs = 3800L)
        ioExecutor.execute {
            val fgNow = HinataAccessibilityService.getCurrentForegroundPackage()
            if (fgNow != "com.google.android.gm") {
                AppLauncher.openPackage(this@BubbleService, "com.google.android.gm", "Gmail")
                try { Thread.sleep(1400L) } catch (_: Exception) {}
            }
            var clicked = HinataAccessibilityService.findAndClickEmailRow(query)
            if (!clicked) {
                HinataAccessibilityService.performScrollUp(shortStep = false)
                try { Thread.sleep(650L) } catch (_: Exception) {}
                clicked = HinataAccessibilityService.findAndClickEmailRow(query)
            }
            if (!clicked) {
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    val m = "'$query' wala email screen par nahi mila Boss."
                    showPopup("📧 Email Not Found", "$prefix$m", autoHide = true, hideDelayMs = 3800L)
                    if (speakStep) speakHindi(m)
                }
                return@execute
            }
            try { Thread.sleep(1050L) } catch (_: Exception) {}
            val bodyRaw = stripOtpOrSensitiveLines(HinataAccessibilityService.readVisibleInboxOrArticleText(4200))
            if (bodyRaw.length < 15) {
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    val m = "Email khol diya hai, par body text clear nahi mila Boss."
                    showPopup("📧 Email Open", "$prefix$m", autoHide = true, hideDelayMs = 3600L)
                    if (speakStep) speakHindi(m)
                }
                return@execute
            }
            val finalRead = if (apiKey.isNotBlank()) {
                val prompt = "Read and summarize this opened email directly in 1 to 3 crisp Roman Hinglish sentences (sender, key point, deadline/action; ZERO filler intro, skip signatures). Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9):\n\n$bodyRaw"
                val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
                val res = HinataAiRouter.generateContentWithFallback(this@BubbleService, apiKey, contents, connectTimeoutMs = 4500, readTimeoutMs = 7500, overallBudgetMs = 11500L)
                if (res.ok && res.text.isNotBlank()) res.text.trim() else bodyRaw.take(360)
            } else {
                bodyRaw.take(360)
            }
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("📧 Email Reader", "$prefix$finalRead", autoHide = true, hideDelayMs = 8000L)
                if (speakStep) speakHindi(finalRead)
            }
        }
    }

    private fun executeReadSocialOrWebArticle(summarize: Boolean, apiKey: String, prefix: String = "", speakStep: Boolean = true) {
        if (HinataAccessibilityService.hasSensitivePasswordOrPaymentUi()) {
            val m = "Safety rule: Banking, UPI ya password screen nahi padhti Boss."
            showPopup("🛡️ Hinata Safety", "$prefix$m", autoHide = true, hideDelayMs = 3400L)
            if (speakStep) speakHindi(m)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Post ya article padhne")
        if (accErr.isNotEmpty()) {
            showPopup("Hinata Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3600L)
            if (speakStep) speakHindi(accErr)
            return
        }
        showPopup("📰 Article Reader", "${prefix}Screen text padh rahi hoon...", autoHide = true, hideDelayMs = 3200L)
        ioExecutor.execute {
            val rawArticle = stripOtpOrSensitiveLines(HinataAccessibilityService.readVisibleInboxOrArticleText(4600))
            if (rawArticle.length < 15) {
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    val m = "Abhi screen par padhne layak post ya article nahi dikh raha."
                    showPopup("📰 Article Reader", "$prefix$m", autoHide = true, hideDelayMs = 3400L)
                    if (speakStep) speakHindi(m)
                }
                return@execute
            }
            val finalOut = if (apiKey.isNotBlank()) {
                val styleAsk = if (summarize) {
                    "Summarize ONLY the main visible post or article below directly in 1 to 3 crisp Roman Hinglish sentences (ZERO filler intros, ignore nav/chrome). Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9)."
                } else {
                    "Read/explain the main visible post or article below directly in 1 to 3 crisp Roman Hinglish sentences (or compact list if bill/notes). ZERO filler intros. Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9)."
                }
                val prompt = "$styleAsk\n\nVisible Page Text:\n$rawArticle"
                val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
                val res = HinataAiRouter.generateContentWithFallback(this@BubbleService, apiKey, contents, connectTimeoutMs = 4500, readTimeoutMs = 8000, overallBudgetMs = 12000L)
                if (res.ok && res.text.isNotBlank()) res.text.trim() else rawArticle.take(380)
            } else {
                rawArticle.take(380)
            }
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup(if (summarize) "📝 Summary" else "📰 Reading Screen", "$prefix$finalOut", autoHide = true, hideDelayMs = 8500L)
                if (speakStep) speakHindi(finalOut)
            }
        }
    }

    private fun executeUndoLastAction(prefix: String = "", speakStep: Boolean = true) {
        val act = lastUndoAction
        if (act == null) {
            val m = "Undo karne ke liye abhi koi pichla reversible kaam nahi hai Boss."
            showPopup("↩️ Instant Undo", "$prefix$m", autoHide = true, hideDelayMs = 3000L)
            if (speakStep) speakHindi(m)
            return
        }
        lastUndoAction = null
        when (act) {
            is UndoAction.Flashlight -> {
                HinataDeviceControls.setFlashlight(this, act.prevEnabled)
                val m = "Flashlight ${if (act.prevEnabled) "ON" else "OFF"} wapas kar diya Boss."
                showPopup("↩️ Undo Flashlight", "$prefix$m", autoHide = true, hideDelayMs = 3000L)
                if (speakStep) speakHindi(m)
            }
            is UndoAction.Dnd -> {
                HinataDeviceControls.toggleDnd(this, act.prevEnabled)
                val m = "DND ${if (act.prevEnabled) "ON" else "OFF"} wapas kar diya Boss."
                showPopup("↩️ Undo DND", "$prefix$m", autoHide = true, hideDelayMs = 3000L)
                if (speakStep) speakHindi(m)
            }
            is UndoAction.Volume -> {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    am?.setStreamVolume(AudioManager.STREAM_MUSIC, act.prevMusicVol, 0)
                } catch (_: Exception) {}
                val m = "Volume pehle jaisa set kar diya Boss."
                showPopup("↩️ Undo Volume", "$prefix$m", autoHide = true, hideDelayMs = 3000L)
                if (speakStep) speakHindi(m)
            }
            is UndoAction.EditableText -> {
                val restored = HinataAccessibilityService.typeTextIntoFocusedField(act.prevText)
                val m = if (restored || act.prevText.isEmpty()) "Pichla text wapas revert kar diya Boss." else "Text revert clipboard par copy hai Boss."
                showPopup("↩️ Undo Text", "$prefix$m", autoHide = true, hideDelayMs = 3000L)
                if (speakStep) speakHindi(m)
            }
            is UndoAction.MemorySaved -> {
                memoryDb?.deleteMatchingMemoryAsync(act.content) { removed ->
                    val m = if (removed != null) "Save memory hata di: ${removed.content}" else "Memory revert ho gayi."
                    showPopup("↩️ Undo Memory", "$prefix$m", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi(m)
                }
            }
            is UndoAction.ReminderSaved -> {
                ioExecutor.execute {
                    val removed = HinataReminderManager.deleteMatching(this@BubbleService, act.title)
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        val m = if (removed != null) "Reminder cancel kar diya: ${removed.title}" else "Reminder undo nahi ho saka."
                        showPopup("↩️ Undo Reminder", "$prefix$m", autoHide = true, hideDelayMs = 3200L)
                        if (speakStep) speakHindi(m)
                    }
                }
            }
        }
    }

    private fun executeReadSocialFeedPost(
        summarize: Boolean,
        zoneHint: String,
        topicHint: String,
        apiKey: String,
        prefix: String = "",
        speakStep: Boolean = true
    ) {
        if (HinataAccessibilityService.hasSensitivePasswordOrPaymentUi()) {
            val m = "Safety rule: Banking, UPI ya password screen read nahi karti."
            showPopup("Hinata Safety", "$prefix$m", autoHide = true, hideDelayMs = 3500L)
            if (speakStep) speakHindi(m)
            return
        }
        val zoneLabel = when (zoneHint) {
            "top" -> "Upar Wala Post"
            "bottom" -> "Niche Wala Post"
            "topic" -> "Post: ${topicHint.take(24)}"
            else -> "Center Post"
        }
        showPopup("Feed Reader", "$prefix$zoneLabel read kar rahi hoon Boss...", autoHide = false)
        ioExecutor.execute {
            val rawPost = stripOtpOrSensitiveLines(
                HinataAccessibilityService.readSocialFeedPostByZone(
                    zoneHint = zoneHint,
                    topicHint = topicHint,
                    maxChars = 3800
                )
            )
            if (rawPost == "__TOPIC_NOT_FOUND__") {
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    val m = "Screen par '$topicHint' wala post nahi dikha Boss — upar, beech ya niche wala bolkar poochhein."
                    showPopup("Post Not Found", "$prefix$m", autoHide = true, hideDelayMs = 3800L)
                    if (speakStep) speakHindi(m)
                }
                return@execute
            }
            if (rawPost.length < 15) {
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    val m = "Screen par koi post ya article clearly read nahi hua Boss — thoda scroll karke try karein."
                    showPopup("Feed Reader", "$prefix$m", autoHide = true, hideDelayMs = 3600L)
                    if (speakStep) speakHindi(m)
                }
                return@execute
            }
            val finalRead = if (apiKey.isNotBlank()) {
                val styleInstr = if (summarize) {
                    "Summarize ONLY this single isolated post in 2 to 3 crisp bullet lines in Roman Hinglish (ZERO filler intro, NEVER blend other posts)."
                } else {
                    "Read/explain ONLY this single isolated post cleanly in 2 to 4 crisp Roman Hinglish sentences for voice playback (ZERO filler intro)."
                }
                val prompt = "$styleInstr Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9). Focus strictly on this isolated post text:\n\n$rawPost"
                val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
                val res = HinataAiRouter.generateContentWithFallback(
                    this@BubbleService,
                    apiKey,
                    contents,
                    connectTimeoutMs = 4500,
                    readTimeoutMs = 7500,
                    overallBudgetMs = 11500L
                )
                if (res.ok && res.text.isNotBlank()) res.text.trim() else rawPost.take(380)
            } else {
                rawPost.take(380)
            }
            val cleanFinal = CommandParser.normalizeDigitsToEnglish(finalRead)
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup(zoneLabel, "$prefix$cleanFinal", autoHide = true, hideDelayMs = 9500L)
                if (speakStep) speakHindi(cleanFinal)
            }
        }
    }

    private fun executeSetCompanionMode(enableWarm: Boolean, prefix: String = "", speakStep: Boolean = true) {
        getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("warm_companion_mode", enableWarm)
            .putString("hinata_mood", if (enableWarm) "girlfriend" else "bestfriend")
            .apply()
        val m = if (enableWarm) {
            "Warm Companion Mode ON ho gaya! Ab hum bilkul friendly aur relaxed baat karenge."
        } else {
            "Jarvis Pro Mode active hai Boss — crisp aur executive."
        }
        showPopup(if (enableWarm) "💛 Warm Companion Mode" else "⚡ Jarvis Pro Mode", "$prefix$m", autoHide = true, hideDelayMs = 3400L)
        if (speakStep) speakHindi(m)
    }

    private fun executeClipboardVaultCommand(cmd: ParsedCommand.ClipboardVaultCommand, fgPkg: String, prefix: String = "", speakStep: Boolean = true) {
        when (cmd.action) {
            "list" -> {
                val summary = ClipboardVault.formatSpeakableSummary(this, latestOnly = false)
                showPopup("📋 Clipboard Vault", "$prefix$summary", autoHide = true, hideDelayMs = 6000L)
                if (speakStep) speakHindi(summary)
            }
            "last" -> {
                val lastMsg = ClipboardVault.formatSpeakableSummary(this, latestOnly = true)
                showPopup("📋 Last Copied", "$prefix$lastMsg", autoHide = true, hideDelayMs = 4800L)
                if (speakStep) speakHindi(lastMsg)
            }
            "paste" -> {
                if (AppLauncher.isPaymentOrBankingPackage(fgPkg) || HinataAccessibilityService.hasSensitivePasswordOrPaymentUi()) {
                    val m = "Safety rule: Payment apps mein vault paste blocked hai Boss."
                    showPopup("🛡️ Hinata Safety", "$prefix$m", autoHide = true, hideDelayMs = 3400L)
                    if (speakStep) speakHindi(m)
                    return
                }
                val entry = ClipboardVault.getItemAt(this, cmd.index)
                if (entry == null) {
                    val m = "Clipboard Vault mein #${cmd.index} number item nahi mila Boss."
                    showPopup("📋 Clipboard Vault", "$prefix$m", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi(m)
                    return
                }
                lastUndoAction = UndoAction.EditableText(HinataAccessibilityService.readFocusedEditableText())
                val typed = HinataAccessibilityService.typeTextIntoFocusedField(entry.text)
                val m = if (typed) "Clipboard item #${cmd.index} paste kar diya Boss." else "Item #${cmd.index} clipboard par ready kar diya, tap karke paste kar dein."
                showPopup("📋 Vault Paste", "$prefix$m\n${entry.text.take(80)}", autoHide = true, hideDelayMs = 3600L)
                if (speakStep) speakHindi(m)
            }
        }
    }

    private fun executeJarvisProtocol(protocol: String, inGame: Boolean = false, prefix: String = "", speakStep: Boolean = true) {
        ioExecutor.execute {
            val res = HinataRoutines.executeJarvisProtocol(
                context = this@BubbleService,
                protocol = protocol,
                inGame = inGame,
                closeMiniPlayer = { mainHandler.post { miniPlayer?.close() } }
            )
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup(res.title, "$prefix${res.popupText}", autoHide = true, hideDelayMs = 4500L)
                notifyDone(res.popupText)
                if (speakStep) speakHindi(res.speakText)
            }
        }
    }

    private fun executeJarvisTacticalHud(prefix: String = "", speakStep: Boolean = true) {
        ioExecutor.execute {
            val (hudPopup, hudSpeak) = HinataBatteryMonitor.buildJarvisTacticalHud(this@BubbleService)
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("⚡ Jarvis Tactical HUD", "$prefix$hudPopup", autoHide = true, hideDelayMs = 6200L)
                if (speakStep) speakHindi(hudSpeak)
            }
        }
    }

    private fun executeJarvisScreenScan(apiKey: String, prefix: String = "", speakStep: Boolean = true) {
        showPopup("🔍 Jarvis Screen Scan", "${prefix}Screen scan kar rahi hoon...", autoHide = true, hideDelayMs = 3500L)
        HinataRoutines.runJarvisScreenScanAsync(this@BubbleService, apiKey) { _, title, text ->
            if (isServiceDestroyed) return@runJarvisScreenScanAsync
            showPopup(title, "$prefix$text", autoHide = true, hideDelayMs = 6500L)
            if (speakStep) speakHindi(text)
        }
    }

    private fun executeDeepLinkTeleport(target: String, arg: String, inGame: Boolean, prefix: String = "", speakStep: Boolean = true) {
        if (inGame) {
            val msg = "Game-Safe mode: match ke dauran bahar app nahi kholti."
            showPopup("🎮 Game-Safe Guard", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
            if (speakStep) speakHindi(msg)
            return
        }
        ioExecutor.execute {
            val out = AppLauncher.teleportTo(this@BubbleService, target, arg)
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("⚡ Jarvis Teleport", "$prefix${out.popupText}", autoHide = true, hideDelayMs = 3600L)
                if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
            }
        }
    }

    private fun executeTranslateOrSummarizeScreen(prefix: String = "", speakStep: Boolean = true) {
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (HinataAccessibilityService.isPaymentOrBankingPackage(fgPkg)) {
            val msg = "Safety rule: Payment ya banking screen read ya translate nahi karti."
            showPopup("🛡️ Lucy Safety", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
            if (speakStep) speakHindi(msg)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Screen translate karne")
        if (accErr.isNotEmpty()) {
            showPopup("Lucy Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        val isOwner = prefs.getBoolean("owner_mode", false)
        showPopup("🌐 Lucy Summary", "${prefix}Screen dekh rahi hoon...", autoHide = true, hideDelayMs = 3200L)
        ioExecutor.execute {
            val screenTxt = HinataAccessibilityService.readLiveScreenStrict()
            if (!HinataAccessibilityService.hasReadableScreenText(screenTxt)) {
                val emptyMsg = "Abhi screen par padhne layak koi text nahi dikh raha."
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    showPopup("🌐 Lucy Screen", "$prefix$emptyMsg", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi(emptyMsg)
                }
                return@execute
            }
            HinataDocReader.translateOrSummarizeScreenAsync(apiKey, screenTxt, isOwner) { summary ->
                if (isServiceDestroyed) return@translateOrSummarizeScreenAsync
                try {
                    getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("last_screen_summary", summary.replace(Regex("\\s+"), " ").trim().take(280))
                        .putLong("last_screen_at_ms", System.currentTimeMillis())
                        .apply()
                } catch (_: Exception) {}
                showPopup("🌐 Hindi Summary", "$prefix$summary", autoHide = true, hideDelayMs = 5000L)
                if (speakStep) speakHindi(summary)
            }
        }
    }

    private fun executeOpenDocumentReader(prefix: String = "", speakStep: Boolean = true) {
        removePopup(stopAudio = false)
        try {
            val i = Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_DOC_READER, true)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            startActivity(i)
            if (speakStep) speakHindi("Document ya PDF chuno, main padh kar suna dungi.")
        } catch (_: Exception) {
            showPopup("📄 Document Reader", "${prefix}Document reader open nahi ho saka.", autoHide = true)
        }
    }

    private fun executeShareLastScreenshot(targetWhatsApp: Boolean, prefix: String = "", speakStep: Boolean = true) {
        if (!HinataDeviceControls.hasMediaImagePermission(this)) {
            val msg = "Screenshot share ke liye Photos permission allow karein — app khol rahi hoon."
            showPopup("📸 Permission Needed", "$prefix$msg", autoHide = true, hideDelayMs = 3400L)
            if (speakStep) speakHindi(msg)
            try {
                val i = Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_REQUEST_IMAGES_PERM, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(i)
            } catch (_: Exception) {}
            return
        }
        HinataDeviceControls.shareLastScreenshotAsync(this, targetWhatsApp) { ok, msg ->
            if (isServiceDestroyed) return@shareLastScreenshotAsync
            showPopup("📸 Quick Share", "$prefix$msg", autoHide = true, hideDelayMs = 3400L)
            if (ok) notifyDone(msg)
            if (speakStep) speakHindi(msg)
        }
    }

    private fun executeShareLocation(prefix: String = "", speakStep: Boolean = true) {
        val (ok, msg) = HinataDeviceControls.openLocationShare(this)
        showPopup("📍 Location Share", "$prefix$msg", autoHide = true, hideDelayMs = 3400L)
        if (ok) notifyDone(msg)
        if (speakStep) speakHindi(msg)
    }

    private val DEVA_WORD_MAP = mapOf(
        "\u092F\u0947" to "ye",
        "\u092F\u0939" to "yah",
        "\u0935\u094B" to "wo",
        "\u0935\u0939" to "woh",
        "\u0938\u093E\u092E\u093E\u0928" to "saman",
        "\u0938\u092E\u093E\u0928" to "saman",
        "\u092A\u0941\u0930\u093E\u0928\u093E" to "purana",
        "\u092A\u0941\u0930\u093E\u0928\u0940" to "purani",
        "\u0928\u092F\u093E" to "naya",
        "\u0939\u0948" to "hai",
        "\u0939\u0948\u0902" to "hain",
        "\u0939\u0942\u0901" to "hoon",
        "\u0939\u0942\u0902" to "hoon",
        "\u0925\u093E" to "tha",
        "\u0925\u0940" to "thi",
        "\u0925\u0947" to "the",
        "\u092E\u0948\u0902" to "main",
        "\u092E\u0947\u0902" to "mein",
        "\u092E\u0947" to "me",
        "\u0915\u094B" to "ko",
        "\u0915\u093E" to "ka",
        "\u0915\u0940" to "ki",
        "\u0915\u0947" to "ke",
        "\u0938\u0947" to "se",
        "\u092A\u0930" to "par",
        "\u092A\u0947" to "pe",
        "\u0914\u0930" to "aur",
        "\u092F\u093E" to "ya",
        "\u092D\u0940" to "bhi",
        "\u0939\u0940" to "hi",
        "\u0928\u0939\u0940\u0902" to "nahi",
        "\u0928\u0939\u0940" to "nahi",
        "\u0939\u093E\u0901" to "haan",
        "\u0939\u093E\u0902" to "haan",
        "\u0915\u094D\u092F\u093E" to "kya",
        "\u0915\u094D\u092F\u094B\u0902" to "kyun",
        "\u0915\u0948\u0938\u0947" to "kaise",
        "\u0915\u0948\u0938\u093E" to "kaisa",
        "\u0915\u0948\u0938\u0940" to "kaisi",
        "\u0915\u0939\u093E\u0901" to "kahan",
        "\u0915\u0939\u093E\u0902" to "kahan",
        "\u0915\u092C" to "kab",
        "\u0915\u094C\u0928" to "kaun",
        "\u0915\u093F\u0924\u0928\u093E" to "kitna",
        "\u0915\u093F\u0924\u0928\u0947" to "kitne",
        "\u0924\u0941\u092E" to "tum",
        "\u0906\u092A" to "aap",
        "\u092E\u0947\u0930\u093E" to "mera",
        "\u092E\u0947\u0930\u0940" to "meri",
        "\u092E\u0947\u0930\u0947" to "mere",
        "\u0939\u092E" to "hum",
        "\u0907\u0938" to "is",
        "\u0909\u0938" to "us",
        "\u0907\u0938\u0915\u094B" to "isko",
        "\u0909\u0938\u0915\u094B" to "usko",
        "\u0907\u0938\u092E\u0947\u0902" to "isme",
        "\u0907\u0938\u092E\u0947" to "isme",
        "\u0905\u092D\u0940" to "abhi",
        "\u0906\u091C" to "aaj",
        "\u0915\u0932" to "kal",
        "\u0915\u0930" to "kar",
        "\u0915\u0930\u094B" to "karo",
        "\u0926\u094B" to "do",
        "\u0930\u0939\u093E" to "raha",
        "\u0930\u0939\u0940" to "rahi",
        "\u0930\u0939\u0947" to "rahe",
        "\u091C\u093E\u0928\u093E" to "jana",
        "\u091C\u093E\u0913" to "jao",
        "\u092C\u094B\u0932\u094B" to "bolo",
        "\u0932\u093F\u0916\u094B" to "likho",
        "\u092C\u0924\u093E\u0913" to "batao",
        "\u0926\u093F\u0916\u093E\u0913" to "dikhao",
        "\u0905\u091A\u094D\u091B\u093E" to "achha",
        "\u092C\u0939\u0941\u0924" to "bahut",
        "\u0925\u094B\u0921\u093C\u093E" to "thoda",
        "\u0925\u094B\u095C\u093E" to "thoda",
        "\u0920\u0940\u0915" to "theek",
        "\u091C\u0940" to "ji",
        "\u0938\u0930\u094D\u091A" to "search",
        "\u092C\u0949\u0915\u094D\u0938" to "box",
        "\u091C\u0947\u092E\u093F\u0928\u0940" to "gemini",
        "\u092F\u0939\u093E\u0901" to "yahan",
        "\u092F\u0939\u093E\u0902" to "yahan",
        "\u092F\u0939\u093E" to "yaha",
        "\u0938\u093E\u092E\u0928\u0947" to "samne",
        "\u0935\u0940\u0921\u093F\u092F\u094B" to "video",
        "\u092A\u094D\u0932\u0947" to "play",
        "\u091A\u0932\u093E\u0913" to "chalao",
        "\u092A\u0939\u0932\u093E" to "pehla",
        "\u0935\u093E\u0932\u093E" to "wala",
        "\u090F\u0915" to "ek",
        "\u0939\u093F\u0928\u093E\u0924\u093E" to "hinata",
        "\u0932\u0942\u0938\u0940" to "lucy",
        "\u091C\u093E\u0930\u094D\u0935\u093F\u0938" to "jarvis",
        "\u091F\u093E\u0907\u092A" to "type",
        "\u092A\u0947\u0938\u094D\u091F" to "paste",
        "\u0939\u093F\u0902\u0926\u0940" to "hindi"
    )

    private val DEVA_VOWELS = mapOf(
        '\u0905' to "a", '\u0906' to "aa", '\u0907' to "i", '\u0908' to "ee",
        '\u0909' to "u", '\u090A' to "oo", '\u090B' to "ri",
        '\u090D' to "e", '\u090E' to "e", '\u090F' to "e", '\u0910' to "ai",
        '\u0911' to "o", '\u0912' to "o", '\u0913' to "o", '\u0914' to "au"
    )

    private val DEVA_MATRAS = mapOf(
        '\u093E' to "a", '\u093F' to "i", '\u0940' to "i",
        '\u0941' to "u", '\u0942' to "oo", '\u0943' to "ri",
        '\u0945' to "e", '\u0946' to "e", '\u0947' to "e", '\u0948' to "ai",
        '\u0949' to "o", '\u094A' to "o", '\u094B' to "o", '\u094C' to "au"
    )

    private val DEVA_CONSONANTS = mapOf(
        '\u0915' to "k", '\u0916' to "kh", '\u0917' to "g", '\u0918' to "gh", '\u0919' to "ng",
        '\u091A' to "ch", '\u091B' to "chh", '\u091C' to "j", '\u091D' to "jh", '\u091E' to "ny",
        '\u091F' to "t", '\u0920' to "th", '\u0921' to "d", '\u0922' to "dh", '\u0923' to "n",
        '\u0924' to "t", '\u0925' to "th", '\u0926' to "d", '\u0927' to "dh", '\u0928' to "n",
        '\u092A' to "p", '\u092B' to "ph", '\u092C' to "b", '\u092D' to "bh", '\u092E' to "m",
        '\u092F' to "y", '\u0930' to "r", '\u0931' to "r", '\u0932' to "l", '\u0933' to "l", '\u0935' to "v",
        '\u0936' to "sh", '\u0937' to "sh", '\u0938' to "s", '\u0939' to "h",
        '\u0958' to "q", '\u0959' to "kh", '\u095A' to "gh", '\u095B' to "z",
        '\u095C' to "d", '\u095D' to "dh", '\u095E' to "f", '\u095F' to "y"
    )

    private fun isDevanagariChar(c: Char): Boolean = c in '\u0900'..'\u097F'

    private fun normalizeDevanagariNuktaPairs(word: String): String {
        return word
            .replace("\u0915\u093C", "\u0958")
            .replace("\u0916\u093C", "\u0959")
            .replace("\u0917\u093C", "\u095A")
            .replace("\u091C\u093C", "\u095B")
            .replace("\u0921\u093C", "\u095C")
            .replace("\u0922\u093C", "\u095D")
            .replace("\u092B\u093C", "\u095E")
            .replace("\u092F\u093C", "\u095F")
    }

    private fun transliterateDevanagariWord(rawWord: String): String {
        val norm = normalizeDevanagariNuktaPairs(rawWord)
        DEVA_WORD_MAP[norm]?.let { return it }

        val sb = StringBuilder()
        var i = 0
        val n = norm.length
        while (i < n) {
            val ch = norm[i]
            if (ch in '\u0966'..'\u096F') {
                sb.append(('0'.code + (ch.code - 0x0966)).toChar())
                i++
                continue
            }
            val vowel = DEVA_VOWELS[ch]
            if (vowel != null) {
                sb.append(vowel)
                i++
                continue
            }
            val cons = DEVA_CONSONANTS[ch]
            if (cons != null) {
                sb.append(cons)
                val next = if (i + 1 < n) norm[i + 1] else '\u0000'
                if (next == '\u094D') {
                    // Halant suppresses inherent vowel
                    i += 2
                    continue
                }
                val matra = DEVA_MATRAS[next]
                if (matra != null) {
                    sb.append(matra)
                    i += 2
                    continue
                }
                // Inherent schwa 'a': drop at end of word, keep internally
                if (i + 1 < n && norm[i + 1] != '\u0964' && norm[i + 1] != '\u0965') {
                    sb.append('a')
                }
                i++
                continue
            }
            when (ch) {
                '\u0902' -> {
                    val nextC = if (i + 1 < n) norm[i + 1] else '\u0000'
                    sb.append(if (nextC in '\u092A'..'\u092E') 'm' else 'n')
                }
                '\u0901' -> sb.append('n')
                '\u0903' -> sb.append('h')
                '\u094D', '\u093C' -> {}
                '\u0964', '\u0965' -> sb.append('.')
                else -> if (!isDevanagariChar(ch)) sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private fun devanagariToHinglish(text: String): String {
        if (text.isEmpty() || text.none { isDevanagariChar(it) }) return text
        val out = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            if (isDevanagariChar(text[i])) {
                val start = i
                while (i < n && isDevanagariChar(text[i])) i++
                out.append(transliterateDevanagariWord(text.substring(start, i)))
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun polishHinglishSpellings(text: String): String {
        return text
            .replace(Regex("\\b(?:klas|klaas)\\b", RegexOption.IGNORE_CASE), "class")
            .replace(Regex("\\b(?:skul|skool)\\b", RegexOption.IGNORE_CASE), "school")
            .replace(Regex("\\b(?:mesaj|mesej|maisej)\\b", RegexOption.IGNORE_CASE), "message")
            .replace(Regex("\\b(?:kalaj|kalej|kolaj)\\b", RegexOption.IGNORE_CASE), "college")
            .replace(Regex("\\b(?:ekzam|exaam|igzam)\\b", RegexOption.IGNORE_CASE), "exam")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun cleanExtractedDictationPayload(rawPayload: String, applyHinglishPolish: Boolean = true): String? {
        var cleaned = rawPayload
            .replace(Regex("^(?:karo|kar\\s+do|do|dijiye|please|plz|:|,|-|—|\\.)+\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*(?:please|plz)$", RegexOption.IGNORE_CASE), "")
            .trim()
            .trim('"', '\'', '\u2018', '\u2019', '\u201C', '\u201D', ' ')
        // Strip repeated leading dictation filler tokens ("ki ", "ke ", "likho ", "type karo ")
        val leadFillerRx = Regex("^(?:ki|ke|likho|likh\\s+do|type\\s+kar\\s*do|type\\s+karo|type)\\b[\\s,:]*", RegexOption.IGNORE_CASE)
        var guard = 0
        while (guard < 4 && leadFillerRx.containsMatchIn(cleaned)) {
            cleaned = cleaned.replace(leadFillerRx, "").trim()
            guard++
        }
        if (applyHinglishPolish && cleaned.isNotBlank()) {
            cleaned = polishHinglishSpellings(cleaned)
        }
        return cleaned.ifBlank { null }
    }

    private fun extractActiveBoxDictationText(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val lowerRaw = trimmed.lowercase()
        if (Regex("^(?:please\\s+)?(?:reply|jawab|\\u0930\\u093F\\u092A\\u094D\\u0932\\u093E\\u0908|\\u091C\\u0935\\u093E\\u092C)(?:\\s|$)", RegexOption.IGNORE_CASE).containsMatchIn(lowerRaw)) {
            return null
        }
        if (Regex("(?:ko\\s+hata\\s*k[ae]r|hata\\s*k[ae]r|ki\\s+jagah|\\breplace\\b.*\\bwith\\b|\\u0939\\u091F\\u093E\\u0915\\u0930|\\u0915\\u0940\\s+\\u091C\\u0917\\u0939|pichh?la\\s+(?:shabd|word)|last\\s+word)", RegexOption.IGNORE_CASE).containsMatchIn(lowerRaw)) {
            return null
        }
        val keepHindiScript = Regex("(?:hindi|devanagari|\\u0939\\u093F\\u0902\\u0926\\u0940)\\s+(?:mein|me|bhasha\\s+mein|\\u092E\\u0947\\u0902|\\u092E\\u0947)\\s+(?:likho|likh\\s+do|type|\\u0932\\u093F\\u0916\\u094B|\\u0932\\u093F\\u0916\\s+\\u0926\\u094B|\\u091F\\u093E\\u0907\\u092A)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        val working = if (keepHindiScript) trimmed else devanagariToHinglish(trimmed)
        val workLower = working.lowercase()

        val hasBoxTarget = Regex("(?:search|message|chat|input|text|prompt|gemini|chatgpt|google|youtube|whatsapp)?\\s*box\\s+(?:mein|me|par|pe)|gemini\\s+(?:k[aei]\\s+)?(?:search\\s+)?(?:box\\s+)?(?:mein|me|par|pe)", RegexOption.IGNORE_CASE).containsMatchIn(workLower)
        val hasDictVerb = Regex("(?:^|\\s)(?:type\\s+kar\\s*do|type\\s+karo|type|likho|likh\\s+dijiye|likh\\s+do|paste\\s+kar\\s*do|paste\\s+karo|write\\s+down|write|\\u0932\\u093F\\u0916\\u094B|\\u0932\\u093F\\u0916\\s+\\u0926\\u094B|\\u091F\\u093E\\u0907\\u092A\\s+\\u0915\\u0930\\u094B)(?:\\s|[,:;.!?]|$)", RegexOption.IGNORE_CASE).containsMatchIn(workLower)
        if (!hasBoxTarget && !hasDictVerb) return null

        // 1. Explicit quoted text inside a dictation command (e.g. Lucy Gemini ke search box mein 'ye saman purana hai' likho)
        val quotedRx = Regex("(?<![A-Za-z0-9])['\"\\u2018\\u201C]([^'\"\\u2018\\u2019\\u201C\\u201D]{1,400})['\"\\u2019\\u201D](?![A-Za-z0-9])")
        val quotedMatch = quotedRx.find(working)
        if (quotedMatch != null) {
            val qInner = cleanExtractedDictationPayload(quotedMatch.groupValues[1], applyHinglishPolish = !keepHindiScript)
            if (qInner != null) return qInner
        }

        // 2. Trailing dictation verb at end (e.g. Lucy Gemini ke search box mein ye saman purana hai likho)
        val trailingVerbRx = Regex("\\s+(?:type\\s+kar\\s+do|type\\s+karo|likh\\s+dijiye|likh\\s+do|likho|paste\\s+kar\\s+do|paste\\s+karo|write\\s+down|write|\\u0932\\u093F\\u0916\\u094B|\\u0932\\u093F\\u0916\\s+\\u0926\\u094B|\\u091F\\u093E\\u0907\\u092A\\s+\\u0915\\u0930\\u094B)(?:\\s+(?:please|plz))?[.!?\\s]*$", RegexOption.IGNORE_CASE)
        val prefixWrapperRx = Regex(
            "^(?:(?:hinata|heena|lucy|jarvis|mary|ld|hey|ok|please|plz|zara|bhai|yaar|ek\\s+kaam\\s+karo|hindi|devanagari|\\u0939\\u093F\\u0902\\u0926\\u0940)[\\s,:]+)*(?:(?:(?:gemini|chatgpt|google|youtube|whatsapp|chrome|instagram|this|current|active|yahan|yaha|is|isme|is\\s+me|is\\s+mein|uski|uske|uska)[\\s,:]+)*(?:k[aei]\\s+)?(?:search|message|chat|input|text|prompt)?\\s*(?:box|bar|field|mein|me|par|pe)[\\s,:]+)*(?:(?:yahan|yaha|isme|is\\s+mein|is\\s+me)[\\s,:]+)*",
            RegexOption.IGNORE_CASE
        )

        // Check pre-verb pattern FIRST only if a dictation verb appears BEFORE trailing payload
        val tier1Pre = Regex(
            "(?:gemini\\s+(?:k[aei]\\s+)?(?:search\\s+)?box\\s+(?:mein|me|par|pe)|search\\s+box\\s+(?:mein|me|par|pe)|(?:chat|input|message)\\s+box\\s+(?:mein|me|par|pe)|box\\s+(?:mein|me|par|pe)|gemini\\s+(?:mein|me|par|pe)|hindi\\s+(?:mein|me)\\s+|\\u0939\\u093F\\u0902\\u0926\\u0940\\s+(?:\\u092E\\u0947\\u0902|\\u092E\\u0947)\\s+)?(?:type\\s+kar\\s+do|type\\s+karke|type\\s+karo|paste\\s+kar\\s+do|paste\\s+karo|likh\\s+dijiye|likh\\s+do|likho|\\u0932\\u093F\\u0916\\u094B|\\u0932\\u093F\\u0916\\s+\\u0926\\u094B|\\u091F\\u093E\\u0907\\u092A\\s+\\u0915\\u0930\\u094B)[:;,\\-—\\s]+",
            RegexOption.IGNORE_CASE
        )
        val tier2Start = Regex(
            "^(?:(?:hinata|heena|lucy|jarvis|mary|ld|hey|ok|please|plz|zara|yahan|yaha|isme|is\\s+mein|is\\s+me|\\u092F\\u0939\\u093E\\u0901|\\u092F\\u0939\\u093E)\\s*[:,]?\\s*)*(?:type|likho|write\\s+down|write|\\u0932\\u093F\\u0916\\u094B|\\u091F\\u093E\\u0907\\u092A)[:;,\\-—\\s]+",
            RegexOption.IGNORE_CASE
        )

        val trailingMatch = trailingVerbRx.find(working)
        val preMatch = tier1Pre.find(working) ?: tier2Start.find(working)
        if (trailingMatch != null && (preMatch == null || preMatch.range.last >= trailingMatch.range.first)) {
            val withoutEnd = working.substring(0, trailingMatch.range.first).trim()
            val strippedFront = withoutEnd.replace(prefixWrapperRx, "").trim()
            val core = cleanExtractedDictationPayload(strippedFront, applyHinglishPolish = !keepHindiScript)
            if (core != null) return core
        }

        if (preMatch != null) {
            val afterPre = working.substring(preMatch.range.last + 1).trim()
            val strippedAfter = afterPre.replace(prefixWrapperRx, "").trim()
            val core = cleanExtractedDictationPayload(strippedAfter.ifEmpty { afterPre }, applyHinglishPolish = !keepHindiScript)
            if (core != null) return core
        }
        return null
    }

    private fun hasShortStepCue(raw: String): Boolean {
        val norm = devanagariToHinglish(raw).lowercase()
        return Regex("\\b(thoda|thoda\\s+sa|halka|halka\\s+sa|slight|slightly|zara|little|bit)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(norm)
    }

    private fun hasExplicitMiniPlayerTrigger(raw: String): Boolean {
        val norm = devanagariToHinglish(raw).lowercase()
        return Regex("(mini|chhot[ae]\\s*window|floating|small\\s*window)", RegexOption.IGNORE_CASE)
            .containsMatchIn(norm)
    }

    private fun isFallbackFakeMiniQuery(q: String): Boolean {
        val c = q.trim().lowercase()
        return c.isEmpty() || c == "hindi love song" || c == "video" || c == "song" || c == "play karo" || c == "video chalao"
    }

    private fun isContextualOnScreenVideoCommand(raw: String): Boolean {
        if (hasExplicitMiniPlayerTrigger(raw)) return false
        val norm = devanagariToHinglish(raw).lowercase()
        if (!norm.contains("video")) return false
        val hasContextualPointer = Regex("\\b(ye|yeh|is|samne|saamne|pehla|pehle|first|this|that|current|front|usko|isko|screen)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(norm)
        val hasPlayAction = Regex("\\b(play|chalao|chala\\s+do|open|kholo|start)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(norm)
        if (hasContextualPointer && hasPlayAction) return true
        // Also match bare "<wake> video play karo / video chalao" without a song title
        val bare = norm
            .replace(Regex("^(?:(?:hinata|heena|lucy|jarvis|mary|ld|hey|ok|please|plz|bhai|sir|abhi|zara)\\b[\\s,:]*)+"), "")
            .trim()
        return Regex("^(?:ek\\s+)?video\\s+(?:ko\\s+)?(?:play\\s+kar\\s*do|play\\s+karo|play|chalao|chala\\s+do|open\\s+karo)$|^play\\s+video$").matches(bare)
    }

    private fun executePlayVisibleScreenVideo(fgPkg: String) {
        if (AppLauncher.isPaymentOrBankingPackage(fgPkg) || CommandParser.isGamePackage(fgPkg)) {
            val msg = "Safety rule: Payment ya game screen par auto-click disabled hai."
            showPopup("Lucy Safety", msg, autoHide = true, hideDelayMs = 3000L)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Video play karne")
        if (accErr.isNotEmpty()) {
            showPopup("Lucy Accessibility", accErr, autoHide = true, hideDelayMs = 3800L)
            speakHindi(accErr)
            return
        }
        removePopup(stopAudio = false)
        val clicked = HinataAccessibilityService.clickVisibleVideoOnScreen()
        keepCustomBubblePill = true
        showListeningPillNearBubble(if (clicked) "Playing ✓" else "Video nahi mila", autoHideMs = 1700L)
        if (!clicked) {
            speakHindi("Screen par play karne layak video nahi mila.")
        }
    }

    private fun handleUniversalBubbleCommand(raw: String) {
        lastSpokenCommand = raw.trim()
        memoryDb?.logDailyInteractionAsync(raw)
        BossHabitEngine.observeQueryAndLog(this, raw)
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        val inGame = CommandParser.isGamePackage(fgPkg)

        if (Regex("(?:nayi\\s+baat\\s+shuru\\s+karo|new\\s+topic|context\\s+clear\\s+karo|fresh\\s+chat|\\u0928\\u0908\\s+\\u092C\\u093E\\u0924\\s+\\u0936\\u0941\\u0930\\u0942)", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            clearBubbleChatHistory()
            val msg = "Nayi baat shuru karte hain — batao kya scene hai?"
            showPopup("Lucy Context Cleared", msg, autoHide = true, hideDelayMs = 2800L)
            speakHindi(msg)
            return
        }

        appendBubbleTurn("user", raw)

        val pendingDisamb = pendingDisambiguation
        if (pendingDisamb != null) {
            if (System.currentTimeMillis() > pendingDisamb.expiresAtMs) {
                pendingDisambiguation = null
            } else {
                val chosen = resolveDisambiguatedChoice(raw, pendingDisamb.matches)
                if (chosen != null) {
                    pendingDisambiguation = null
                    executeResolvedIrreversibleOrAsk(
                        intentType = pendingDisamb.intentType,
                        recipient = chosen,
                        messageBody = pendingDisamb.messageBody,
                        remainingActions = pendingDisamb.remainingActions
                    )
                    return
                }
                if (Regex("^(?:nahi|cancel|chhodo|mat\\s*karo|नहीं|कैंसल)$", RegexOption.IGNORE_CASE).containsMatchIn(raw.trim())) {
                    pendingDisambiguation = null
                    showPopup("Lucy", "Theek hai, cancel kar diya.", autoHide = true, hideDelayMs = 2200L)
                    speakHindi("Theek hai, cancel kar diya.")
                    return
                }
                pendingDisambiguation = null
            }
        }

        val pendingIrrev = pendingIrreversibleConfirm
        if (pendingIrrev != null) {
            if (System.currentTimeMillis() > pendingIrrev.expiresAtMs) {
                pendingIrreversibleConfirm = null
            } else {
                val lowReply = raw.lowercase().trim()
                if (Regex("^(?:haan|han|yes|ok|okay|theek|thik|bhej\\s*do|bhejo|laga\\s*do|call\\s*karo|kar\\s*do|हां|हाँ|भेज\\s*दो|लगा\\s*दो|कॉल\\s*करो)(?:[\\s,.!]|$)").containsMatchIn(lowReply)) {
                    pendingIrreversibleConfirm = null
                    if (pendingIrrev.intentType == "phone_call") {
                        val out = AppLauncher.openDialer(this, pendingIrrev.recipientName, pendingIrrev.recipientNumber)
                        presentLaunchOutcome(out, hideDelayMs = 3500L)
                    } else {
                        val out = AppLauncher.openWhatsAppChatWithPrefill(this, pendingIrrev.recipientNumber, pendingIrrev.messageBody)
                        if (out.ok) {
                            pendingWhatsAppConfirm = PendingWhatsAppConfirm(
                                recipient = pendingIrrev.recipientName,
                                messageText = pendingIrrev.messageBody,
                                expiresAtMs = System.currentTimeMillis() + 45_000L
                            )
                        }
                        presentLaunchOutcome(out, hideDelayMs = 4500L)
                    }
                    if (pendingIrrev.remainingActions.isNotEmpty()) {
                        mainHandler.postDelayed({
                            runStructuredActionQueue(pendingIrrev.remainingActions, 0, raw, inGame, mutableListOf())
                        }, 900L)
                    }
                    return
                }
                if (Regex("^(?:nahi|na|no|cancel|mat\\s*(?:bhejo|laga|karo)|नहीं|कैंसल)(?:[\\s,.!]|$)").containsMatchIn(lowReply)) {
                    pendingIrreversibleConfirm = null
                    showPopup("Lucy", "Theek hai, action cancel kar diya.", autoHide = true, hideDelayMs = 2400L)
                    speakHindi("Theek hai, nahi kiya.")
                    return
                }
                pendingIrreversibleConfirm = null
            }
        }

        val pendingWa = pendingWhatsAppConfirm
        if (pendingWa != null) {
            if (System.currentTimeMillis() > pendingWa.expiresAtMs) {
                pendingWhatsAppConfirm = null
            } else {
                val lowReply = raw.lowercase().trim()
                if (Regex("^(?:haan|han|yes|ok|okay|theek|thik|bhej\\s*do|bhejo|send\\s*karo|send|kar\\s*do|हां|हाँ|भेज\\s*दो|भेजो|सेंड\\s*करो)(?:[\\s,.!]|$)").containsMatchIn(lowReply)) {
                    pendingWhatsAppConfirm = null
                    val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "WhatsApp send tap karne")
                    if (accErr.isNotEmpty()) {
                        showPopup("Lucy WhatsApp", accErr, autoHide = true, hideDelayMs = 3400L)
                        speakHindi(accErr)
                    } else {
                        val sent = HinataAccessibilityService.clickWhatsAppSendButton()
                        val msg = if (sent) "${pendingWa.recipient} ko message bhej diya." else "WhatsApp Send button screen par nahi mila — chat mein check karke tap karein."
                        showPopup("💬 WhatsApp Send", msg, autoHide = true, hideDelayMs = 2800L)
                        suppressNextFollowUp = true
                        speakHindi(msg)
                    }
                    return
                }
                if (Regex("^(?:nahi|na|no|cancel|mat\\s*bhejo|ruk|chhod\\s*do|नहीं|मत\\s*भेजो|कैंसल)(?:[\\s,.!]|$)").containsMatchIn(lowReply)) {
                    pendingWhatsAppConfirm = null
                    val msg = "Theek hai, draft likha hai, send nahi kiya."
                    showPopup("💬 WhatsApp Draft", msg, autoHide = true, hideDelayMs = 2600L)
                    suppressNextFollowUp = true
                    speakHindi(msg)
                    return
                }
                pendingWhatsAppConfirm = null
            }
        }

        val bargeMatch = Regex("^(?:ruko|suno|chhodo|ruk\\s*jao|रुको|सुनो|छोड़ो)[\\s,:.-]*(.*)$", RegexOption.IGNORE_CASE).find(raw.trim())
        if (bargeMatch != null) {
            stopSpeaking()
            val remainder = bargeMatch.groupValues[1].trim()
            if (remainder.isEmpty()) {
                followUpCycleCountForTurn = 0
                suppressNextFollowUp = false
                lastCommandHadBubbleVoiceOrigin = true
                showPopup("Lucy", "Haan sun rahi hoon, bolo.", autoHide = true, hideDelayMs = 2200L)
                speakHindi("Haan sun rahi hoon, bolo.")
                return
            }
            handleUniversalBubbleCommand(remainder)
            return
        }

        val preCmd = CommandParser.parse(raw, hasApiKey = false, inGame = inGame)
        if (preCmd is ParsedCommand.UndoLastAction) {
            executeUndoLastAction()
            return
        }
        if (preCmd is ParsedCommand.CleanComposeReply) {
            executeCleanComposeReply(raw)
            return
        }
        if (preCmd is ParsedCommand.DeleteLastWord) {
            lastUndoAction = UndoAction.EditableText(HinataAccessibilityService.readFocusedEditableText())
            val (ok, msg) = HinataAccessibilityService.deleteLastWordInFocusedField()
            keepCustomBubblePill = true
            showListeningPillNearBubble(if (ok) msg else "Nahi hua", autoHideMs = 1700L)
            return
        }
        if (preCmd is ParsedCommand.FindAndReplaceText) {
            lastUndoAction = UndoAction.EditableText(HinataAccessibilityService.readFocusedEditableText())
            val oldFix = polishHinglishSpellings(devanagariToHinglish(preCmd.oldText))
            val newFix = polishHinglishSpellings(devanagariToHinglish(preCmd.newText))
            val (ok, msg) = HinataAccessibilityService.findAndReplaceInFocusedField(oldFix, newFix)
            keepCustomBubblePill = true
            showListeningPillNearBubble(msg, autoHideMs = 1900L)
            if (!ok) speakHindi(msg)
            return
        }

        if (isContextualOnScreenVideoCommand(raw)) {
            executePlayVisibleScreenVideo(fgPkg)
            return
        }

        val dictationText = extractActiveBoxDictationText(raw)
        if (dictationText != null) {
            if (AppLauncher.isPaymentOrBankingPackage(fgPkg)) {
                val msg = "Safety rule: Payment apps mein type nahi karti."
                showPopup("Lucy Safety", msg, autoHide = true, hideDelayMs = 3200L)
                speakHindi("Safety ke liye payment apps mein type nahi karti.")
                return
            }
            lastUndoAction = UndoAction.EditableText(HinataAccessibilityService.readFocusedEditableText())
            val typed = HinataAccessibilityService.typeTextIntoFocusedField(dictationText)
            if (!typed) {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("Lucy Text", dictationText))
                } catch (_: Exception) {}
            }
            keepCustomBubblePill = true
            showListeningPillNearBubble(if (typed) "Typed ✓" else "Copied ✓", autoHideMs = 1500L)
            return
        }

        when (val cmd = CommandParser.parse(raw, hasApiKey = apiKey.isNotEmpty(), inGame = inGame, foregroundPkg = fgPkg)) {
            is ParsedCommand.CompoundCommands -> {
                executeCompoundCommands(cmd.clauses, fgPkg, inGame)
            }
            is ParsedCommand.OpenNotifications -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Notification panel kholne")
                if (accErr.isNotEmpty()) {
                    showPopup("Lucy Accessibility", accErr, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(accErr)
                } else {
                    removePopup(stopAudio = false)
                    val ok = HinataAccessibilityService.performOpenNotifications()
                    val msg = if (ok) "Notification panel khol diya." else "Notification panel nahi khula."
                    showPopup("Lucy Notification Shade", msg, autoHide = true, hideDelayMs = 2000L)
                    if (!ok) speakHindi(msg)
                }
            }
            is ParsedCommand.OpenQuickSettings -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Quick Settings kholne")
                if (accErr.isNotEmpty()) {
                    showPopup("Lucy Accessibility", accErr, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(accErr)
                } else {
                    removePopup(stopAudio = false)
                    val ok = HinataAccessibilityService.performQuickSettings()
                    val msg = if (ok) "Quick Settings khol diya." else "Quick Settings nahi khula."
                    showPopup("Lucy Control Panel", msg, autoHide = true, hideDelayMs = 2000L)
                    if (!ok) speakHindi(msg)
                }
            }
            is ParsedCommand.YouTubeSeek -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Video seek karne")
                if (accErr.isNotEmpty()) {
                    showPopup("Lucy Accessibility", accErr, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(accErr)
                } else {
                    removePopup(stopAudio = false)
                    val ok = HinataAccessibilityService.seekYouTubeVideo(cmd.forward)
                    keepCustomBubblePill = true
                    showListeningPillNearBubble(if (ok) (if (cmd.forward) "+10s ⏩" else "-10s ⏪") else "Seek nahi hua", autoHideMs = 1200L)
                    scheduleMediaAutoResumeIfNeeded()
                }
            }
            is ParsedCommand.YouTubeNextPrev -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Video badalne")
                if (accErr.isNotEmpty()) {
                    showPopup("Lucy Accessibility", accErr, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(accErr)
                } else {
                    removePopup(stopAudio = false)
                    HinataAccessibilityService.clickYouTubeNextPrev(cmd.next) { ok ->
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            keepCustomBubblePill = true
                            showListeningPillNearBubble(if (ok) (if (cmd.next) "Next Video ✓" else "Prev Video ✓") else "Button nahi mila", autoHideMs = 1500L)
                            scheduleMediaAutoResumeIfNeeded()
                        }
                    }
                }
            }
            is ParsedCommand.ClickByText -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Click karne")
                if (accErr.isNotEmpty()) {
                    showPopup("Lucy Accessibility", accErr, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(accErr)
                } else {
                    removePopup(stopAudio = false)
                    val ok = HinataAccessibilityService.clickNodeByText(cmd.label)
                    keepCustomBubblePill = true
                    showListeningPillNearBubble(if (ok) "Tapped ✓" else "${cmd.label} nahi mila", autoHideMs = 1500L)
                }
            }
            is ParsedCommand.AutoScrollReels -> {
                val accErr = if (cmd.enable) HinataAccessibilityService.getAccessibilityProblemMessage(this, "Auto scroll chalane") else ""
                if (accErr.isNotEmpty()) {
                    showPopup("Lucy Accessibility", accErr, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(accErr)
                } else if (cmd.enable) {
                    removePopup(stopAudio = false)
                    HinataAccessibilityService.startAutoScrollReels()
                    val msg = "Auto-scroll shuru kar diya hai."
                    showPopup("🎬 Auto-Scroll ON", msg, autoHide = true, hideDelayMs = 2200L)
                    speakHindi(msg)
                } else {
                    HinataAccessibilityService.stopAutoScrollReels()
                    val msg = "Auto-scroll band kar diya."
                    showPopup("🎬 Auto-Scroll OFF", msg, autoHide = true, hideDelayMs = 2000L)
                    speakHindi(msg)
                }
            }
            is ParsedCommand.FindAndReplaceText -> {
                val (ok, msg) = HinataAccessibilityService.findAndReplaceInFocusedField(
                    polishHinglishSpellings(devanagariToHinglish(cmd.oldText)),
                    polishHinglishSpellings(devanagariToHinglish(cmd.newText))
                )
                keepCustomBubblePill = true
                showListeningPillNearBubble(msg, autoHideMs = 1900L)
                if (!ok) speakHindi(msg)
            }
            is ParsedCommand.DeleteLastWord -> {
                val (ok, msg) = HinataAccessibilityService.deleteLastWordInFocusedField()
                keepCustomBubblePill = true
                showListeningPillNearBubble(if (ok) msg else "Nahi hua", autoHideMs = 1700L)
            }
            is ParsedCommand.SafetyPaymentRefusal -> {
                val msg = "Safety rule: Payment sirf aap khud karein."
                showPopup("Lucy Safety", msg, autoHide = true, hideDelayMs = 3500L)
                speakHindi("Safety ke liye main payment ya paise transfer nahi karti.")
            }
            is ParsedCommand.SetUniversalSleepTimer -> {
                executeSetUniversalSleepTimer(cmd.minutes)
            }
            is ParsedCommand.RunSelfAudit -> {
                ioExecutor.execute {
                    val accOk = HinataAccessibilityService.isServiceBound()
                    val notifOk = HinataNotificationListener.isListenerConnected()
                    val bb = HinataBlackBoxLogger.getSnapshotReadOnly(this@BubbleService)
                    val errCnt = bb.optInt("totalRecordedErrors", 0)
                    val avgLat = bb.optLong("avgLatencyMs", 0L)
                    val summary = "Acc: ${if (accOk) "OK" else "OFF"} • Notif: ${if (notifOk) "OK" else "OFF"} • Black-Box Errors: $errCnt${if (avgLat > 0L) " • Avg AI: ${avgLat}ms" else ""}"
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        showPopup("Read-Only Self-Audit", summary, autoHide = true, hideDelayMs = 4500L)
                        val speakMsg = if (errCnt == 0 && accOk && notifOk) {
                            "Sir! Read-only scan complete: sab services connected hain aur zero runtime errors mile."
                        } else {
                            "Sir! Scan complete: ${if (!accOk) "Accessibility off hai, " else ""}${if (!notifOk) "Notification access off hai, " else ""}aur Black-Box me $errCnt errors record hain. Full copyable report main app Settings me dekh sakte hain."
                        }
                        speakHindi(speakMsg)
                    }
                }
            }
            is ParsedCommand.GmailSmartTriage -> {
                executeGmailSmartTriage(apiKey, inGame)
            }
            is ParsedCommand.ReadNamedEmail -> {
                executeReadNamedEmail(cmd.query, apiKey, inGame)
            }
            is ParsedCommand.ReadSocialOrWebArticle -> {
                executeReadSocialFeedPost(cmd.summarize, cmd.zoneHint, cmd.topicHint, apiKey)
            }
            is ParsedCommand.CleanComposeReply -> {
                executeCleanComposeReply(raw)
            }
            is ParsedCommand.SetCompanionMode -> {
                executeSetCompanionMode(cmd.enableWarmCompanion)
            }
            is ParsedCommand.ClipboardVaultCommand -> {
                executeClipboardVaultCommand(cmd, fgPkg)
            }
            is ParsedCommand.UndoLastAction -> {
                executeUndoLastAction()
            }
            is ParsedCommand.OfflineMathOrUnit -> {
                val off = OfflineBrain.tryEvaluate(this, cmd.expression)
                if (off != null) {
                    showPopup(off.title, off.displayText, autoHide = true, hideDelayMs = 4500L)
                    speakHindi(off.speakText)
                } else {
                    routeViaAiPlannerOrFallback(apiKey, raw, inGame)
                }
            }
            is ParsedCommand.JarvisProtocol -> {
                executeJarvisProtocol(cmd.protocol, inGame = inGame)
            }
            is ParsedCommand.JarvisStatusReport -> {
                executeJarvisTacticalHud()
            }
            is ParsedCommand.JarvisScreenScan -> {
                executeJarvisScreenScan(apiKey)
            }
            is ParsedCommand.DeepLinkTeleport -> {
                executeDeepLinkTeleport(cmd.target, cmd.arg, inGame = inGame)
            }
            is ParsedCommand.CancelUniversalSleepTimer -> {
                executeCancelUniversalSleepTimer()
            }
            is ParsedCommand.ReadNotifications -> {
                executeReadNotifications()
            }
            is ParsedCommand.ReplyNotification -> {
                executeReplyNotification(cmd.text)
            }
            is ParsedCommand.ToggleFlashlight -> {
                executeToggleFlashlight(cmd.enable)
            }
            is ParsedCommand.TakeScreenshot -> {
                executeTakeScreenshot()
            }
            is ParsedCommand.AdjustVolume -> {
                executeAdjustVolume(cmd.mode, cmd.percent, cmd.stream)
            }
            is ParsedCommand.SendWhatsAppMessage -> {
                if (inGame || AppLauncher.isPaymentOrBankingPackage(fgPkg)) {
                    val msg = "Safety rule: Abhi WhatsApp automate nahi karti."
                    showPopup("Lucy Safety", msg, autoHide = true, hideDelayMs = 3000L)
                    speakHindi(msg)
                    return
                }
                val cleanBody = devanagariToHinglish(cmd.messageText).trim().ifEmpty { cmd.messageText.trim() }
                ioExecutor.execute {
                    val matches = AppLauncher.lookupContactMatches(this@BubbleService, cmd.recipientName, maxMatches = 4)
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        if (matches.size >= 2) {
                            pendingDisambiguation = PendingDisambiguation(
                                intentType = "whatsapp_message",
                                matches = matches,
                                messageBody = cleanBody,
                                remainingActions = emptyList(),
                                expiresAtMs = System.currentTimeMillis() + 40_000L
                            )
                            val opts = matches.take(2).joinToString(" ya ") { it.first }
                            val qAsk = "Kaunse ${cmd.recipientName} ko — $opts?"
                            showPopup("💬 Contact Chunein", qAsk, autoHide = true, hideDelayMs = 5200L)
                            speakHindi(qAsk)
                            return@post
                        }
                        val targetMatch = matches.firstOrNull()
                        if (targetMatch != null) {
                            executeResolvedIrreversibleOrAsk("whatsapp_message", targetMatch, cleanBody, emptyList())
                        } else {
                            val out = AppLauncher.openWhatsAppChatWithPrefill(this@BubbleService, cmd.recipientName, cleanBody)
                            presentLaunchOutcome(out, hideDelayMs = 5200L)
                        }
                    }
                }
            }
            is ParsedCommand.ToggleDnd -> {
                executeToggleDnd(cmd.enable)
            }
            is ParsedCommand.OpenWifiPanel -> {
                executeOpenWifiPanel()
            }
            is ParsedCommand.OpenBluetoothSettings -> {
                executeOpenBluetoothSettings()
            }
            is ParsedCommand.CheckBatteryStatus -> {
                executeBatteryStatus()
            }
            is ParsedCommand.TranslateOrSummarizeScreen -> {
                executeTranslateOrSummarizeScreen()
            }
            is ParsedCommand.OpenDocumentReader -> {
                executeOpenDocumentReader()
            }
            is ParsedCommand.ShareLastScreenshot -> {
                executeShareLastScreenshot(cmd.targetWhatsApp)
            }
            is ParsedCommand.ShareLocation -> {
                executeShareLocation()
            }
            is ParsedCommand.MorningBriefRoutine -> {
                executeMorningBrief()
            }
            is ParsedCommand.GoodNightRoutine -> {
                executeGoodNight(cmd.alarmHour, cmd.alarmMinute, cmd.sleepMinutes, inGame, cmd.raw)
            }
            is ParsedCommand.FocusModeRoutine -> {
                executeFocusMode(cmd.timerSeconds, inGame)
            }
            is ParsedCommand.SetDefaultMorningAlarm -> {
                HinataRoutines.saveDefaultMorningAlarm(this, cmd.hour, cmd.minute)
                val t = HinataRoutines.formatTime12h(cmd.hour, cmd.minute)
                val msg = "Default morning alarm saved: $t"
                showPopup("⏰ Default Alarm", msg, autoHide = true, hideDelayMs = 3400L)
                speakHindi("Roz ka default morning alarm $t save kar diya hai.")
            }
            is ParsedCommand.SwipeUpScroll -> {
                executeSwipeGesture(isUp = true, gentle = cmd.gentle || hasShortStepCue(raw))
            }
            is ParsedCommand.SwipeDownScroll -> {
                executeSwipeGesture(isUp = false, gentle = cmd.gentle || hasShortStepCue(raw))
            }
            is ParsedCommand.PerformBack -> {
                executePerformBack()
            }
            is ParsedCommand.PerformHome -> {
                executePerformHome()
            }
            is ParsedCommand.PerformRecents -> {
                executePerformRecents()
            }
            is ParsedCommand.ToggleMediaPlayPause -> {
                executeToggleMediaPlayPause()
            }
            is ParsedCommand.CameraVisionScan -> {
                launchCameraVision(cmd.question)
            }
            is ParsedCommand.CloseMiniPlayer -> {
                miniPlayer?.close()
                suppressNextFollowUp = true
                val msg = "Mini player band kar diya."
                showPopup("🎵 Mini Player", msg, autoHide = true, hideDelayMs = 2400L)
                speakHindi("Mini player band kar diya.")
            }
            is ParsedCommand.ReturnToHinataApp -> {
                returnToHinataHome()
            }
            is ParsedCommand.ToggleFloatingBubble -> {
                getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE).edit()
                    .putBoolean("bubble_user_enabled", cmd.enable)
                    .putBoolean("floating_bubble_enabled", cmd.enable)
                    .apply { if (!cmd.enable) putBoolean("wake_word_enabled", false) }
                    .apply()
                if (cmd.enable) {
                    showFloatingBubble()
                    syncFloatingBubbleOverlayVisibility()
                    updateBubbleVisualState(activeListening = isCaptureActive())
                    showPopup("Lucy Bubble", "Floating Bubble ON kar diya.", autoHide = true, hideDelayMs = 2400L)
                    speakHindi("Floating bubble on kar diya hai.")
                } else {
                    speakHindi("Floating bubble band kar diya.")
                    hardStopAllMicAndLoops(stopServiceToo = true)
                }
            }
            is ParsedCommand.ClickVisibleScreenVideo -> {
                executePlayVisibleScreenVideo(fgPkg)
            }
            is ParsedCommand.ToggleWakeWord -> {
                setWakeWordMode(cmd.enable, announce = true)
            }
            is ParsedCommand.StopLocalMusic -> {
                suppressNextFollowUp = true
                executeStopLocalMusic()
            }
            is ParsedCommand.NextLocalMusic -> {
                executeNextLocalMusic()
            }
            is ParsedCommand.PrevLocalMusic -> {
                executePrevLocalMusic()
            }
            is ParsedCommand.CheckLiveTime -> {
                executeLiveTimeCheck()
            }
            is ParsedCommand.PlayLocalMusic -> {
                executePlayLocalMusic(cmd.query, cmd.sleepMinutes, cmd.lockScreenOnEnd)
            }
            is ParsedCommand.PlayMiniYouTube -> {
                if (isFallbackFakeMiniQuery(cmd.query)) {
                    executePlayVisibleScreenVideo(fgPkg)
                } else if (hasExplicitMiniPlayerTrigger(raw) || inGame) {
                    miniPlayer?.show(cmd.query)
                    val msg = "Mini window: ${cmd.query}"
                    showPopup("🎵 Mini YouTube", msg, autoHide = true, hideDelayMs = 3000L)
                    notifyDone(msg)
                    speakHindi("Chhote window mein ${cmd.query} chala rahi hoon.")
                } else {
                    executePlayVisibleScreenVideo(fgPkg)
                }
            }
            is ParsedCommand.SaveDailyJournal -> {
                saveTodayJournalSilently("", speakStep = true)
            }
            is ParsedCommand.CheckWeatherAndMood -> {
                fetchWeatherAndMoodAsync(cmd.wantsWeather, cmd.wantsMood, "", speakStep = true)
            }
            is ParsedCommand.DeleteMemory -> {
                if (cmd.deleteAll) {
                    memoryDb?.clearAllMemoriesAsync { cnt ->
                        if (isServiceDestroyed) return@clearAllMemoriesAsync
                        val msg = if (cnt > 0) "$cnt memories saaf kar di gayi." else "Koi saved memory nahi thi."
                        showPopup("🧠 Lucy Memory", msg, autoHide = true, hideDelayMs = 3200L)
                        speakHindi(msg)
                    }
                } else {
                    memoryDb?.deleteMatchingMemoryAsync(cmd.keyword) { removed ->
                        if (isServiceDestroyed) return@deleteMatchingMemoryAsync
                        val msg = if (removed != null) "Memory hata di: ${removed.content}" else "'${cmd.keyword}' se judi memory nahi mili."
                        showPopup("🧠 Lucy Memory", msg, autoHide = true, hideDelayMs = 3500L)
                        speakHindi(msg)
                    }
                }
            }
            is ParsedCommand.RecallMemory -> {
                memoryDb?.searchOrRecentAsync(cmd.query, 6) { saved ->
                    if (isServiceDestroyed) return@searchOrRecentAsync
                    if (saved.isEmpty() && apiKey.isNotEmpty() && !inGame) {
                        routeViaAiPlannerOrFallback(apiKey, raw, inGame)
                        return@searchOrRecentAsync
                    }
                    val msg = if (saved.isEmpty()) {
                        if (cmd.query.length >= 2) "'${cmd.query}' ke baare mein koi memory nahi mili." else "Abhi koi custom memory save nahi hai."
                    } else {
                        saved.joinToString(" | ") { it.content }
                    }
                    showPopup("🧠 Lucy Memory", msg, autoHide = true, hideDelayMs = 4500L)
                    speakHindi(
                        if (saved.isEmpty()) "Abhi is baare mein koi saved memory nahi hai."
                        else "Haan yaad hai: " + saved.take(2).joinToString(", ") { it.content }
                    )
                }
            }
            is ParsedCommand.SaveMemory -> {
                val cleanFact = devanagariToHinglish(cmd.fact)
                memoryDb?.rememberWithStatusAsync("PERSONAL_FACT", cleanFact.ifBlank { cmd.fact }) { res ->
                    if (isServiceDestroyed) return@rememberWithStatusAsync
                    val isNew = res.second
                    val displayFact = cleanFact.ifBlank { cmd.fact }
                    if (isNew) lastUndoAction = UndoAction.MemorySaved(displayFact)
                    val msg = if (isNew) "Memory save: $displayFact" else "Pehle se saved tha (updated): $displayFact"
                    showPopup("🧠 Saved to Memory", msg, autoHide = true, hideDelayMs = 3500L)
                    notifyDone(msg)
                    speakHindi(if (isNew) "Memory mein save kar liya: $displayFact" else "Yeh memory pehle se thi, update kar di hai.")
                }
            }
            is ParsedCommand.CopyNumber -> {
                if (cmd.nameQuery.length >= 2) {
                    lookupContactPhoneAsync(cmd.nameQuery) { found ->
                        if (isServiceDestroyed) return@lookupContactPhoneAsync
                        presentCopiedPhone(found)
                    }
                } else {
                    val screenTxt = HinataAccessibilityService.readCurrentScreenNow()
                    val numMatch = PHONE_EXTRACT_RX.find(screenTxt)
                    val found = if (numMatch != null) "Screen Number" to numMatch.value.replace(PHONE_CLEAN_RX, "") else null
                    presentCopiedPhone(found)
                }
            }
            is ParsedCommand.CallContact -> {
                if (cmd.rawDigits.length >= 10) {
                    presentLaunchOutcome(AppLauncher.openDialer(this, cmd.rawDigits, cmd.rawDigits), hideDelayMs = 3500L)
                } else if (cmd.targetName.length >= 2) {
                    lookupContactPhoneAsync(cmd.targetName) { dialPair ->
                        if (isServiceDestroyed) return@lookupContactPhoneAsync
                        if (dialPair != null) {
                            presentLaunchOutcome(AppLauncher.openDialer(this, dialPair.first, dialPair.second), hideDelayMs = 3500L)
                        } else {
                            val msg = "Contact nahi mila — naam ya number bolein."
                            showPopup("Lucy Dialer", msg, autoHide = true, hideDelayMs = 3200L)
                            speakHindi("${cmd.targetName} naam ka contact nahi mila.")
                        }
                    }
                } else {
                    val msg = "Contact nahi mila — naam ya number bolein."
                    showPopup("Lucy Dialer", msg, autoHide = true, hideDelayMs = 3200L)
                    speakHindi("Naam ya number thoda saaf bolo.")
                }
            }
            is ParsedCommand.ListReminders -> showRemindersListPopup()
            is ParsedCommand.DeleteReminder -> {
                ioExecutor.execute {
                    if (cmd.deleteAll) {
                        val cnt = HinataReminderManager.clearAllReminders(this)
                        val msg = if (cnt > 0) "$cnt reminders hata diye gaye." else "Koi pending reminder nahi tha."
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            showPopup("Lucy Reminders", msg, autoHide = true, hideDelayMs = 3000L)
                            speakHindi(msg)
                        }
                    } else {
                        val removed = HinataReminderManager.deleteMatching(this, cmd.keyword)
                        val msg = if (removed != null) "Hata diya: ${removed.title}" else "'${cmd.keyword}' naam ka reminder nahi mila."
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            showPopup("Lucy Reminders", msg, autoHide = true, hideDelayMs = 3500L)
                            speakHindi(msg)
                        }
                    }
                }
            }
            is ParsedCommand.SetReminder -> {
                ioExecutor.execute {
                    val parsed = HinataReminderManager.parseNaturalReminder(cmd.raw)
                    if (parsed != null) {
                        val (triggerMs, taskTitle) = parsed
                        HinataReminderManager.scheduleReminder(this, taskTitle, triggerMs)
                        lastUndoAction = UndoAction.ReminderSaved(taskTitle)
                        val whenStr = HinataReminderManager.formatReadableTime(triggerMs)
                        val msg = "Reminder set: $taskTitle ($whenStr)"
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            showPopup("Lucy Reminder", msg, autoHide = true, hideDelayMs = 4500L)
                            notifyDone(msg)
                            speakHindi("Reminder set ho gaya: $taskTitle, $whenStr par. Main khud yaad dila dungi!")
                        }
                    } else {
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            val msg = "Time bolein, jaise: kal 2:30 baje yaad dilana"
                            showPopup("Lucy Reminder", msg, autoHide = true, hideDelayMs = 3800L)
                            speakHindi("Time bhi batao, jaise kal 2:30 baje test ka yaad dilana.")
                        }
                    }
                }
            }
            is ParsedCommand.CreateNote -> {
                if (inGame) {
                    memoryDb?.rememberWithStatusAsync("note", cmd.text)
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Lucy Note", cmd.text))
                    } catch (_: Exception) {}
                    val msg = "Game-Safe Note saved: ${cmd.text}"
                    showPopup("📝 Note Saved", msg, autoHide = true, hideDelayMs = 3400L)
                    speakHindi("Game se bahar nikale bina note save kar diya hai.")
                } else {
                    presentLaunchOutcome(AppLauncher.openNotePreFill(this, cmd.text), hideDelayMs = 3500L)
                }
            }
            is ParsedCommand.OpenNotesOnly -> {
                ioExecutor.execute {
                    val res = AppLauncher.openNotesApp(this)
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        if (res.ok) presentLaunchOutcome(res, hideDelayMs = 2800L, verify = true)
                        else routeViaAiPlannerOrFallback(apiKey, raw, inGame)
                    }
                }
            }
            is ParsedCommand.SearchPhotos -> {
                val res = AppLauncher.openGooglePhotosSearch(this, cmd.query)
                if (res.ok) presentLaunchOutcome(res, hideDelayMs = 3500L)
                else routeViaAiPlannerOrFallback(apiKey, raw, inGame)
            }
            is ParsedCommand.SetAlarm -> {
                if (inGame) {
                    val msg = scheduleBackgroundAlarm(cmd.hour, cmd.minute)
                    showPopup("⏰ Game-Safe Alarm", msg, autoHide = true, hideDelayMs = 3400L)
                    notifyDone(msg)
                    speakHindi(msg)
                } else {
                    presentLaunchOutcome(AppLauncher.setAlarm(this, cmd.hour, cmd.minute))
                }
            }
            is ParsedCommand.SetTimer -> {
                presentLaunchOutcome(AppLauncher.setTimer(this, cmd.seconds))
            }
            is ParsedCommand.GoogleSearch -> {
                presentLaunchOutcome(AppLauncher.openGoogleSearch(this, cmd.query))
            }
            is ParsedCommand.YouTubeAction -> {
                val out = AppLauncher.openYouTube(this, cmd.query)
                presentLaunchOutcome(out, verify = true)
                if (out.ok && cmd.query.isNotBlank() && !inGame && HinataAccessibilityService.instance != null) {
                    suppressNextFollowUp = true
                    HinataAccessibilityService.scheduleAutoSelectFirstYouTubeVideo(1550L)
                }
            }
            is ParsedCommand.ShopCart -> {
                val res = AppLauncher.openShopCart(this, cmd.pkg, cmd.label, cmd.cartUrl)
                if (res.ok) presentLaunchOutcome(res, hideDelayMs = 3500L, verify = true)
                else routeViaAiPlannerOrFallback(apiKey, raw, inGame)
            }
            is ParsedCommand.ShopSearchOrOpen -> {
                val res = AppLauncher.openAppProductSearch(this, cmd.pkg, cmd.deepUrl, cmd.label, cmd.query)
                if (res.ok) presentLaunchOutcome(res, verify = true)
                else routeViaAiPlannerOrFallback(apiKey, raw, inGame)
            }
            is ParsedCommand.InAppSearch -> {
                val fgShop = AppLauncher.lookupShopByPackage(fgPkg, cmd.query)
                if (fgShop != null) {
                    val res = AppLauncher.openAppProductSearch(this, fgPkg, fgShop.second, fgShop.first, cmd.query)
                    if (res.ok) {
                        presentLaunchOutcome(res)
                        return
                    }
                }
                if (fgPkg == "com.google.android.youtube") {
                    val res = AppLauncher.openYouTube(this, cmd.query)
                    if (res.ok) {
                        presentLaunchOutcome(res)
                        return
                    }
                }
                if (HinataAccessibilityService.instance != null && !AppLauncher.isPaymentOrBankingPackage(fgPkg)) {
                    HinataAccessibilityService.performInAppSearch(cmd.query) { ok, info ->
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            showPopup("Lucy", info, autoHide = true)
                            if (ok) speakHindi("Search kar diya.")
                        }
                    }
                } else {
                    routeViaAiPlannerOrFallback(apiKey, raw, inGame)
                }
            }
            is ParsedCommand.OpenNamedApp -> {
                val res = AppLauncher.openPackage(this, cmd.pkg, cmd.displayName)
                if (res.ok) presentLaunchOutcome(res, verify = true)
                else routeViaAiPlannerOrFallback(apiKey, raw, inGame)
            }
            is ParsedCommand.OpenSettings -> {
                presentLaunchOutcome(AppLauncher.openSettings(this))
            }
            is ParsedCommand.OpenDynamicApp -> {
                ioExecutor.execute {
                    val res = AppLauncher.openDynamicApp(this, cmd.strippedName)
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        presentLaunchOutcome(res, hideDelayMs = 2800L, verify = res.ok)
                    }
                }
            }
            is ParsedCommand.NeedsAiRouter -> {
                routeViaAiPlannerOrFallback(apiKey, raw, inGame)
            }
        }
    }

    private fun presentCopiedPhone(found: Pair<String, String>?) {
        if (found != null) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Phone Number", found.second))
            } catch (_: Exception) {}
            val msg = "Copied: ${found.first} — ${found.second}"
            showPopup("📋 Number Copied", msg, autoHide = true, hideDelayMs = 4500L)
            speakHindi("${found.first} ka number copy kar diya hai: ${found.second}.")
        } else {
            val msg = "Number nahi mila — naam ya screen saaf rakhein."
            showPopup("Lucy Contacts", msg, autoHide = true, hideDelayMs = 3500L)
            speakHindi("Woh number nahi mila — naam thoda saaf bolo.")
        }
    }

    private fun executeCompoundCommands(clauses: List<String>, fgPkg: String, inGame: Boolean) {
        if (clauses.isEmpty()) return
        val summaries = mutableListOf<String>()
        runCompoundClauseAt(clauses, 0, fgPkg, inGame, summaries)
    }

    private fun runCompoundClauseAt(
        clauses: List<String>,
        idx: Int,
        fgPkg: String,
        inGame: Boolean,
        summaries: MutableList<String>
    ) {
        if (isServiceDestroyed) return
        if (idx >= clauses.size) {
            val cleanParts = summaries.filter { it.isNotBlank() }.distinct()
            val combined = cleanParts.joinToString(", aur ")
            val finalSpeak = if (combined.isNotEmpty()) "$combined." else "Saare steps check ho gaye."
            showPopup("✅ Lucy Multi-Task", combined.ifEmpty { "Saare steps complete" }, autoHide = true, hideDelayMs = 5200L)
            notifyDone(combined.ifEmpty { "Multi-task complete" })
            speakHindi(finalSpeak)
            return
        }

        val clause = clauses[idx]
        var nextDelayMs = 150L
        var stepAsyncHandled = false

        when (val cmd = CommandParser.parse(clause, hasApiKey = false, inGame = inGame, foregroundPkg = fgPkg)) {
            is ParsedCommand.ToggleFlashlight -> {
                val (_, msg) = HinataDeviceControls.setFlashlight(this, cmd.enable)
                summaries.add(msg)
            }
            is ParsedCommand.CheckBatteryStatus -> {
                stepAsyncHandled = true
                HinataBatteryMonitor.getDeviceStatusAsync(this) { statusText ->
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        summaries.add(statusText.trimEnd('.'))
                        runCompoundClauseAt(clauses, idx + 1, fgPkg, inGame, summaries)
                    }
                }
            }
            is ParsedCommand.CheckWeatherAndMood -> {
                stepAsyncHandled = true
                ioExecutor.execute {
                    val moodTxt = if (cmd.wantsMood) memoryDb?.analyzeRecentMood().orEmpty() else ""
                    val wTxt = if (cmd.wantsWeather) HinataDeviceControls.fetchOpenMeteoWeatherBlocking(this).summaryText else ""
                    val out = listOf(wTxt, moodTxt).filter { it.isNotBlank() }.joinToString(" ").trim()
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        if (out.isNotEmpty()) summaries.add(out.trimEnd('.'))
                        runCompoundClauseAt(clauses, idx + 1, fgPkg, inGame, summaries)
                    }
                }
            }
            is ParsedCommand.ClickVisibleScreenVideo -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Video play karne")
                if (accErr.isNotEmpty()) {
                    summaries.add("video play nahi ho saka kyunki Accessibility off hai")
                } else {
                    val clicked = HinataAccessibilityService.clickVisibleVideoOnScreen()
                    summaries.add(if (clicked) "samne wala video play kar diya" else "screen par video nahi mila")
                }
            }
            is ParsedCommand.ToggleFloatingBubble -> {
                getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE).edit()
                    .putBoolean("bubble_user_enabled", cmd.enable)
                    .putBoolean("floating_bubble_enabled", cmd.enable)
                    .apply()
                if (cmd.enable) showFloatingBubble() else hideFloatingBubble()
                summaries.add(if (cmd.enable) "bubble on kar diya" else "bubble band kar diya")
            }
            is ParsedCommand.AdjustVolume -> {
                val (_, msg) = HinataDeviceControls.adjustVolume(this, cmd.mode, cmd.percent, cmd.stream)
                summaries.add(msg)
            }
            is ParsedCommand.ToggleDnd -> {
                val (_, msg) = HinataDeviceControls.toggleDnd(this, cmd.enable)
                summaries.add(msg)
            }
            is ParsedCommand.OpenWifiPanel -> {
                val (_, msg) = HinataDeviceControls.openWifiPanel(this)
                summaries.add(msg)
                nextDelayMs = 450L
            }
            is ParsedCommand.OpenBluetoothSettings -> {
                val (_, msg) = HinataDeviceControls.openBluetoothSettings(this)
                summaries.add(msg)
                nextDelayMs = 450L
            }
            is ParsedCommand.CheckLiveTime -> {
                val nowStr = java.text.SimpleDateFormat("hh:mm a, EEEE dd MMM", java.util.Locale.US).format(java.util.Date())
                summaries.add("abhi $nowStr baj rahe hain")
            }
            is ParsedCommand.OpenNotifications -> {
                val ok = HinataAccessibilityService.performOpenNotifications()
                summaries.add(if (ok) "notification panel khol diya" else "notification panel nahi khula")
                nextDelayMs = 350L
            }
            is ParsedCommand.OpenQuickSettings -> {
                val ok = HinataAccessibilityService.performQuickSettings()
                summaries.add(if (ok) "quick settings khol diya" else "quick settings nahi khula")
                nextDelayMs = 350L
            }
            is ParsedCommand.SwipeUpScroll -> {
                val reason = HinataAccessibilityService.getGestureSafetyBlockReason()
                val ok = if (reason == null && HinataAccessibilityService.isServiceBound()) {
                    HinataAccessibilityService.performScrollUp(shortStep = cmd.gentle)
                } else false
                summaries.add(if (ok) "upar scroll kar diya" else (reason ?: "upar scroll nahi ho saka (Accessibility check karein)"))
                nextDelayMs = 380L
            }
            is ParsedCommand.SwipeDownScroll -> {
                val reason = HinataAccessibilityService.getGestureSafetyBlockReason()
                val ok = if (reason == null && HinataAccessibilityService.isServiceBound()) {
                    HinataAccessibilityService.performScrollDown(shortStep = cmd.gentle)
                } else false
                summaries.add(if (ok) "neeche scroll kar diya" else (reason ?: "neeche scroll nahi ho saka (Accessibility check karein)"))
                nextDelayMs = 380L
            }
            is ParsedCommand.PerformBack -> {
                val ok = HinataAccessibilityService.performBack()
                summaries.add(if (ok) "back kar diya" else "back nahi hua")
                nextDelayMs = 350L
            }
            is ParsedCommand.PerformHome -> {
                val ok = HinataAccessibilityService.performHome()
                summaries.add(if (ok) "home screen pe aa gayi" else "home nahi hua")
                nextDelayMs = 450L
            }
            is ParsedCommand.ToggleMediaPlayPause -> {
                val ok = HinataAccessibilityService.toggleMediaPlayPause(this)
                summaries.add(if (ok) "media toggle kar diya" else "media control fail")
            }
            is ParsedCommand.StopLocalMusic -> {
                executeStopLocalMusic(speakStep = false)
                summaries.add("music band kar diya")
            }
            is ParsedCommand.NextLocalMusic -> {
                executeNextLocalMusic(speakStep = false)
                summaries.add("agla gaana chala diya")
            }
            is ParsedCommand.PrevLocalMusic -> {
                executePrevLocalMusic(speakStep = false)
                summaries.add("pichla gaana chala diya")
            }
            is ParsedCommand.PlayLocalMusic -> {
                executePlayLocalMusic(cmd.query, cmd.sleepMinutes, cmd.lockScreenOnEnd, speakStep = false)
                summaries.add("local music chala diya")
            }
            is ParsedCommand.ReadNotifications -> {
                val (_, msg) = HinataNotificationListener.readLatestMessages(this)
                summaries.add(msg)
            }
            is ParsedCommand.OpenNamedApp -> {
                val res = AppLauncher.openPackage(this, cmd.pkg, cmd.displayName)
                summaries.add(res.popupText.ifBlank { if (res.ok) "${cmd.displayName} open kar diya" else "${cmd.displayName} open nahi ho saka" })
                nextDelayMs = if (res.ok) 550L else 150L
            }
            is ParsedCommand.OpenSettings -> {
                val res = AppLauncher.openSettings(this)
                summaries.add(res.popupText.ifBlank { if (res.ok) "Settings khol di" else "Settings nahi khul saki" })
                nextDelayMs = if (res.ok) 550L else 150L
            }
            is ParsedCommand.OpenDynamicApp -> {
                stepAsyncHandled = true
                ioExecutor.execute {
                    val res = AppLauncher.openDynamicApp(this, cmd.strippedName)
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        summaries.add(res.popupText.ifBlank { res.speakText })
                        mainHandler.postDelayed({
                            runCompoundClauseAt(clauses, idx + 1, fgPkg, inGame, summaries)
                        }, if (res.ok) 550L else 150L)
                    }
                }
            }
            is ParsedCommand.ClickByText -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Screen tap karne")
                if (accErr.isNotEmpty()) {
                    summaries.add("${cmd.label} tap nahi ho saka kyunki Accessibility off hai")
                } else {
                    val ok = HinataAccessibilityService.clickNodeByText(cmd.label)
                    summaries.add(if (ok) "${cmd.label} par tap kar diya" else "${cmd.label} screen par nahi mila")
                }
            }
            is ParsedCommand.GmailSmartTriage -> {
                summaries.add("Gmail inbox check is step mein standalone chalta hai — 'Gmail inbox check karo' bolein")
            }
            is ParsedCommand.ReadNamedEmail -> {
                val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Email kholne")
                if (accErr.isNotEmpty()) {
                    summaries.add("'${cmd.query}' wala email select nahi ho saka kyunki Accessibility connected nahi hai")
                } else {
                    val clicked = HinataAccessibilityService.findAndClickEmailRow(cmd.query)
                    summaries.add(if (clicked) "'${cmd.query}' wala email open kar diya" else "'${cmd.query}' wala email screen par nahi mila")
                }
            }
            is ParsedCommand.YouTubeAction -> {
                val res = AppLauncher.openYouTube(this, cmd.query)
                summaries.add(res.popupText)
                nextDelayMs = 550L
            }
            is ParsedCommand.SetAlarm -> {
                val res = AppLauncher.setAlarm(this, cmd.hour, cmd.minute)
                summaries.add(res.popupText)
                nextDelayMs = 450L
            }
            is ParsedCommand.SetTimer -> {
                val res = AppLauncher.setTimer(this, cmd.seconds)
                summaries.add(res.popupText)
                nextDelayMs = 450L
            }
            is ParsedCommand.AutoScrollReels -> {
                if (cmd.enable) {
                    HinataAccessibilityService.startAutoScrollReels()
                    summaries.add("auto scroll shuru kar diya")
                } else {
                    HinataAccessibilityService.stopAutoScrollReels()
                    summaries.add("auto scroll band kar diya")
                }
            }
            is ParsedCommand.JarvisProtocol -> {
                val res = HinataRoutines.executeJarvisProtocol(this, cmd.protocol, inGame) { miniPlayer?.close() }
                summaries.add(res.popupText)
            }
            is ParsedCommand.DeepLinkTeleport -> {
                val out = AppLauncher.teleportTo(this, cmd.target, cmd.arg)
                summaries.add(out.popupText)
                nextDelayMs = 550L
            }
            else -> {
                summaries.add(clause)
            }
        }

        if (!stepAsyncHandled) {
            mainHandler.postDelayed({
                runCompoundClauseAt(clauses, idx + 1, fgPkg, inGame, summaries)
            }, nextDelayMs)
        }
    }

    private fun resolveDisambiguatedChoice(rawReply: String, matches: List<Pair<String, String>>): Pair<String, String>? {
        if (matches.isEmpty()) return null
        val low = rawReply.lowercase().trim()
        if (Regex("\\b(1|first|pehla|pehle|pahla)\\b").containsMatchIn(low)) return matches[0]
        if (matches.size >= 2 && Regex("\\b(2|second|dusra|doosra)\\b").containsMatchIn(low)) return matches[1]
        if (matches.size >= 3 && Regex("\\b(3|third|teesra|tisra)\\b").containsMatchIn(low)) return matches[2]
        return matches.firstOrNull { (name, _) ->
            val nl = name.lowercase()
            nl.contains(low) || low.contains(nl) || nl.split(" ").any { part -> part.length >= 2 && low.contains(part) }
        }
    }

    private fun executeResolvedIrreversibleOrAsk(
        intentType: String,
        recipient: Pair<String, String>,
        messageBody: String,
        remainingActions: List<LucyBrainEngine.StructuredAction>
    ) {
        if (intentType == "whatsapp_message") {
            val preview = messageBody.take(70)
            pendingIrreversibleConfirm = PendingIrreversibleConfirm(
                intentType = "whatsapp_message",
                recipientName = recipient.first,
                recipientNumber = recipient.second,
                messageBody = messageBody,
                remainingActions = remainingActions,
                expiresAtMs = System.currentTimeMillis() + 45_000L
            )
            val msg = "${recipient.first} ko WhatsApp message \"$preview\" likh kar bhejoon?"
            showPopup("💬 Confirm WhatsApp", msg, autoHide = true, hideDelayMs = 5500L)
            lastCommandHadBubbleVoiceOrigin = true
            suppressNextFollowUp = false
            followUpCycleCountForTurn = 0
            speakHindi(msg)
        } else if (intentType == "phone_call") {
            pendingIrreversibleConfirm = PendingIrreversibleConfirm(
                intentType = "phone_call",
                recipientName = recipient.first,
                recipientNumber = recipient.second,
                messageBody = "",
                remainingActions = remainingActions,
                expiresAtMs = System.currentTimeMillis() + 45_000L
            )
            val msg = "${recipient.first} ko call lagaun?"
            showPopup("📞 Confirm Call", msg, autoHide = true, hideDelayMs = 5000L)
            lastCommandHadBubbleVoiceOrigin = true
            suppressNextFollowUp = false
            followUpCycleCountForTurn = 0
            speakHindi(msg)
        }
    }

    private fun dispatchStructuredActionOrToolRouter(
        apiKey: String,
        raw: String,
        fgPkg: String,
        memSum: String,
        inGame: Boolean,
        histCtx: String
    ) {
        ioExecutor.execute {
            val brainRes = LucyBrainEngine.planStructuredActionsBlocking(
                context = this@BubbleService,
                apiKey = apiKey,
                rawCommand = raw,
                recentHistory = histCtx
            )
            mainHandler.post {
                if (isServiceDestroyed) return@post
                if (brainRes.ok && brainRes.needsClarification) {
                    val qTxt = brainRes.clarificationText.ifBlank { "Thoda clear bolein — kya karna hai?" }
                    showPopup("Lucy Clarification", qTxt, autoHide = true, hideDelayMs = 4500L)
                    lastCommandHadBubbleVoiceOrigin = true
                    suppressNextFollowUp = false
                    followUpCycleCountForTurn = 0
                    speakHindi(qTxt)
                    return@post
                }
                if (brainRes.ok && brainRes.actions.isNotEmpty()) {
                    val first = brainRes.actions[0]
                    if (first.intent != "chat") {
                        LucyMemoryGraph.recordPersonalShortcut(this@BubbleService, raw, first.intent, first.targetPerson.ifEmpty { first.appName }, first.value)
                        runStructuredActionQueue(brainRes.actions, 0, raw, inGame, mutableListOf())
                        return@post
                    }
                }
                dispatchToolRouter(apiKey, raw, fgPkg, memSum, inGame, histCtx)
            }
        }
    }

    private fun runStructuredActionQueue(
        actions: List<LucyBrainEngine.StructuredAction>,
        index: Int,
        raw: String,
        inGame: Boolean,
        summaries: MutableList<String>
    ) {
        if (isServiceDestroyed) return
        if (index >= actions.size) {
            if (summaries.isNotEmpty()) {
                val combined = summaries.filter { it.isNotBlank() }.joinToString(", aur ")
                if (combined.isNotBlank()) {
                    showPopup("✅ Lucy Done", combined, autoHide = true, hideDelayMs = 4500L)
                    speakHindi(combined)
                }
            }
            return
        }
        val act = actions[index]
        val remaining = if (index + 1 < actions.size) actions.subList(index + 1, actions.size) else emptyList()

        if ((act.intent == "whatsapp_message" || act.intent == "phone_call") && act.targetPerson.isNotBlank()) {
            val resolvedAlias = LucyMemoryGraph.resolvePersonAlias(this, act.targetPerson) ?: act.targetPerson
            val matches = AppLauncher.lookupContactMatches(this, resolvedAlias, maxMatches = 4)
            if (matches.size >= 2) {
                pendingDisambiguation = PendingDisambiguation(
                    intentType = act.intent,
                    matches = matches,
                    messageBody = act.messageBody,
                    remainingActions = remaining,
                    expiresAtMs = System.currentTimeMillis() + 40_000L
                )
                val opts = matches.take(2).joinToString(" ya ") { it.first }
                val prefixDone = if (summaries.isNotEmpty()) summaries.joinToString(", ") + ". " else ""
                val qAsk = "${prefixDone}Kaunse $resolvedAlias ko — $opts?"
                showPopup("Lucy Contact", qAsk, autoHide = true, hideDelayMs = 5200L)
                speakHindi(qAsk)
                return
            } else if (matches.size == 1) {
                executeResolvedIrreversibleOrAsk(act.intent, matches[0], act.messageBody, remaining)
                return
            }
        }

        val outcome: StepExecOutcome = when (act.intent) {
            "toggle_torch" -> {
                val turnOn = !act.value.equals("off", ignoreCase = true)
                val (ok, msg) = HinataDeviceControls.setFlashlight(this, turnOn)
                StepExecOutcome(ok, msg)
            }
            "volume" -> {
                val v = act.value.lowercase()
                val stream = if (v.startsWith("ring")) "ring" else "music"
                val pct = Regex("(\\d+)").find(v)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                val mode = when {
                    v.contains("mute") -> "mute"
                    v.contains("full") -> "full"
                    v.contains("down") -> "down"
                    pct in 0..100 -> "percent"
                    else -> "up"
                }
                val (ok, msg) = HinataDeviceControls.adjustVolume(this, mode, pct, stream)
                StepExecOutcome(ok, msg)
            }
            "alarm" -> {
                val tm = Regex("(\\d{1,2})[:.](\\d{2})").find(act.value)
                val h = tm?.groupValues?.get(1)?.toIntOrNull() ?: 7
                val m = tm?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val out = if (inGame) {
                    val msg = scheduleBackgroundAlarm(h, m)
                    LaunchOutcome(true, popupText = msg, speakText = msg)
                } else {
                    AppLauncher.setAlarm(this, h, m)
                }
                StepExecOutcome(out.ok, out.popupText.ifBlank { out.speakText })
            }
            "timer" -> {
                val secs = act.value.toIntOrNull() ?: 60
                val out = AppLauncher.setTimer(this, secs)
                StepExecOutcome(out.ok, out.popupText.ifBlank { out.speakText })
            }
            "youtube_play" -> {
                val q = act.query.ifEmpty { raw }
                val out = AppLauncher.openYouTube(this, q)
                if (out.ok && !inGame && HinataAccessibilityService.instance != null) {
                    HinataAccessibilityService.scheduleAutoSelectFirstYouTubeVideo(1550L)
                }
                StepExecOutcome(out.ok, out.popupText)
            }
            "toggle_settings" -> {
                val (_, msg) = when (act.value.lowercase()) {
                    "wifi" -> HinataDeviceControls.openWifiPanel(this)
                    "bluetooth" -> HinataDeviceControls.openBluetoothSettings(this)
                    "dnd_on" -> HinataDeviceControls.toggleDnd(this, true)
                    "dnd_off" -> HinataDeviceControls.toggleDnd(this, false)
                    else -> {
                        val s = AppLauncher.openSettings(this)
                        s.ok to s.popupText
                    }
                }
                StepExecOutcome(true, msg)
            }
            "open_app" -> {
                val out = AppLauncher.openDynamicApp(this, act.appName.ifEmpty { act.query })
                StepExecOutcome(out.ok, out.popupText.ifBlank { out.speakText })
            }
            "camera_vision" -> {
                launchCameraVision(act.query.ifEmpty { raw })
                StepExecOutcome(true, "Camera khol diya")
            }
            "chat" -> {
                val reply = act.query.ifBlank { raw }
                StepExecOutcome(true, reply)
            }
            else -> StepExecOutcome(false, "Ye step clear nahi ho saka")
        }

        summaries.add(outcome.summaryText)
        if (!outcome.ok && remaining.isNotEmpty()) {
            // Stop cleanly on failed step and report without restarting prior steps
            val doneMsg = summaries.joinToString(", lekin ").trim()
            showPopup("Lucy Action Check", doneMsg, autoHide = true, hideDelayMs = 4500L)
            speakHindi(doneMsg)
            return
        }
        mainHandler.postDelayed({
            runStructuredActionQueue(actions, index + 1, raw, inGame, summaries)
        }, 400L)
    }

    private fun routeViaAiPlannerOrFallback(apiKey: String, raw: String, inGame: Boolean) {
        if (apiKey.isNotEmpty()) {
            val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
            showPopup("Lucy", if (inGame) "Game-Safe mode: samajh rahi hoon..." else "Samajh rahi hoon...", autoHide = true, hideDelayMs = 4500L)
            val db = memoryDb
            val habitHint = BossHabitEngine.buildPromptContext(this, raw)
            val histCtx = listOf(habitHint, buildBubbleHistoryContext()).filter { it.isNotBlank() }.joinToString("\n")
            if (db != null) {
                ioExecutor.execute {
                    val memSum = db.buildAiRecallContext(raw)
                        .ifBlank { db.formatMemorySummary(8) }
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        dispatchStructuredActionOrToolRouter(apiKey, raw, fgPkg, memSum, inGame, histCtx)
                    }
                }
            } else {
                dispatchStructuredActionOrToolRouter(apiKey, raw, fgPkg, "", inGame, histCtx)
            }
            return
        }
        if (inGame) {
            showPopup("Hinata Game-Safe", "API key add karein multi-task ke liye.", autoHide = true, hideDelayMs = 3200L)
        } else {
            fallbackGoogleSearch(raw)
        }
    }

    private fun dispatchToolRouter(
        apiKey: String,
        raw: String,
        fgPkg: String,
        memSum: String,
        inGame: Boolean,
        conversationHistory: String = ""
    ) {
        HinataToolRouter.routePlanAsync(
            apiKey = apiKey,
            userCommand = raw,
            foregroundPkg = fgPkg,
            memorySummary = memSum,
            inGame = inGame,
            context = this@BubbleService,
            conversationHistory = conversationHistory
        ) { plan ->
            mainHandler.post {
                if (isServiceDestroyed) return@post
                if (plan == null || plan.steps.isEmpty()) {
                    HinataAutoAuditEngine.logIssue(
                        context = this@BubbleService,
                        category = "COMMAND_BUG",
                        source = "AUTO_SYSTEM",
                        userPrompt = raw,
                        detail = "Bubble AI tool router returned empty plan"
                    )
                    if (inGame) {
                        showPopup("Hinata Game-Safe", "Samajh nahi aaya — game chalu hai.", autoHide = true, hideDelayMs = 3000L)
                    } else {
                        fallbackGoogleSearch(raw)
                    }
                } else {
                    executeAgentPlan(plan, raw, inGame)
                }
            }
        }
    }

    private fun callGeminiSummary(apiKey: String, screenTxt: String, isOwner: Boolean, userCommand: String): String {
        val warmCompanion = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE).getBoolean("warm_companion_mode", true)
        val focusRule = if (userCommand.isNotBlank()) {
            "The user asked: \"$userCommand\". Answer ONLY that exact requested part directly in 1 to 3 crisp Roman Hinglish sentences (or compact numbered list if bills/notes). ZERO filler intro."
        } else {
            "Lead directly with the main foreground content (message, article, or price) in 1 to 3 crisp Roman Hinglish sentences. ZERO filler intro, ignore menus/buttons."
        }
        val toneNote = if (warmCompanion) "Warm Companion style." else "Strict zero-rambling executive mode."
        val prompt = "$toneNote Write in natural Roman Hinglish without markdown stars. Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9), never Devanagari numerals. $focusRule\n\nVisible Screen Text:\n$screenTxt"
        val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
        val res = HinataAiRouter.generateContentWithFallback(
            context = this@BubbleService,
            apiKey = apiKey,
            contents = contents,
            connectTimeoutMs = 4500,
            readTimeoutMs = 12000,
            overallBudgetMs = 24000L
        )
        if (res.ok && res.text.isNotBlank()) return res.text.trim()

        val lines = screenTxt.split("\n").map { it.trim() }.filter { it.length > 15 }
        return if (lines.isNotEmpty()) lines.sortedByDescending { it.length }.take(6).joinToString("\n").take(900) else screenTxt.take(900)
    }

    private val autoHideRunnable = Runnable {
        val v = popupView
        if (v != null) {
            v.animate().alpha(0f).setDuration(160L).withLayer().withEndAction {
                removePopup(stopAudio = false)
            }.start()
        } else {
            removePopup(stopAudio = false)
        }
    }

    private fun schedulePopupAutoHide(delayMs: Long = 2600L) {
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, delayMs)
    }

    private fun buildSidePillLayoutParams(): WindowManager.LayoutParams? {
        val bp = bubbleParams ?: return null
        val dm = resources.displayMetrics
        val bubbleW = dp(46)
        val margin = dp(10)
        val onLeftHalf = (bp.x + bubbleW / 2) < (dm.widthPixels / 2)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = if (onLeftHalf) (Gravity.TOP or Gravity.START) else (Gravity.TOP or Gravity.END)
            x = if (onLeftHalf) {
                (bp.x + bubbleW + dp(8)).coerceAtLeast(margin)
            } else {
                (dm.widthPixels - bp.x + dp(8)).coerceAtLeast(margin)
            }
            y = (bp.y + dp(4)).coerceIn(dp(36), (dm.heightPixels - dp(96)).coerceAtLeast(dp(36)))
        }
    }

    private fun showListeningPillNearBubble(bodyText: String, autoHideMs: Long = 0L) {
        if (!Settings.canDrawOverlays(this)) return
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) return
        mainHandler.removeCallbacks(autoHideRunnable)
        if (popupView != null && popupTitleView?.text == "Hinata Listening" && popupBodyView != null) {
            try { popupView?.animate()?.cancel() } catch (_: Exception) {}
            popupView?.alpha = 1f
            popupBodyView?.text = bodyText
            val pView = popupView
            val lp = buildSidePillLayoutParams()
            if (pView != null && lp != null) {
                try { windowManager.updateViewLayout(pView, lp) } catch (_: Exception) {}
            }
            if (autoHideMs > 0L) schedulePopupAutoHide(autoHideMs)
            return
        }
        removePopup(stopAudio = false)
        showPopup(
            "Hinata Listening",
            bodyText,
            autoHide = autoHideMs > 0L,
            hideDelayMs = if (autoHideMs > 0L) autoHideMs else 900L,
            customLayoutParams = buildSidePillLayoutParams()
        )
    }

    private fun showPopup(
        title: String,
        bodyText: String,
        autoHide: Boolean = true,
        hideDelayMs: Long = 900L,
        customLayoutParams: WindowManager.LayoutParams? = null,
        onPopupClick: (() -> Unit)? = null
    ) {
        if (!Settings.canDrawOverlays(this)) return
        val safeTitle = CommandParser.normalizeDigitsToEnglish(title)
        val safeBody = CommandParser.normalizeDigitsToEnglish(bodyText)
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        val effectiveAutoHide = if (inGameNow) true else autoHide
        val effectiveDelay = if (inGameNow) hideDelayMs.coerceAtMost(4500L) else hideDelayMs
        mainHandler.removeCallbacks(autoHideRunnable)
        if (popupView != null && popupTitleView?.text == safeTitle && popupTitleView != null && popupBodyView != null) {
            try { popupView?.animate()?.cancel() } catch (_: Exception) {}
            popupView?.alpha = 1f
            popupView?.translationY = 0f
            popupBodyView?.text = safeBody
            if (onPopupClick != null) {
                popupView?.setOnClickListener { onPopupClick() }
                popupBodyView?.setOnClickListener { onPopupClick() }
            } else {
                popupView?.setOnClickListener(null)
                popupBodyView?.setOnClickListener(null)
            }
            if (effectiveAutoHide) schedulePopupAutoHide(effectiveDelay)
            if (inGameNow) scheduleGameBubbleDim()
            return
        }
        removePopup(stopAudio = false)
        val params = customLayoutParams ?: WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(42)
        }

        val chipBg = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(0x66000000)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = chipBg
            elevation = 0f
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }

        val titleView = TextView(this).apply {
            text = safeTitle
            visibility = View.GONE
        }

        val dm = resources.displayMetrics
        val bodyView = TextView(this).apply {
            text = safeBody
            textSize = 13f
            maxLines = 2
            maxWidth = (dm.widthPixels * 0.72f).toInt()
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 1.5f, 0xCC000000.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        container.addView(titleView)
        container.addView(bodyView)
        if (onPopupClick != null) {
            container.setOnClickListener { onPopupClick() }
            bodyView.setOnClickListener { onPopupClick() }
        }

        popupTitleView = titleView
        popupBodyView = bodyView
        container.alpha = 0f
        container.translationY = -dp(6).toFloat()
        popupView = container
        windowManager.addView(container, params)
        container.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(130L)
            .setInterpolator(DecelerateInterpolator())
            .withLayer()
            .start()
        if (effectiveAutoHide) schedulePopupAutoHide(effectiveDelay)
        if (inGameNow) scheduleGameBubbleDim()
    }

    private fun removePopup(stopAudio: Boolean = true) {
        mainHandler.removeCallbacks(autoHideRunnable)
        if (stopAudio) stopSpeaking()
        popupView?.let {
            try { it.animate().cancel() } catch (_: Exception) {}
            try { windowManager.removeView(it) } catch (_: Exception) {}
            popupView = null
            popupTitleView = null
            popupBodyView = null
        }
    }

    private fun getCallReplyTemplate(): String {
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val isOwner = prefs.getBoolean("owner_mode", false)
        val def = if (isOwner) {
            "Namaste! Abhi busy hain, thodi der mein call karenge. — Lucy"
        } else {
            "Namaste! Main abhi busy hoon, thodi der mein call karunga."
        }
        return prefs.getString("call_reply_template", def)?.takeIf { it.isNotBlank() } ?: def
    }

    private fun fallbackGoogleSearch(raw: String) {
        val low = raw.lowercase()
        val fgNow = HinataAccessibilityService.getCurrentForegroundPackage()
        val isGmailOrRead = fgNow.equals("com.google.android.gm", ignoreCase = true) ||
            Regex("(padh|padho|read|mail|email|gmail|inbox|message|screen|स्क्रीन|पढ़ो|ईमेल|मेल|इनबॉक्स)", RegexOption.IGNORE_CASE).containsMatchIn(low)
        if (isGmailOrRead && !Regex("(google\\s*(?:pe|par|mein)\\s*search|गूगल\\s*(?:पर|पे|में)\\s*सर्च)", RegexOption.IGNORE_CASE).containsMatchIn(low)) {
            val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Screen ya Gmail padhne")
            val msg = if (accErr.isNotEmpty()) accErr else "Abhi screen par padhne layak clear text nahi mila — page khol kar 'screen padho' bolein."
            showPopup("Lucy Screen Reader", msg, autoHide = true, hideDelayMs = 3600L)
            speakHindi(msg)
            return
        }
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        val warmCompanion = prefs.getBoolean("warm_companion_mode", true)
        if (apiKey.isNotEmpty() && !low.contains("google search") && !low.contains("गूगल पर")) {
            ioExecutor.execute {
                val memCtx = memoryDb?.buildAiRecallContext(raw).orEmpty()
                val histCtx = buildBubbleHistoryContext()
                val nowClock = java.text.SimpleDateFormat("EEEE, dd MMM yyyy hh:mm a", java.util.Locale.US).format(java.util.Date())
                val vibeGuide = if (warmCompanion) {
                    "GIRLFRIEND MODE ON: Talk like a real, warm, lightly playful, confident Indian Hinglish girlfriend. " +
                        "Reciprocate affectionate words ('baby', 'jaan', heart emojis) naturally instead of stiff friend-zone replies ('Kaisi chal rahi hai dopahar?'). " +
                        "Always use strictly feminine Hindi verb forms ('soch rahi hoon', 'karungi', 'kar rahi hoon', 'sun rahi hoon'). " +
                        "ANTI-REPETITION: NEVER repeat the same closing template ('Batao, ... ya bas aise hi ...?') or loop words ('chill', 'aaram se'). Keep casual replies crisp (1 to 3 varied sentences). " +
                        "STRICT HONESTY: NEVER pretend to physically make/bring tea/coffee/food ('Abhi chai laati hoon') or invent unmentioned context ('Itni bhagdaad ke baad'); if asked playfully for tea, reply with honest playful wit ('Haath hote toh abhi adrak wali bana kar le aati, par abhi tumhein khud uthna padega')."
                } else {
                    "Lead directly in 1 to 3 crisp, natural Roman Hinglish sentences (NO stiff servant openings like 'Ji sir...'). Strictly feminine Hindi grammar. Never invent facts or fake physical actions."
                }
                val sysText = "You are Lucy (also recognize Hinata or Lusi if spoken by mistake). Live Clock: $nowClock. " +
                    (if (memCtx.isNotBlank()) "USER MEMORIES:\n$memCtx\n" else "") +
                    (if (histCtx.isNotBlank()) "RECENT CONTEXT:\n$histCtx\n" else "") +
                    "$vibeGuide ${HinataAiRouter.DIRECT_ACTIONABLE_RULE} Understand Hinglish voice-to-text typos silently. Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9)."
                val sysInstruction = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysText)))
                val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", raw))))
                val wantsLiveSearch = Regex(
                    "(weather|mausam|news|khabar|cricket|score|ipl|match|price|rate|gold|silver|nifty|sensex|stock|movie|film|release|latest|date|kab\\s*hai|मौसम|न्यूज़|खबर|मैच|स्कोर|दाम|भाव|मूवी|फिल्म)",
                    RegexOption.IGNORE_CASE
                ).containsMatchIn(raw)
                val res = HinataAiRouter.generateContentWithFallback(
                    context = this@BubbleService,
                    apiKey = apiKey,
                    contents = contents,
                    systemInstruction = sysInstruction,
                    connectTimeoutMs = 12000,
                    readTimeoutMs = 12000,
                    overallBudgetMs = 28000L,
                    useSearchGrounding = wantsLiveSearch
                )
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    if (res.ok && res.text.isNotBlank()) {
                        val reply = CommandParser.normalizeDigitsToEnglish(res.text.trim())
                        showPopup("Lucy", reply, autoHide = true, hideDelayMs = 6500L)
                        speakHindi(reply)
                    } else if ((low.contains("google") && !isGmailOrRead) || low.contains("search") || low.contains("सर्च") || low.contains("youtube")) {
                        presentLaunchOutcome(AppLauncher.openGoogleSearch(this@BubbleService, raw))
                    } else {
                        val msg = "Abhi jawab nahi mil saka — network check karke dobara poochhein."
                        showPopup("Lucy", msg, autoHide = true, hideDelayMs = 3200L)
                        speakHindi(msg)
                    }
                }
            }
            return
        }
        if ((low.contains("google") && !isGmailOrRead) || low.contains("search") || low.contains("सर्च") || low.contains("youtube")) {
            presentLaunchOutcome(AppLauncher.openGoogleSearch(this, raw))
        } else {
            val msg = "API key ya internet check karein — abhi offline local commands hi chal sakte hain."
            showPopup("Lucy", msg, autoHide = true, hideDelayMs = 3200L)
            speakHindi(msg)
        }
    }

    private fun verifyAppOpened(expectedHint: String, label: String) {
        if (HinataAccessibilityService.instance == null) return
        mainHandler.postDelayed({
            val curPkg = HinataAccessibilityService.getCurrentForegroundPackage().lowercase()
            val hint = expectedHint.lowercase()
            if (curPkg.isNotEmpty() && !curPkg.contains(hint) && !hint.contains(curPkg)) {
                showPopup("Lucy Check", "$label check karein — screen par confirm nahi hua.", autoHide = true, hideDelayMs = 3000L)
            }
        }, 1200L)
    }

    private data class StepExecOutcome(
        val ok: Boolean,
        val summaryText: String,
        val expectedPkg: String = ""
    )

    private fun executeAgentPlan(plan: AgentPlan, raw: String, inGame: Boolean = false) {
        val steps = plan.steps
        if (steps.isEmpty()) {
            if (!inGame) fallbackGoogleSearch(raw)
            return
        }
        runAgentStepAt(steps, 0, raw, inGame, mutableListOf())
    }

    private fun runAgentStepAt(
        steps: List<ToolDecision>,
        index: Int,
        raw: String,
        inGame: Boolean,
        outcomes: MutableList<StepExecOutcome>
    ) {
        if (index >= steps.size) {
            if (steps.size > 1 && outcomes.isNotEmpty()) {
                val okParts = outcomes.filter { it.ok && it.summaryText.isNotBlank() }.map { it.summaryText.trimEnd('.') }
                val failParts = outcomes.filter { !it.ok && it.summaryText.isNotBlank() }.map { it.summaryText.trimEnd('.') }
                val honestMsg = when {
                    failParts.isEmpty() && okParts.isNotEmpty() -> okParts.joinToString(", aur ") + "."
                    okParts.isNotEmpty() && failParts.isNotEmpty() -> "${okParts.joinToString(", ")}; lekin ${failParts.joinToString(", ")}."
                    failParts.isNotEmpty() -> failParts.joinToString(", aur ") + "."
                    else -> "Saare steps check ho gaye."
                }
                showPopup("Lucy Multi-Task", honestMsg, autoHide = true, hideDelayMs = 5200L)
                speakHindi(honestMsg)
                notifyDone(honestMsg)
            }
            return
        }
        val step = steps[index]
        val isMulti = steps.size > 1
        val stepPrefix = if (isMulti) "Step ${index + 1}/${steps.size}: " else ""
        val outcome = executeSingleStep(step, raw, stepPrefix, speakStep = !isMulti, inGame = inGame)
        outcomes.add(outcome)
        val expectedPkg = outcome.expectedPkg

        if (index + 1 >= steps.size) {
            if (isMulti && outcomes.isNotEmpty()) {
                mainHandler.postDelayed({
                    val okParts = outcomes.filter { it.ok && it.summaryText.isNotBlank() }.map { it.summaryText.trimEnd('.') }
                    val failParts = outcomes.filter { !it.ok && it.summaryText.isNotBlank() }.map { it.summaryText.trimEnd('.') }
                    val honestMsg = when {
                        failParts.isEmpty() && okParts.isNotEmpty() -> okParts.joinToString(", aur ") + "."
                        okParts.isNotEmpty() && failParts.isNotEmpty() -> "${okParts.joinToString(", ")}; lekin ${failParts.joinToString(", ")}."
                        failParts.isNotEmpty() -> failParts.joinToString(", aur ") + "."
                        else -> "Saare steps check ho gaye."
                    }
                    showPopup("Lucy Multi-Task", honestMsg, autoHide = true, hideDelayMs = 5200L)
                    speakHindi(honestMsg)
                    notifyDone(honestMsg)
                }, 700L)
            }
            return
        }

        val delayMs = if (expectedPkg.isNotEmpty()) 950L else 420L
        mainHandler.postDelayed({
            if (expectedPkg.isNotEmpty() && !inGame && HinataAccessibilityService.instance != null) {
                val cur = HinataAccessibilityService.getCurrentForegroundPackage().lowercase()
                val exp = expectedPkg.lowercase()
                if (cur.isNotEmpty() && !cur.contains(exp) && !exp.contains(cur)) {
                    executeSingleStep(step, raw, stepPrefix, speakStep = false, inGame = inGame)
                    mainHandler.postDelayed({
                        runAgentStepAt(steps, index + 1, raw, inGame, outcomes)
                    }, 900L)
                    return@postDelayed
                }
            }
            runAgentStepAt(steps, index + 1, raw, inGame, outcomes)
        }, delayMs)
    }

    private fun executeSingleStep(d: ToolDecision, raw: String, prefix: String, speakStep: Boolean, inGame: Boolean): StepExecOutcome {
        when (d.action) {
            "camera_vision" -> {
                launchCameraVision(d.query.ifEmpty { raw })
                return StepExecOutcome(true, "Camera Vision khol diya")
            }
            "set_alarm" -> {
                val src = "${d.whenText} ${d.task}".trim().ifEmpty { raw }
                val tm = TIME_HM_RX.find(src)
                if (tm != null) {
                    var h = tm.groupValues[1].toIntOrNull() ?: 7
                    val m = tm.groupValues[2].toIntOrNull() ?: 0
                    val sl = src.lowercase()
                    val isPm = PM_RX.containsMatchIn(sl)
                    val isAm = AM_RX.containsMatchIn(sl)
                    if (isPm && h < 12) h += 12
                    if (isAm && h == 12) h = 0
                    if (inGame) {
                        val msg = scheduleBackgroundAlarm(h, m)
                        showPopup("⏰ Game-Safe Alarm", prefix + msg, autoHide = true, hideDelayMs = 3400L)
                        if (speakStep) speakHindi(msg)
                    } else {
                        val out = AppLauncher.setAlarm(this, h, m)
                        showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                        if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    }
                } else {
                    val parsed = HinataReminderManager.parseNaturalReminder(src)
                    if (parsed != null) {
                        HinataReminderManager.scheduleReminder(this, "Lucy Alarm", parsed.first)
                        val whenStr = HinataReminderManager.formatReadableTime(parsed.first)
                        showPopup("⏰ Alarm Set", "${prefix}Alarm ($whenStr)", autoHide = true, hideDelayMs = 3500L)
                        if (speakStep) speakHindi("$whenStr ka alarm set kar diya hai.")
                    }
                }
            }
            "swipe_up_scroll" -> {
                executeSwipeGesture(isUp = true, prefix = prefix, speakStep = speakStep)
            }
            "swipe_down_scroll" -> {
                executeSwipeGesture(isUp = false, prefix = prefix, speakStep = speakStep)
            }
            "perform_back" -> {
                executePerformBack(prefix = prefix, speakStep = speakStep)
            }
            "perform_home" -> {
                executePerformHome(prefix = prefix, speakStep = speakStep)
            }
            "perform_recents" -> {
                executePerformRecents(prefix = prefix, speakStep = speakStep)
            }
            "toggle_media_play_pause" -> {
                executeToggleMediaPlayPause(prefix = prefix, speakStep = speakStep)
            }
            "universal_sleep_timer" -> {
                val mins = SLEEP_INT_RX.find(d.whenText.ifEmpty { raw })?.groupValues?.get(1)?.toIntOrNull() ?: 0
                executeSetUniversalSleepTimer(mins, prefix = prefix, speakStep = speakStep)
            }
            "cancel_sleep_timer" -> {
                executeCancelUniversalSleepTimer(prefix = prefix, speakStep = speakStep)
            }
            "read_notifications" -> {
                executeReadNotifications(prefix = prefix, speakStep = speakStep)
            }
            "reply_notification" -> {
                executeReplyNotification(d.query.ifEmpty { d.task }, prefix = prefix, speakStep = speakStep)
            }
            "toggle_flashlight" -> {
                val off = d.query.lowercase().contains("off") || d.task.lowercase().contains("off")
                executeToggleFlashlight(!off, prefix = prefix, speakStep = speakStep)
            }
            "take_screenshot" -> {
                executeTakeScreenshot(prefix = prefix, speakStep = speakStep)
            }
            "adjust_volume" -> {
                val q = d.query.lowercase()
                val pct = SLEEP_INT_RX.find(q)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                val mode = when {
                    q.contains("mute") -> "mute"
                    q.contains("full") -> "full"
                    q.contains("down") || q.contains("low") -> "down"
                    q.contains("up") -> "up"
                    pct in 0..100 -> "percent"
                    else -> "full"
                }
                executeAdjustVolume(mode, pct, prefix = prefix, speakStep = speakStep)
            }
            "toggle_dnd" -> {
                val off = d.query.lowercase().contains("off") || d.task.lowercase().contains("off")
                executeToggleDnd(!off, prefix = prefix, speakStep = speakStep)
            }
            "open_wifi_panel" -> {
                executeOpenWifiPanel(prefix = prefix, speakStep = speakStep)
            }
            "open_bluetooth_settings" -> {
                executeOpenBluetoothSettings(prefix = prefix, speakStep = speakStep)
            }
            "battery_status" -> {
                val compact = HinataBatteryMonitor.getBatteryCompactText(this)
                executeBatteryStatus(prefix = prefix, speakStep = speakStep)
                return StepExecOutcome(true, "Battery $compact")
            }
            "jarvis_protocol" -> {
                val p = when {
                    d.query.contains("game", ignoreCase = true) || d.target.contains("game", ignoreCase = true) -> "game"
                    d.query.contains("sleep", ignoreCase = true) || d.target.contains("sleep", ignoreCase = true) -> "sleep"
                    else -> "study"
                }
                executeJarvisProtocol(p, inGame = inGame, prefix = prefix, speakStep = speakStep)
            }
            "jarvis_hud" -> {
                executeJarvisTacticalHud(prefix = prefix, speakStep = speakStep)
            }
            "jarvis_screen_scan" -> {
                val k = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE).getString("gemini_api_key", "")?.trim().orEmpty()
                executeJarvisScreenScan(k, prefix = prefix, speakStep = speakStep)
            }
            "deep_link_teleport" -> {
                val tgt = d.target.ifEmpty { "battery" }
                val arg = d.query.ifEmpty { d.appName }
                executeDeepLinkTeleport(tgt, arg, inGame = inGame, prefix = prefix, speakStep = speakStep)
            }
            "translate_screen" -> {
                executeTranslateOrSummarizeScreen(prefix = prefix, speakStep = speakStep)
            }
            "open_doc_reader" -> {
                executeOpenDocumentReader(prefix = prefix, speakStep = speakStep)
            }
            "share_last_screenshot" -> {
                val wa = d.target.lowercase().contains("whatsapp") || raw.lowercase().contains("whatsapp")
                executeShareLastScreenshot(wa, prefix = prefix, speakStep = speakStep)
            }
            "share_location" -> {
                executeShareLocation(prefix = prefix, speakStep = speakStep)
            }
            "good_night_routine" -> {
                val sleepMins = SLEEP_INT_RX.find(d.whenText)?.groupValues?.get(1)?.toIntOrNull() ?: 30
                executeGoodNight(null, null, sleepMins.coerceIn(1, 240), inGame, prefix = prefix, speakStep = speakStep)
            }
            "focus_mode_routine" -> {
                val mins = SLEEP_INT_RX.find(d.whenText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                executeFocusMode(mins * 60, inGame, prefix = prefix, speakStep = speakStep)
            }
            "play_mini_youtube" -> {
                val explicitMini = hasExplicitMiniPlayerTrigger(raw)
                val cleanQ = d.query.ifEmpty { d.task }.trim()
                if (explicitMini && !isFallbackFakeMiniQuery(cleanQ)) {
                    miniPlayer?.show(cleanQ)
                    showPopup("🎵 Mini YouTube", "${prefix}Chhote window mein: $cleanQ", autoHide = true, hideDelayMs = 3000L)
                    if (speakStep) speakHindi("Chhote window mein $cleanQ chala rahi hoon.")
                } else {
                    val fgNow = HinataAccessibilityService.getCurrentForegroundPackage()
                    executePlayVisibleScreenVideo(fgNow)
                }
            }
            "close_mini_player" -> {
                miniPlayer?.close()
                showPopup("🎵 Mini Player", "${prefix}Mini player band kar diya.", autoHide = true, hideDelayMs = 2400L)
                if (speakStep) speakHindi("Mini player band kar diya.")
            }
            "return_to_hinata" -> {
                returnToHinataHome(prefix, speakStep)
            }
            "stop_local_music" -> {
                executeStopLocalMusic(prefix = prefix, speakStep = speakStep)
            }
            "next_local_music" -> {
                executeNextLocalMusic(prefix = prefix, speakStep = speakStep)
            }
            "prev_local_music" -> {
                executePrevLocalMusic(prefix = prefix, speakStep = speakStep)
            }
            "check_live_time" -> {
                executeLiveTimeCheck(prefix = prefix, speakStep = speakStep)
            }
            "play_local_music" -> {
                val sleepMins = SLEEP_INT_RX.find(d.whenText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val wantsSleepLock = CommandParser.isExplicitSleepLockRequest(raw)
                executePlayLocalMusic(d.query, sleepMins, lockScreenOnEnd = wantsSleepLock, prefix = prefix, speakStep = speakStep)
            }
            "save_daily_journal" -> {
                saveTodayJournalSilently(prefix, speakStep)
            }
            "check_weather" -> {
                fetchWeatherAndMoodAsync(wantsWeather = true, wantsMood = false, prefix = prefix, speakStep = speakStep)
            }
            "check_mood" -> {
                fetchWeatherAndMoodAsync(wantsWeather = false, wantsMood = true, prefix = prefix, speakStep = speakStep)
            }
            "list_reminders" -> showRemindersListPopup()
            "delete_reminder" -> {
                val kw = d.query.ifEmpty { d.task }
                val rem = HinataReminderManager.deleteMatching(this, kw)
                val msg = if (rem != null) "${prefix}Hata diya: ${rem.title}" else "${prefix}Reminder nahi mila."
                showPopup("Lucy Reminders", msg, autoHide = true, hideDelayMs = 3200L)
                if (speakStep) speakHindi(msg)
            }
            "set_reminder" -> {
                val combine = "${d.whenText} ${d.task}".trim().ifEmpty { raw }
                val parsed = HinataReminderManager.parseNaturalReminder(combine)
                if (parsed != null) {
                    val (ms, t) = parsed
                    val finalTask = d.task.ifEmpty { t }
                    HinataReminderManager.scheduleReminder(this, finalTask, ms)
                    val whenStr = HinataReminderManager.formatReadableTime(ms)
                    showPopup("Lucy Reminder", "$prefix$finalTask ($whenStr)", autoHide = true, hideDelayMs = 4200L)
                    if (speakStep) speakHindi("Reminder set ho gaya: $finalTask, $whenStr par.")
                } else {
                    showPopup("Lucy Reminder", "${prefix}Time thoda saaf bolein.", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi("Time bhi batao.")
                }
            }
            "save_memory" -> {
                val fact = d.task.ifEmpty { d.query.ifEmpty { raw } }
                memoryDb?.rememberWithStatusAsync("preference", fact) { res ->
                    if (isServiceDestroyed) return@rememberWithStatusAsync
                    val isNew = res.second
                    val label = if (isNew) "${prefix}Memory save: $fact" else "${prefix}Memory updated: $fact"
                    showPopup("🧠 Memory Saved", label, autoHide = true, hideDelayMs = 3500L)
                    if (speakStep) speakHindi("Yeh memory mein save kar liya hai.")
                }
            }
            "search_memory" -> {
                val q = d.query.ifEmpty { d.task }
                memoryDb?.searchOrRecentAsync(q, 5) { saved ->
                    if (isServiceDestroyed) return@searchOrRecentAsync
                    val msg = if (saved.isEmpty()) "${prefix}Koi matching memory nahi mili." else prefix + saved.joinToString(" | ") { it.content }
                    showPopup("🧠 Lucy Memory", msg, autoHide = true, hideDelayMs = 4500L)
                    if (speakStep) speakHindi(if (saved.isEmpty()) "Is baare mein koi memory nahi mili." else "Haan yaad hai: " + saved.first().content)
                }
            }
            "delete_memory" -> {
                val q = d.query.ifEmpty { d.task }
                memoryDb?.deleteMatchingMemoryAsync(q) { rem ->
                    if (isServiceDestroyed) return@deleteMatchingMemoryAsync
                    val msg = if (rem != null) "${prefix}Memory hata di: ${rem.content}" else "${prefix}Matching memory nahi mili."
                    showPopup("🧠 Lucy Memory", msg, autoHide = true, hideDelayMs = 3500L)
                    if (speakStep) speakHindi(msg)
                }
            }
            "call_contact" -> {
                val tgt = d.target.ifEmpty { d.query }
                val cleanedDigits = tgt.replace(NON_DIGITS_PLUS_RX, "")
                if (cleanedDigits.length >= 10) {
                    val out = AppLauncher.openDialer(this, tgt, cleanedDigits)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3500L)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                } else {
                    lookupContactPhoneAsync(tgt) { pair ->
                        if (isServiceDestroyed) return@lookupContactPhoneAsync
                        if (pair != null) {
                            val out = AppLauncher.openDialer(this, pair.first, pair.second)
                            showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3500L)
                            if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                        } else {
                            showPopup("Lucy Dialer", "${prefix}Contact nahi mila.", autoHide = true)
                            if (speakStep) speakHindi("Contact nahi mila.")
                        }
                    }
                }
            }
            "copy_number" -> {
                val tgt = d.target.ifEmpty { d.query }
                lookupContactPhoneAsync(tgt) { pair ->
                    if (isServiceDestroyed) return@lookupContactPhoneAsync
                    if (pair != null) {
                        try {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("Phone Number", pair.second))
                        } catch (_: Exception) {}
                        showPopup("📋 Number Copied", "$prefix${pair.first} — ${pair.second}", autoHide = true, hideDelayMs = 4500L)
                        if (speakStep) speakHindi("${pair.first} ka number copy kar diya hai: ${pair.second}.")
                    } else {
                        showPopup("Lucy Contacts", "${prefix}Number nahi mila.", autoHide = true)
                        if (speakStep) speakHindi("Number nahi mila.")
                    }
                }
            }
            "create_note" -> {
                val txtNote = d.task.ifEmpty { d.query }
                if (inGame) {
                    memoryDb?.rememberWithStatus("note", txtNote)
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Lucy Note", txtNote))
                    } catch (_: Exception) {}
                    showPopup("📝 Note Saved", "${prefix}Game-Safe Note saved.", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi("Note background mein save kar diya hai.")
                    return StepExecOutcome(true, "Note save kar diya")
                } else {
                    val out = AppLauncher.openNotePreFill(this, txtNote)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3500L)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return StepExecOutcome(out.ok, out.popupText, out.packageName)
                }
            }
            "open_notes" -> {
                if (inGame) {
                    saveTodayJournalSilently(prefix, speakStep)
                    return StepExecOutcome(true, "Note background mein save kiya")
                } else {
                    val out = AppLauncher.openNotesApp(this)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3000L)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return StepExecOutcome(out.ok, out.popupText, out.packageName)
                }
            }
            "search_in_app" -> {
                val app = d.appName.lowercase()
                val q = d.query.ifEmpty { raw }
                if (app.contains("youtube") || app.contains("यूट्यूब")) {
                    if (inGame) {
                        miniPlayer?.show(q)
                        showPopup("🎵 Mini YouTube", "${prefix}Chhote window mein: $q", autoHide = true)
                        if (speakStep) speakHindi("Chhote window mein $q chala rahi hoon.")
                        return StepExecOutcome(true, "Mini YouTube chalu")
                    }
                    val out = AppLauncher.openYouTube(this, q)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return StepExecOutcome(out.ok, out.popupText, out.packageName)
                }
                val shop = AppLauncher.lookupShopTarget(app, q)
                if (shop != null && !inGame) {
                    val out = AppLauncher.openAppProductSearch(this, shop.first, shop.second, shop.third, q)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return StepExecOutcome(out.ok, out.popupText, out.packageName)
                }
                val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
                if (!inGame && HinataAccessibilityService.instance != null && !AppLauncher.isPaymentOrBankingPackage(fgPkg)) {
                    HinataAccessibilityService.performInAppSearch(q) { ok, info ->
                        mainHandler.post {
                            showPopup("Lucy", prefix + info, autoHide = true)
                            if (ok && speakStep) speakHindi("Search kar diya.")
                        }
                    }
                    return StepExecOutcome(true, "In-app search: $q")
                } else if (!inGame) {
                    val out = AppLauncher.openGoogleSearch(this, q)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return StepExecOutcome(out.ok, out.popupText)
                }
            }
            "open_app" -> {
                if (inGame && (d.appName.lowercase().contains("youtube") || d.appName.lowercase().contains("यूट्यूब"))) {
                    val cleanQ = d.query.trim()
                    if (hasExplicitMiniPlayerTrigger(raw) && !isFallbackFakeMiniQuery(cleanQ)) {
                        miniPlayer?.show(cleanQ)
                        showPopup("🎵 Mini YouTube", "${prefix}Mini YouTube khol diya.", autoHide = true)
                        if (speakStep) speakHindi("Mini YouTube chalu kar diya hai.")
                        return StepExecOutcome(true, "Mini YouTube chalu")
                    } else {
                        showPopup("Lucy Game-Safe", "${prefix}Game chalu hai — mini window ke liye 'mini window mein <song>' bolein.", autoHide = true)
                        return StepExecOutcome(false, "Game-Safe mode mein full-screen open blocked")
                    }
                }
                val out = AppLauncher.openDynamicApp(this, d.appName)
                showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                return StepExecOutcome(out.ok, out.popupText, out.packageName)
            }
            "search_photos" -> {
                val q = d.query.ifEmpty { raw }
                val out = AppLauncher.openGooglePhotosSearch(this, q)
                showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3500L)
                if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                return StepExecOutcome(out.ok, out.popupText, out.packageName)
            }
            "open_notifications" -> {
                val ok = HinataAccessibilityService.performOpenNotifications()
                val msg = if (ok) "Notification panel khol diya." else "Notification panel nahi khula."
                showPopup("Lucy Notification Shade", prefix + msg, autoHide = true, hideDelayMs = 2000L)
                if (speakStep && !ok) speakHindi(msg)
            }
            "open_quick_settings" -> {
                val ok = HinataAccessibilityService.performQuickSettings()
                val msg = if (ok) "Quick Settings khol diya." else "Quick Settings nahi khula."
                showPopup("Lucy Control Panel", prefix + msg, autoHide = true, hideDelayMs = 2000L)
                if (speakStep && !ok) speakHindi(msg)
            }
            "youtube_seek" -> {
                val fwd = !d.query.lowercase().contains("back") && !d.target.lowercase().contains("back")
                val ok = HinataAccessibilityService.seekYouTubeVideo(fwd)
                showPopup("YouTube Seek", prefix + (if (ok) (if (fwd) "+10s" else "-10s") else "Seek nahi hua"), autoHide = true, hideDelayMs = 1500L)
            }
            "youtube_next_prev" -> {
                val next = !d.query.lowercase().contains("prev") && !d.target.lowercase().contains("prev")
                HinataAccessibilityService.clickYouTubeNextPrev(next) { ok ->
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        showPopup("YouTube", prefix + (if (ok) (if (next) "Next Video" else "Previous Video") else "Button nahi mila"), autoHide = true, hideDelayMs = 1600L)
                    }
                }
            }
            "auto_scroll" -> {
                val off = d.query.lowercase().contains("off") || d.query.lowercase().contains("stop") || d.task.lowercase().contains("band")
                if (!off) {
                    HinataAccessibilityService.startAutoScrollReels()
                    showPopup("🎬 Auto-Scroll ON", "${prefix}Auto-scroll shuru kar diya.", autoHide = true, hideDelayMs = 2000L)
                    if (speakStep) speakHindi("Auto scroll shuru kar diya.")
                } else {
                    HinataAccessibilityService.stopAutoScrollReels()
                    showPopup("🎬 Auto-Scroll OFF", "${prefix}Auto-scroll band kar diya.", autoHide = true, hideDelayMs = 2000L)
                    if (speakStep) speakHindi("Auto scroll band kar diya.")
                }
            }
            "click_text" -> {
                val lbl = d.target.ifEmpty { d.query }
                if (HinataAccessibilityService.getAccessibilityProblemMessage(this, "Tap karne").isNotEmpty()) {
                    showPopup("Lucy Accessibility", prefix + "Accessibility connected nahi hai", autoHide = true, hideDelayMs = 2400L)
                    return StepExecOutcome(false, "$lbl select nahi ho saka (Accessibility off hai)")
                }
                val ok = HinataAccessibilityService.clickNodeByText(lbl)
                showPopup("Lucy Tap", prefix + (if (ok) "Tapped $lbl" else "$lbl nahi mila"), autoHide = true, hideDelayMs = 1800L)
                return StepExecOutcome(ok, if (ok) "$lbl select kar diya" else "$lbl screen par nahi mila")
            }
            "answer_only" -> {
                val reply = d.replyHinglish.ifEmpty { "Samajh gayi." }
                showPopup("Lucy", prefix + reply, autoHide = true, hideDelayMs = 4500L)
                if (speakStep) speakHindi(reply)
                return StepExecOutcome(true, reply)
            }
            else -> {
                if (!inGame) {
                    val out = AppLauncher.openGoogleSearch(this, d.query.ifEmpty { raw })
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return StepExecOutcome(out.ok, out.popupText)
                }
            }
        }
        return StepExecOutcome(true, d.action.replace('_', ' '))
    }

    private fun lookupContactPhoneAsync(queryName: String, onDone: (Pair<String, String>?) -> Unit) {
        ioExecutor.execute {
            val res = lookupContactPhone(queryName)
            mainHandler.post { onDone(res) }
        }
    }

    private fun lookupContactPhone(queryName: String): Pair<String, String>? {
        val q = queryName.lowercase().trim()
        if (q.isEmpty()) return null
        return try {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            contentResolver.query(uri, proj, null, null, null)?.use { cursor ->
                var bestName = ""
                var bestNum = ""
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim().orEmpty()
                    val num = cursor.getString(1)?.replace(PHONE_CLEAN_RX, "")?.trim().orEmpty()
                    if (name.isEmpty() || num.isEmpty()) continue
                    val nl = name.lowercase()
                    if (nl == q) return name to num
                    if (bestNum.isEmpty() && nl.contains(q)) {
                        bestName = name
                        bestNum = num
                    }
                }
                if (bestNum.isNotEmpty()) bestName to bestNum else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun handleMorningBriefing() {
        ioExecutor.execute {
            val todayList = HinataReminderManager.getTodayReminders(this)
            val speech = if (todayList.isEmpty()) {
                "Good morning Sir! Aaj aapke koi pending reminders nahi hain. Aaj ka din shandaar rahe!"
            } else {
                val top = todayList.take(3).joinToString(", ") {
                    "${it.title} (${HinataReminderManager.formatReadableTime(it.triggerAtMs).substringAfter("• ")})"
                }
                "Good morning Sir! Aaj aapke ${todayList.size} reminders hain: $top."
            }
            val body = if (todayList.isEmpty()) {
                "Aaj koi pending reminder nahi hai."
            } else {
                "${todayList.size} reminders: " + todayList.take(2).joinToString(" | ") { it.title }
            }
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("☀️ Morning Briefing", body, autoHide = true, hideDelayMs = 6500L)
                speakHindi(speech)
            }
        }
    }

    private fun showRemindersListPopup() {
        ioExecutor.execute {
            val items = HinataReminderManager.getUpcomingReminders(this)
            mainHandler.post {
                if (isServiceDestroyed) return@post
                renderRemindersListPopup(items)
            }
        }
    }

    private fun renderRemindersListPopup(items: List<HinataReminder>) {
        if (items.isEmpty()) {
            val msg = "Abhi koi pending reminder nahi hai."
            showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3000L)
            speakHindi(msg)
            return
        }
        val next = items.first()
        speakHindi("Sir, aapke ${items.size} reminders hain. Agla hai ${next.title}, ${HinataReminderManager.formatReadableTime(next.triggerAtMs)} par.")

        removePopup(stopAudio = false)
        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            (dm.widthPixels * 0.90).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(76)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#140D2B"))
                setStroke(dp(1), Color.parseColor("#8B5CF6"))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "⏰ Pending Reminders (${items.size})"
            textSize = 14.5f
            setTextColor(Color.parseColor("#DDD6FE"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener { removePopup(stopAudio = true) }
        })
        container.addView(header)

        for (r in items.take(5)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(4))
            }
            row.addView(TextView(this).apply {
                text = "• ${r.title}\n  ${HinataReminderManager.formatReadableTime(r.triggerAtMs)}"
                textSize = 12.5f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(this).apply {
                text = "🗑️"
                textSize = 14f
                setPadding(dp(8), dp(4), dp(6), dp(4))
                setOnClickListener {
                    HinataReminderManager.markDone(this@BubbleService, r.id)
                    showRemindersListPopup()
                }
            })
            container.addView(row)
        }

        popupView = container
        windowManager.addView(container, params)
        if (CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())) {
            schedulePopupAutoHide(5000L)
            scheduleGameBubbleDim()
        }
    }

    private fun handleReminderAlert(reminderId: Int, title: String) {
        val speech = "Sir! Aapka time ho gaya hai! Abhi $title ka samay hai, jaldi kar lijiye!"
        speakHindi(speech)

        removePopup(stopAudio = false)
        val type = overlayType()
        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            (dm.widthPixels * 0.90).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(76)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#1D1038"))
                setStroke(dp(2), Color.parseColor("#A78BFA"))
            }
        }

        val titleView = TextView(this).apply {
            text = "⏰ Hinata Reminder — Time ho gaya!"
            textSize = 15f
            setTextColor(Color.parseColor("#DDD6FE"))
        }
        val bodyView = TextView(this).apply {
            text = "Sir, abhi: $title"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(12))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val doneBtn = TextView(this).apply {
            text = "✅ Done"
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#059669"))
            }
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                HinataReminderManager.markDone(this@BubbleService, reminderId)
                removePopup(stopAudio = true)
            }
        }
        val snoozeBtn = TextView(this).apply {
            text = "⏰ +10 min"
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#7C3AED"))
            }
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val r = HinataReminderManager.snoozeReminder(this@BubbleService, reminderId, title, 10)
                val msg = "10 min baad (${HinataReminderManager.formatReadableTime(r.triggerAtMs)}) yaad dilaungi."
                removePopup(stopAudio = true)
                showPopup("Hinata Reminder", msg, autoHide = true, hideDelayMs = 3000L)
            }
        }

        btnRow.addView(doneBtn)
        btnRow.addView(snoozeBtn)
        container.addView(titleView)
        container.addView(bodyView)
        container.addView(btnRow)

        popupView = container
        windowManager.addView(container, params)
        if (CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())) {
            schedulePopupAutoHide(5000L)
            scheduleGameBubbleDim()
        }
    }

    private fun handleIncomingOrMissedCallAlert(
        callerName: String,
        callerNumber: String,
        isMissed: Boolean,
        autoSmsSent: Boolean,
        isSpam: Boolean,
        spamReason: String
    ) {
        val speech = when {
            isSpam && !isMissed -> "Savdhaan Sir! $callerName se suspected spam call aa raha hai. $spamReason. Dhyaan se uthaiye!"
            isMissed && autoSmsSent -> "Sir, $callerName ka missed call tha. Maine auto SMS bhej diya hai."
            isMissed -> "Sir, $callerName ka missed call aaya hai. Kya main WhatsApp ya SMS se reply bhej doon?"
            else -> "Sir, $callerName ka call aa raha hai."
        }
        speakHindi(speech)

        removePopup(stopAudio = false)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            (dm.widthPixels * 0.90).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(76)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor(if (isSpam) "#2A0A14" else "#140D2B"))
                setStroke(dp(2), Color.parseColor(if (isSpam) "#EF4444" else "#8B5CF6"))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = when {
                isSpam -> "⚠️ Suspected Spam Call"
                isMissed -> "📵 Missed Call Alert"
                else -> "📞 Incoming Call Alert"
            }
            textSize = 15f
            setTextColor(Color.parseColor(if (isSpam) "#FCA5A5" else "#DDD6FE"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#334155"))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                if (isCaptureActive()) {
                    finishOneShotCommandCapture("")
                } else {
                    removePopup(stopAudio = true)
                }
            }
        }
        header.addView(titleView)
        header.addView(closeBtn)

        val infoText = buildString {
            append(callerName)
            if (callerNumber.isNotEmpty() && callerNumber != callerName) append(" ($callerNumber)")
            if (isSpam && spamReason.isNotEmpty()) append("\n⚠️ $spamReason")
            if (autoSmsSent) append("\n✅ Auto-SMS bhej diya gaya hai.")
        }
        val infoView = TextView(this).apply {
            text = infoText
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(10))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val waBtn = TextView(this).apply {
            text = "💬 WhatsApp"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#059669"))
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                val digits = callerNumber.replace(NON_DIGITS_RX, "")
                val waNum = if (digits.length == 10) "91$digits" else digits
                val url = if (waNum.isNotEmpty()) {
                    "https://wa.me/$waNum?text=${Uri.encode(getCallReplyTemplate())}"
                } else {
                    "https://wa.me/?text=${Uri.encode(getCallReplyTemplate())}"
                }
                val waIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try { startActivity(waIntent) } catch (_: Exception) {}
                removePopup(stopAudio = true)
            }
        }

        val smsBtn = TextView(this).apply {
            text = "✉️ SMS Reply"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#6D28D9"))
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                val msg = getCallReplyTemplate()
                if (callerNumber.isNotEmpty()) {
                    val smsUri = Uri.parse("smsto:${Uri.encode(callerNumber)}")
                    val smsIntent = Intent(Intent.ACTION_SENDTO, smsUri).apply {
                        putExtra("sms_body", msg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try { startActivity(smsIntent) } catch (_: Exception) {}
                }
                removePopup(stopAudio = true)
            }
        }

        val spamBtn = TextView(this).apply {
            text = "🚫 Spam"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#B91C1C"))
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
            setOnClickListener {
                if (callerNumber.isNotEmpty()) {
                    ScamDetector.markSpamNumber(this@BubbleService, callerNumber)
                    speakHindi("Theek hai Sir, maine is number ko spam list mein daal diya hai.")
                }
                removePopup(stopAudio = false)
            }
        }

        btnRow.addView(waBtn)
        btnRow.addView(smsBtn)
        if (callerNumber.isNotEmpty()) btnRow.addView(spamBtn)

        container.addView(header)
        container.addView(infoView)
        container.addView(btnRow)

        popupView = container
        windowManager.addView(container, params)
        if (CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())) {
            schedulePopupAutoHide(5000L)
            scheduleGameBubbleDim()
        }
    }

    private fun handleScamAlert(sender: String, reason: String, preview: String) {
        val speech = "Savdhaan Sir! $sender se aaya yeh message scam ho sakta hai. $reason. Bank details, OTP ya UPI PIN bilkul share mat kijiye!"
        speakHindi(speech)

        removePopup(stopAudio = false)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            (dm.widthPixels * 0.92).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(76)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#3B0A14"))
                setStroke(dp(2), Color.parseColor("#EF4444"))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = "🚨 SCAM / FRAUD ALERT"
            textSize = 15.5f
            setTextColor(Color.parseColor("#FECACA"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#7F1D1D"))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                if (isCaptureActive()) {
                    finishOneShotCommandCapture("")
                } else {
                    removePopup(stopAudio = true)
                }
            }
        }
        header.addView(titleView)
        header.addView(closeBtn)

        val bodyView = TextView(this).apply {
            text = "From: $sender\n⚠️ Khatra: $reason\n\n\"$preview\"\n\n❌ Koi OTP, PIN, Bank Detail ya link click mat kijiye!"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
        }

        container.addView(header)
        container.addView(bodyView)

        popupView = container
        windowManager.addView(container, params)
        if (CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())) {
            schedulePopupAutoHide(5000L)
            scheduleGameBubbleDim()
        }
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        isServiceRunning = false
        if (activeInstance === this) activeInstance = null
        clipVaultListener?.let { listener ->
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.removePrimaryClipChangedListener(listener)
            } catch (_: Exception) {}
        }
        clipVaultListener = null
        HinataAccessibilityService.onForegroundPackageChanged = null
        HinataSleepTimer.closeMiniPlayerCallback = null
        batteryReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        batteryReceiver = null
        screenStateReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        screenStateReceiver = null
        unregisterAirWaveSensor()
        HinataAccessibilityService.stopAutoScrollReels()
        activeSnapAnimator?.cancel()
        activeSnapAnimator = null
        hardStopAllMicAndLoops(stopServiceToo = false)
        hasPromotedMicFgs = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        mainHandler.removeCallbacksAndMessages(null)
        miniPlayer?.close()
        miniPlayer = null
        removePopup(stopAudio = true)
        voiceHelper?.shutdown()
        voiceHelper = null
        try { memoryDb?.close() } catch (_: Exception) {}
        memoryDb = null
        try { ioExecutor.shutdownNow() } catch (_: Exception) {}
        bubbleView?.let {
            try { it.setOnTouchListener(null) } catch (_: Exception) {}
            try { it.animate().cancel() } catch (_: Exception) {}
            try { windowManager.removeView(it) } catch (_: Exception) {}
            bubbleView = null
        }
        super.onDestroy()
    }
}
