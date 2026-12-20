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
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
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
import kotlin.math.sqrt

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

        @Volatile
        var isServiceRunning: Boolean = false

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
                            showPopup("Hinata AI", "Kuch sunai nahi diya, fir bolein.", autoHide = true, hideDelayMs = 2400L)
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
                    wakeWordName = rawName.ifEmpty { "Hinata" }
                    stopOfflineWakeStandby()
                    updateBubbleVisualState(activeListening = isCaptureActive())
                    if (isServiceRunning) {
                        startForegroundNotification()
                    }
                    if (wakeWordEnabled) {
                        scheduleOfflineWakeResume(280L)
                    }
                }
            }
            ACTION_RELOAD_WAKE_ENGINE -> {
                mainHandler.post {
                    val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    wakeWordEnabled = prefs.getBoolean("wake_word_enabled", false)
                    wakeWordName = prefs.getString("wake_word_name", "Hinata")?.trim()?.ifEmpty { "Hinata" } ?: "Hinata"
                    stopOfflineWakeStandby()
                    updateBubbleVisualState(activeListening = isCaptureActive())
                    if (wakeWordEnabled) {
                        scheduleOfflineWakeResume(350L)
                    }
                }
            }
            ACTION_PAUSE_WAKE_FOR_APP -> {
                mainHandler.post {
                    wakeHandler.removeCallbacksAndMessages(null)
                    stopOfflineWakeStandby()
                    if (isCaptureActive() && !currentCaptureIsManualTap) {
                        captureToken++
                        state = BubbleVoiceState.IDLE
                        destroyOneShotCommandRecognizer()
                        setBubbleListeningGlow(false)
                        removePopup(stopAudio = false)
                    } else if (state == BubbleVoiceState.WAKE_LISTENING) {
                        state = BubbleVoiceState.IDLE
                    }
                    if (wakeWordEnabled && (MainActivity.isMainActivityForeground || HinataTaskNotifier.isAnyHinataScreenActive())) {
                        HinataVoicePrintEngine.setWakeEngineStatus("Paused (In Hinata App)", "")
                    }
                }
            }
            ACTION_RESUME_WAKE_AFTER_APP -> {
                mainHandler.post {
                    val floatingOn = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                        .getBoolean("floating_bubble_enabled", false)
                    if (wakeWordEnabled && floatingOn && !MainActivity.isMainActivityForeground && state == BubbleVoiceState.IDLE) {
                        scheduleOfflineWakeResume(350L)
                    }
                }
            }
            ACTION_SET_BUBBLE_VISIBLE -> {
                val show = intent.getBooleanExtra("visible", true)
                mainHandler.post {
                    val ed = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean("floating_bubble_enabled", show)
                    if (!show) ed.putBoolean("wake_word_enabled", false)
                    ed.apply()
                    if (show) {
                        showFloatingBubble()
                        scheduleGameBubbleDim()
                        updateBubbleVisualState(activeListening = isCaptureActive())
                    } else {
                        hardStopAllMicAndLoops(stopServiceToo = true)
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
        val keepAlive = prefsNow.getBoolean("floating_bubble_enabled", false) ||
            prefsNow.getBoolean("wake_word_enabled", false) ||
            intent?.action == ACTION_REMINDER_ALERT ||
            intent?.action == ACTION_MORNING_BRIEFING ||
            intent?.action == ACTION_SCAM_ALERT ||
            intent?.action == ACTION_CALL_ALERT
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
    private var speechRecognizer: SpeechRecognizer? = null
    private var commandRecognizer: SpeechRecognizer? = null
    private enum class BubbleVoiceState {
        IDLE,
        WAKE_LISTENING,
        TRANSITIONING,
        COMMAND_LISTENING,
        EXECUTING
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val wakeHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var state: BubbleVoiceState = BubbleVoiceState.IDLE
    private var wakeWordEnabled: Boolean = false
    private var wakeWordName: String = "Hinata"
    @Volatile
    private var isGateRunning: Boolean = false
    @Volatile
    private var isWakeSpeechChecking: Boolean = false
    private var voiceGateThread: Thread? = null
    private var standbyWakeTriggered: Boolean = false
    private var wakeInlineCommandBuffer: String = ""
    private var wakeLastFullTranscript: String = ""
    private var wakeSessionStartedAtMs: Long = 0L
    private var wakeMediaNoiseStreak: Int = 0
    @Volatile
    private var lastRecognizerDestroyedAtMs: Long = 0L
    @Volatile
    private var lastAudioRecordReleasedAtMs: Long = 0L
    @Volatile
    private var ourGateAudioSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE
    @Volatile
    private var lastClosedGateAudioSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE
    @Volatile
    private var lastGateClosedAtMs: Long = 0L
    @Volatile
    private var currentCaptureIsManualTap: Boolean = false
    @Volatile
    private var wasMediaPlayingBeforeCapture: Boolean = false
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var pendingSingleTapRunnable: Runnable? = null
    private var longPressBubbleRunnable: Runnable? = null
    private var oneShotRetryCount: Int = 0
    private var oneShotUseFallbackLocale: Boolean = false
    private var commandStartedAtMs: Long = 0L
    private var pendingCommandDispatchRunnable: Runnable? = null
    private var lastCommandPartial: String = ""
    private var captureToken: Int = 0
    private var activeSnapAnimator: ValueAnimator? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    @Volatile
    private var isServiceDestroyed: Boolean = false
    @Volatile
    private var hasPromotedMicFgs: Boolean = false
    private val ioExecutor = Executors.newFixedThreadPool(2)

    private fun isCaptureActive(): Boolean =
        state == BubbleVoiceState.TRANSITIONING || state == BubbleVoiceState.COMMAND_LISTENING

    private fun isCaptureOrExecuting(): Boolean =
        isCaptureActive() || state == BubbleVoiceState.EXECUTING

    private val wakeResumeRunnable = Runnable {
        if (state != BubbleVoiceState.WAKE_LISTENING) return@Runnable
        startOfflineWakeIfEligible()
    }
    private val wakeCheckLaunchRunnable = Runnable {
        if (state != BubbleVoiceState.WAKE_LISTENING) return@Runnable
        launchWakeSpeechSession()
    }
    private val wakePostTriggerSilenceRunnable = Runnable { finishWakeTriggeredCapture() }
    private val wakeSessionTimeoutRunnable = Runnable {
        if (state != BubbleVoiceState.WAKE_LISTENING) return@Runnable
        finishWakeUnmatchedOrTimeout()
    }
    private val externalMicPollRunnable = Runnable {
        if (isServiceDestroyed || !wakeWordEnabled || state != BubbleVoiceState.WAKE_LISTENING) return@Runnable
        if (isExternalAppUsingMic()) {
            scheduleExternalMicPoll()
        } else {
            scheduleOfflineWakeResume(350L)
        }
    }
    private val commandTimeoutRunnable = Runnable {
        if (state != BubbleVoiceState.COMMAND_LISTENING) return@Runnable
        val cmd = lastCommandPartial.trim()
        finishOneShotCommandCapture(cmd)
    }
    private val gameBubbleDimRunnable = Runnable {
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) {
            removePopup(stopAudio = false)
            bubbleView?.animate()?.alpha(0.42f)?.scaleX(0.86f)?.scaleY(0.86f)?.setDuration(240L)?.withLayer()?.start()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        isServiceRunning = true
        startForegroundNotification()
        voiceHelper = HinataVoiceHelper(this)
        memoryDb = HinataMemoryDb(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        miniPlayer = MiniPlayerOverlay(this, windowManager)
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        wakeWordEnabled = prefs.getBoolean("wake_word_enabled", false)
        wakeWordName = prefs.getString("wake_word_name", "Hinata")?.trim()?.ifEmpty { "Hinata" } ?: "Hinata"
        HinataAccessibilityService.onForegroundPackageChanged = { pkg ->
            mainHandler.post {
                if (!isServiceDestroyed) {
                    if (CommandParser.isGamePackage(pkg)) {
                        scheduleGameBubbleDim()
                    } else {
                        restoreBubbleFullOpacity()
                    }
                    if (wakeWordEnabled) {
                        val inHinata = pkg == packageName || MainActivity.isMainActivityForeground || HinataTaskNotifier.isAnyHinataScreenActive()
                        if (inHinata || CommandParser.isGamePackage(pkg) || AppLauncher.isPaymentOrBankingPackage(pkg)) {
                            wakeHandler.removeCallbacksAndMessages(null)
                            stopOfflineWakeStandby()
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
                                if (inHinata) "Paused (In Hinata App)" else "Paused (Game/Protected)",
                                ""
                            )
                        } else if (state == BubbleVoiceState.IDLE) {
                            scheduleOfflineWakeResume(350L)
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
                            wakeHandler.removeCallbacksAndMessages(null)
                            stopOfflineWakeStandby()
                            destroyOneShotCommandRecognizer()
                            state = BubbleVoiceState.IDLE
                            setBubbleListeningGlow(false)
                            if (wakeWordEnabled) {
                                HinataVoicePrintEngine.setWakeEngineStatus("Paused (Screen Locked)", "")
                            }
                        }
                        Intent.ACTION_USER_PRESENT -> mainHandler.post {
                            val prefsNow = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                            val bubbleOn = prefsNow.getBoolean("floating_bubble_enabled", false)
                            if (!isServiceDestroyed && wakeWordEnabled && bubbleOn && state == BubbleVoiceState.IDLE) {
                                scheduleOfflineWakeResume(650L)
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
        val showBubblePref = prefs.getBoolean("floating_bubble_enabled", false)
        if (showBubblePref) {
            showFloatingBubble()
            scheduleGameBubbleDim()
            updateBubbleVisualState(activeListening = false)
        }
        if (wakeWordEnabled) {
            registerAudioRecordingMonitor()
            scheduleOfflineWakeResume(700L)
        }
    }

    private fun restoreBubbleFullOpacity() {
        mainHandler.removeCallbacks(gameBubbleDimRunnable)
        bubbleView?.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)?.setDuration(150L)?.withLayer()?.start()
    }

    private fun scheduleGameBubbleDim() {
        mainHandler.removeCallbacks(gameBubbleDimRunnable)
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) {
            mainHandler.postDelayed(gameBubbleDimRunnable, 5000L)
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
        if (sessionId == ourGateAudioSessionId) return true
        if (sessionId == lastClosedGateAudioSessionId && (nowMs - lastGateClosedAtMs) < 1200L) return true
        if (sessionId == MainActivity.lastInAppAudioSessionId && (nowMs - MainActivity.lastHandoffFromMainAtMs) < 1200L) return true
        return false
    }

    private fun isInHandoffGrace(nowMs: Long): Boolean {
        return (nowMs - lastGateClosedAtMs) < 900L ||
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
            if (MainActivity.isMainActivityForeground || HinataTaskNotifier.isAnyHinataScreenActive()) {
                return false
            }
            val nowMs = SystemClock.elapsedRealtime()
            if (isCaptureOrExecuting() || isWakeSpeechChecking || isInHandoffGrace(nowMs)) {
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
        if (!isServiceDestroyed && wakeWordEnabled && state == BubbleVoiceState.WAKE_LISTENING && !MainActivity.isMainActivityForeground) {
            wakeHandler.postDelayed(externalMicPollRunnable, 1500L)
        }
    }

    private fun registerAudioRecordingMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || audioRecordingCallback != null) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<android.media.AudioRecordingConfiguration>?) {
                    if (isServiceDestroyed || !wakeWordEnabled || state != BubbleVoiceState.WAKE_LISTENING) return
                    if (MainActivity.isMainActivityForeground || HinataTaskNotifier.isAnyHinataScreenActive()) return
                    if (isWakeSpeechChecking || isCaptureOrExecuting()) return
                    val nowMs = SystemClock.elapsedRealtime()
                    val otherAppActive = !isInHandoffGrace(nowMs) && hasActiveExternalRecording(configs, nowMs)
                    if (otherAppActive) {
                        stopOfflineWakeStandby()
                        HinataVoicePrintEngine.setWakeEngineStatus("Paused (Other App Mic)", "")
                        scheduleExternalMicPoll()
                    } else if (!isGateRunning && !isWakeBlockedNow() && state == BubbleVoiceState.WAKE_LISTENING) {
                        wakeHandler.removeCallbacks(externalMicPollRunnable)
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
        when {
            activeListening -> {
                restoreBubbleFullOpacity()
                bg?.setColor(Color.parseColor("#E60D1E2E"))
                bg?.setStroke(dp(3), Color.parseColor("#22D3EE"))
                wrap?.animate()?.scaleX(1.10f)?.scaleY(1.10f)?.setDuration(150L)?.withLayer()?.start()
            }
            wakeWordEnabled -> {
                restoreBubbleFullOpacity()
                bg?.setColor(Color.parseColor("#E60A1F1C"))
                bg?.setStroke(dp(3), Color.parseColor("#10B981"))
                wrap?.animate()?.scaleX(1.02f)?.scaleY(1.02f)?.setDuration(160L)?.withLayer()?.start()
            }
            else -> {
                bg?.setColor(Color.parseColor("#E60F0A1E"))
                bg?.setStroke(dp(2), Color.parseColor("#A78BFA"))
                wrap?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(160L)?.withLayer()?.start()
            }
        }
    }

    private fun setBubbleListeningGlow(active: Boolean) {
        updateBubbleVisualState(activeListening = active)
    }

    private fun isWakeBlockedNow(): Boolean {
        if (isServiceDestroyed || !wakeWordEnabled || isCaptureOrExecuting()) return true
        if (MainActivity.isMainActivityForeground || HinataTaskNotifier.isAnyHinataScreenActive()) return true
        if (!isScreenInteractive()) return true
        if (isMicBusyWithCallOrGame()) return true
        val fg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (fg == packageName ||
            CommandParser.isGamePackage(fg) ||
            AppLauncher.isPaymentOrBankingPackage(fg) ||
            HinataMusicPlayer.isActiveGameInForeground(this)
        ) {
            return true
        }
        return false
    }

    private fun destroyWakeCheckRecognizer() {
        wakeHandler.removeCallbacks(wakeCheckLaunchRunnable)
        wakeHandler.removeCallbacks(wakePostTriggerSilenceRunnable)
        wakeHandler.removeCallbacks(wakeSessionTimeoutRunnable)
        isWakeSpeechChecking = false
        standbyWakeTriggered = false
        wakeInlineCommandBuffer = ""
        wakeLastFullTranscript = ""
        if (speechRecognizer != null) {
            try { speechRecognizer?.setRecognitionListener(null) } catch (_: Exception) {}
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            try { speechRecognizer?.destroy() } catch (_: Exception) {}
            speechRecognizer = null
            lastRecognizerDestroyedAtMs = SystemClock.elapsedRealtime()
        }
    }

    private fun stopAudioGate() {
        isGateRunning = false
        val t = voiceGateThread
        voiceGateThread = null
        if (t != null && t.isAlive && Thread.currentThread() !== t) {
            try { t.interrupt() } catch (_: Exception) {}
            try { t.join(240L) } catch (_: Exception) {}
        }
    }

    private fun destroyStandbyWakeRecognizer() {
        stopAudioGate()
        destroyWakeCheckRecognizer()
    }

    private fun setWakeWordMode(enable: Boolean, announce: Boolean = true) {
        wakeWordEnabled = enable
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        wakeWordName = prefs.getString("wake_word_name", "Hinata")?.trim()?.ifEmpty { "Hinata" } ?: "Hinata"
        prefs.edit().putBoolean("wake_word_enabled", enable).apply()
        updateBubbleVisualState(activeListening = isCaptureActive())
        if (enable) {
            wakeMediaNoiseStreak = 0
            registerAudioRecordingMonitor()
            startForegroundNotification()
            scheduleOfflineWakeResume(280L)
            if (announce) {
                showPopup("Hands-Free ON", "Quiet voice standby active: \"$wakeWordName\"", autoHide = true, hideDelayMs = 2800L)
                speakHindi("Ji Sir! Hands-free mode chalu hai. Bas $wakeWordName bolein.")
            }
        } else {
            hardStopAllMicAndLoops(stopServiceToo = false)
            startForegroundNotification()
            if (announce) {
                showPopup("Hands-Free OFF", "Mic band hai — Bubble tap karke command dein.", autoHide = true, hideDelayMs = 2600L)
                speakHindi("Hands-free mode band kar diya Sir.")
            }
            val keepForBubble = prefs.getBoolean("floating_bubble_enabled", bubbleView != null)
            if (!keepForBubble && bubbleView == null) {
                hardStopAllMicAndLoops(stopServiceToo = true)
            }
        }
    }

    private fun scheduleOfflineWakeResume(delayMs: Long = 550L) {
        wakeHandler.removeCallbacks(wakeResumeRunnable)
        if (isServiceDestroyed || !wakeWordEnabled || isCaptureOrExecuting()) return
        state = BubbleVoiceState.WAKE_LISTENING
        wakeHandler.postDelayed(wakeResumeRunnable, delayMs)
    }

    private fun stopOfflineWakeStandby() {
        wakeHandler.removeCallbacks(wakeResumeRunnable)
        wakeHandler.removeCallbacks(externalMicPollRunnable)
        destroyStandbyWakeRecognizer()
        if (!wakeWordEnabled) {
            HinataVoicePrintEngine.updateLiveMicStats(level = 0, engineState = "OFF")
        } else {
            HinataVoicePrintEngine.updateLiveMicStats(level = 0)
        }
    }

    private fun hardStopAllMicAndLoops(stopServiceToo: Boolean = false) {
        wakeWordEnabled = false
        captureToken++
        state = BubbleVoiceState.IDLE
        isGateRunning = false
        isWakeSpeechChecking = false
        standbyWakeTriggered = false
        lastCommandPartial = ""

        wakeHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        pendingCommandDispatchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCommandDispatchRunnable = null
        pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
        longPressBubbleRunnable?.let { mainHandler.removeCallbacks(it) }
        longPressBubbleRunnable = null

        unregisterAudioRecordingMonitor()
        destroyStandbyWakeRecognizer()
        destroyOneShotCommandRecognizer()
        stopSpeaking()
        HinataVoicePrintEngine.updateLiveMicStats(level = 0, heardText = "", engineState = "OFF")
        updateBubbleVisualState(activeListening = false)

        if (stopServiceToo) {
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
        if (state != BubbleVoiceState.WAKE_LISTENING) return
        if (isWakeBlockedNow()) {
            destroyStandbyWakeRecognizer()
            val fg = HinataAccessibilityService.getCurrentForegroundPackage()
            val inHinata = fg == packageName || HinataTaskNotifier.isAnyHinataScreenActive()
            val statusTxt = when {
                !wakeWordEnabled -> "OFF"
                inHinata -> "Paused (In Hinata App)"
                !isScreenInteractive() -> "Paused (Screen OFF)"
                else -> "Paused (Game/Call)"
            }
            HinataVoicePrintEngine.setWakeEngineStatus(statusTxt, "")
            if (!isServiceDestroyed && wakeWordEnabled && state == BubbleVoiceState.WAKE_LISTENING && isScreenInteractive()) {
                if (!inHinata && !CommandParser.isGamePackage(fg) && !AppLauncher.isPaymentOrBankingPackage(fg)) {
                    scheduleOfflineWakeResume(2200L)
                }
            }
            return
        }
        if (voiceHelper?.isSpeaking() == true) {
            scheduleOfflineWakeResume(450L)
            return
        }
        if (isGateRunning || isWakeSpeechChecking) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            HinataVoicePrintEngine.setWakeEngineStatus("Permission Needed", "Microphone permission allow karein")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            HinataVoicePrintEngine.setWakeEngineStatus("Unavailable", "Device Speech Recognition ON karein")
            return
        }
        ensureMicrophoneForegroundService()

        // Ensure previous SpeechRecognizer binder teardown has completely settled before opening AudioRecord.
        val sinceSrDestroy = SystemClock.elapsedRealtime() - lastRecognizerDestroyedAtMs
        if (sinceSrDestroy < 180L) {
            scheduleOfflineWakeResume((180L - sinceSrDestroy).coerceAtLeast(50L))
            return
        }

        startAudioGateStandby()
    }

    private fun createQuietGateAudioRecord(sampleRate: Int, bufBytes: Int): AudioRecord? {
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (src in sources) {
            try {
                val ar = AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (ar.state == AudioRecord.STATE_INITIALIZED) {
                    return ar
                }
                try { ar.release() } catch (_: Exception) {}
            } catch (_: Exception) {}
        }
        return null
    }

    private fun startAudioGateStandby() {
        if (isServiceDestroyed || isGateRunning || isWakeSpeechChecking || state != BubbleVoiceState.WAKE_LISTENING || isWakeBlockedNow()) return
        isGateRunning = true

        val thread = Thread {
            val sampleRate = 16000
            val frameSamples = 480 // 30ms chunk
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(frameSamples * 4)
            val bufBytes = max(minBuf, frameSamples * 4 * 4)

            val ar = createQuietGateAudioRecord(sampleRate, bufBytes)
            if (ar == null) {
                isGateRunning = false
                HinataVoicePrintEngine.setWakeEngineStatus("Error", "Mic open nahi ho saka (busy ya restricted)")
                mainHandler.post {
                    if (state != BubbleVoiceState.WAKE_LISTENING) return@post
                    if (!isServiceDestroyed && wakeWordEnabled && !isWakeBlockedNow()) {
                        scheduleOfflineWakeResume(2200L)
                    }
                }
                return@Thread
            }

            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            ourGateAudioSessionId = ar.audioSessionId
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(ar.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Exception) {}
            try {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(ar.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Exception) {}

            var triggeredSpeechOnset = false
            var zeroBlockError = false
            var externalMicConflict = false
            try {
                ar.startRecording()
                if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("AudioRecord state ${ar.recordingState}")
                }
                HinataVoicePrintEngine.setWakeEngineStatus("Standby (Quiet)", "")

                val pcm = ShortArray(frameSamples)
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                var ambientRms = 180f
                var onsetFrames = 0
                var zeroFrames = 0
                var frameCount = 0
                var musicActive = am?.isMusicActive == true

                while (isGateRunning && !isServiceDestroyed && wakeWordEnabled && !Thread.currentThread().isInterrupted) {
                    val n = ar.read(pcm, 0, frameSamples)
                    if (n <= 0) {
                        if (n < 0) break
                        continue
                    }
                    frameCount++
                    if (frameCount % 15 == 0) {
                        musicActive = try { am?.isMusicActive == true } catch (_: Exception) { false }
                        if (isExternalAppUsingMic()) {
                            externalMicConflict = true
                            break
                        }
                    }

                    var sumSq = 0.0
                    var peak = 0
                    var zeroCrossings = 0
                    var prev = pcm[0].toInt()
                    for (i in 0 until n) {
                        val s = pcm[i].toInt()
                        val a = if (s < 0) -s else s
                        if (a > peak) peak = a
                        sumSq += s.toDouble() * s.toDouble()
                        if ((s >= 0 && prev < 0) || (s < 0 && prev >= 0)) zeroCrossings++
                        prev = s
                    }

                    if (peak == 0) {
                        zeroFrames++
                        if (zeroFrames >= 55) {
                            // Android 14/15 silenced background microphone input cleanly; stop instead of spinning.
                            zeroBlockError = true
                            break
                        }
                        continue
                    } else {
                        zeroFrames = 0
                    }

                    val rms = sqrt(sumSq / n).toFloat()
                    val zcr = zeroCrossings.toFloat() / n.toFloat()

                    val quietFloorMul = if (musicActive) 3.2f else 2.5f
                    val baseFloor = if (musicActive) 560f else 380f
                    val triggerThreshold = max(baseFloor, ambientRms * quietFloorMul)

                    if (rms < ambientRms * 2.1f) {
                        ambientRms = (ambientRms * 0.96f + rms * 0.04f).coerceIn(60f, 900f)
                    }

                    if (frameCount % 5 == 0) {
                        val pct = ((rms / 2800f) * 100f).toInt().coerceIn(0, 100)
                        HinataVoicePrintEngine.updateLiveMicStats(level = pct, engineState = "Standby (Quiet)")
                    }

                    val voiceLike = rms >= triggerThreshold && zcr in 0.015f..0.48f
                    if (voiceLike) {
                        onsetFrames++
                        if (onsetFrames >= 3) {
                            triggeredSpeechOnset = true
                            break
                        }
                    } else {
                        onsetFrames = (onsetFrames - 1).coerceAtLeast(0)
                    }
                }
            } catch (ex: Exception) {
                HinataVoicePrintEngine.setWakeEngineStatus("Retrying", ex.message ?: "Voice gate error")
            } finally {
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try {
                    if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        ar.stop()
                    }
                } catch (_: Exception) {}
                try { ar.release() } catch (_: Exception) {}
                val releasedSess = ourGateAudioSessionId
                ourGateAudioSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
                if (releasedSess != AudioManager.AUDIO_SESSION_ID_GENERATE) {
                    lastClosedGateAudioSessionId = releasedSess
                    lastGateClosedAtMs = SystemClock.elapsedRealtime()
                }
                lastAudioRecordReleasedAtMs = SystemClock.elapsedRealtime()
                isGateRunning = false
                if (voiceGateThread === Thread.currentThread()) {
                    voiceGateThread = null
                }
            }

            if (externalMicConflict) {
                HinataVoicePrintEngine.setWakeEngineStatus("Paused (Other App Mic)", "")
                mainHandler.post {
                    if (state != BubbleVoiceState.WAKE_LISTENING) return@post
                    scheduleExternalMicPoll()
                }
                return@Thread
            }

            if (zeroBlockError) {
                HinataVoicePrintEngine.setWakeEngineStatus(
                    "Paused (OS Mic Block)",
                    "Android ne background mic block kiya — Bubble OFF karke fir ON karein"
                )
                mainHandler.post {
                    if (state == BubbleVoiceState.WAKE_LISTENING) state = BubbleVoiceState.IDLE
                }
                return@Thread
            }

            if (triggeredSpeechOnset && !isServiceDestroyed && wakeWordEnabled && state == BubbleVoiceState.WAKE_LISTENING && !isWakeBlockedNow()) {
                mainHandler.post {
                    if (state != BubbleVoiceState.WAKE_LISTENING) return@post
                    if (!isServiceDestroyed && wakeWordEnabled && !isWakeBlockedNow() && !isWakeSpeechChecking) {
                        wakeHandler.removeCallbacks(wakeCheckLaunchRunnable)
                        val halSettleMs = (95L - (SystemClock.elapsedRealtime() - lastAudioRecordReleasedAtMs)).coerceIn(30L, 110L)
                        wakeHandler.postDelayed(wakeCheckLaunchRunnable, halSettleMs)
                    }
                }
            }
        }.apply {
            name = "Hinata-VoiceGate"
            isDaemon = true
        }
        voiceGateThread = thread
        thread.start()
    }

    private fun launchWakeSpeechSession(useFallbackLocale: Boolean = false) {
        if (isServiceDestroyed || !wakeWordEnabled || state != BubbleVoiceState.WAKE_LISTENING || isWakeBlockedNow()) {
            return
        }
        val srGap = SystemClock.elapsedRealtime() - lastRecognizerDestroyedAtMs
        if (srGap < 220L) {
            wakeHandler.removeCallbacks(wakeCheckLaunchRunnable)
            wakeHandler.postDelayed({
                if (state != BubbleVoiceState.WAKE_LISTENING) return@postDelayed
                launchWakeSpeechSession(useFallbackLocale)
            }, (220L - srGap).coerceAtLeast(40L))
            return
        }
        stopAudioGate()
        destroyWakeCheckRecognizer()

        try {
            val amSnapshot = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            wasMediaPlayingBeforeCapture = try { amSnapshot?.isMusicActive == true } catch (_: Exception) { false }
            val sr = SpeechRecognizer.createSpeechRecognizer(applicationContext)
            speechRecognizer = sr
            isWakeSpeechChecking = true
            standbyWakeTriggered = false
            wakeInlineCommandBuffer = ""
            wakeLastFullTranscript = ""
            wakeSessionStartedAtMs = SystemClock.elapsedRealtime()
            HinataVoicePrintEngine.setWakeEngineStatus("Listening", "")

            fun resolveTrailingCommand(
                candidates: List<String>,
                fallbackText: String
            ): Pair<String, HinataOfflineWakeEngine.WakeMatchResult>? {
                var firstMatch: Pair<String, HinataOfflineWakeEngine.WakeMatchResult>? = null
                for (c in candidates.take(5)) {
                    val m = HinataOfflineWakeEngine.extractWakeMatch(c, wakeWordName)
                    if (m.matched) {
                        if (m.inlineCommand.isNotBlank()) return c to m
                        if (firstMatch == null) firstMatch = c to m
                    }
                }
                if (firstMatch != null) return firstMatch
                if (standbyWakeTriggered && fallbackText.isNotBlank()) {
                    val recheck = HinataOfflineWakeEngine.extractWakeMatch(fallbackText, wakeWordName)
                    if (recheck.matched) return fallbackText to recheck
                }
                return null
            }

            fun onWakeMatchedInStream(candidate: String, m: HinataOfflineWakeEngine.WakeMatchResult, isFinal: Boolean) {
                val firstTrigger = !standbyWakeTriggered
                standbyWakeTriggered = true
                wakeMediaNoiseStreak = 0
                wakeLastFullTranscript = candidate
                val trailing = m.inlineCommand.trim()
                if (trailing.isNotEmpty()) {
                    wakeInlineCommandBuffer = trailing
                }

                if (firstTrigger) {
                    // Instant lock into TRANSITIONING and purge ALL pending wake restart/timeout callbacks
                    state = BubbleVoiceState.TRANSITIONING
                    wakeHandler.removeCallbacksAndMessages(null)
                    performBubbleHaptic()
                    restoreBubbleFullOpacity()
                    setBubbleListeningGlow(true)
                    HinataVoicePrintEngine.recordWakeTest(
                        heard = candidate,
                        score = -1f,
                        voiceMatchUsed = false,
                        passed = true
                    )
                    showListeningPillNearBubble(
                        if (wakeInlineCommandBuffer.isNotEmpty()) "🎤 $wakeInlineCommandBuffer" else "🎤 Sun rahi hoon..."
                    )
                } else if (wakeInlineCommandBuffer.isNotEmpty()) {
                    showListeningPillNearBubble("🎤 $wakeInlineCommandBuffer")
                }

                wakeHandler.removeCallbacks(wakeSessionTimeoutRunnable)
                wakeHandler.removeCallbacks(wakePostTriggerSilenceRunnable)
                if (isFinal) {
                    finishWakeTriggeredCapture()
                } else {
                    // Wait ~900ms of silence in the SAME session for smooth 1-shot trailing words (zero 2nd beep)
                    wakeHandler.postDelayed(wakePostTriggerSilenceRunnable, 900L)
                }
            }

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (state != BubbleVoiceState.WAKE_LISTENING || speechRecognizer !== sr) return
                    wakeHandler.removeCallbacks(wakeSessionTimeoutRunnable)
                    wakeHandler.postDelayed(wakeSessionTimeoutRunnable, 5500L)
                }

                override fun onBeginningOfSpeech() {
                    if (state != BubbleVoiceState.WAKE_LISTENING || speechRecognizer !== sr) return
                    wakeHandler.removeCallbacks(wakeSessionTimeoutRunnable)
                    wakeHandler.postDelayed(wakeSessionTimeoutRunnable, 5200L)
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val lvl = (((rmsdB + 2f) / 12f) * 100f).toInt().coerceIn(0, 100)
                    HinataVoicePrintEngine.updateLiveMicStats(level = lvl, engineState = "Listening")
                }

                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onPartialResults(partialResults: Bundle?) {
                    if (isServiceDestroyed || !wakeWordEnabled || speechRecognizer !== sr) return
                    if (state != BubbleVoiceState.WAKE_LISTENING && state != BubbleVoiceState.TRANSITIONING) return
                    val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val firstTxt = list.firstOrNull()?.trim().orEmpty()
                    if (firstTxt.isNotEmpty()) {
                        wakeLastFullTranscript = firstTxt
                        HinataVoicePrintEngine.updateLiveMicStats(level = 46, heardText = firstTxt, engineState = "Listening")
                    }
                    val matchPair = resolveTrailingCommand(list, firstTxt)
                    if (matchPair != null) {
                        onWakeMatchedInStream(matchPair.first.ifEmpty { firstTxt }, matchPair.second, isFinal = false)
                    } else if (standbyWakeTriggered && firstTxt.length > wakeInlineCommandBuffer.length) {
                        val cleaned = HinataOfflineWakeEngine.stripLeadingWakeWord(firstTxt, wakeWordName).trim()
                        if (cleaned.isNotEmpty()) {
                            wakeInlineCommandBuffer = cleaned
                            showListeningPillNearBubble("🎤 $cleaned")
                            wakeHandler.removeCallbacks(wakePostTriggerSilenceRunnable)
                            wakeHandler.postDelayed(wakePostTriggerSilenceRunnable, 900L)
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (isServiceDestroyed || !wakeWordEnabled || speechRecognizer !== sr) return
                    if (state != BubbleVoiceState.WAKE_LISTENING && state != BubbleVoiceState.TRANSITIONING) return
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val firstTxt = list.firstOrNull()?.trim().orEmpty()
                    if (firstTxt.isNotEmpty()) {
                        wakeLastFullTranscript = firstTxt
                    }
                    val matchPair = resolveTrailingCommand(list, firstTxt)
                    if (matchPair != null) {
                        onWakeMatchedInStream(matchPair.first.ifEmpty { matchPair.second.wakePhrase }, matchPair.second, isFinal = true)
                    } else if (standbyWakeTriggered) {
                        if (firstTxt.isNotEmpty() && wakeInlineCommandBuffer.isEmpty()) {
                            wakeInlineCommandBuffer = HinataOfflineWakeEngine.stripLeadingWakeWord(firstTxt, wakeWordName).trim()
                        }
                        finishWakeTriggeredCapture()
                    } else {
                        finishWakeUnmatchedOrTimeout()
                    }
                }

                override fun onError(error: Int) {
                    if (isServiceDestroyed || !wakeWordEnabled || speechRecognizer !== sr) return
                    if (state != BubbleVoiceState.WAKE_LISTENING && state != BubbleVoiceState.TRANSITIONING) return
                    if (standbyWakeTriggered) {
                        finishWakeTriggeredCapture()
                        return
                    }
                    destroyWakeCheckRecognizer()
                    if (state != BubbleVoiceState.WAKE_LISTENING) return
                    if (!useFallbackLocale &&
                        (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
                    ) {
                        wakeHandler.postDelayed({
                            if (state != BubbleVoiceState.WAKE_LISTENING) return@postDelayed
                            launchWakeSpeechSession(useFallbackLocale = true)
                        }, 240L)
                        return
                    }
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            state = BubbleVoiceState.IDLE
                            HinataBlackBoxLogger.record(this@BubbleService, "WAKE_SPEECH", "SR_ERR_$error", "Mic permission denied in bubble wake")
                            HinataVoicePrintEngine.setWakeEngineStatus("Permission Needed", "Microphone permission allow karein")
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_CLIENT,
                        SpeechRecognizer.ERROR_AUDIO -> {
                            HinataBlackBoxLogger.record(this@BubbleService, "WAKE_SPEECH", "SR_ERR_$error", "Bubble wake SpeechRecognizer error")
                            HinataVoicePrintEngine.setWakeEngineStatus("Standby (Quiet)", "")
                            scheduleOfflineWakeResume(1500L)
                        }
                        else -> {
                            finishWakeUnmatchedOrTimeout()
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val localeTag = if (useFallbackLocale) "en-IN" else "hi-IN"
            val wakeIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2600L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1900L)
            }
            wakeHandler.postDelayed(wakeSessionTimeoutRunnable, 5500L)
            sr.startListening(wakeIntent)
        } catch (ex: Exception) {
            destroyWakeCheckRecognizer()
            HinataVoicePrintEngine.setWakeEngineStatus("Retrying", ex.message ?: "Speech init retry")
            if (!isServiceDestroyed && wakeWordEnabled && state == BubbleVoiceState.WAKE_LISTENING) {
                scheduleOfflineWakeResume(1600L)
            }
        }
    }

    private fun finishWakeTriggeredCapture() {
        val wasTriggered = standbyWakeTriggered
        val inlineCmd = wakeInlineCommandBuffer.trim()
        val fullTxt = wakeLastFullTranscript.trim()
        wakeHandler.removeCallbacksAndMessages(null)
        destroyWakeCheckRecognizer()
        if (isServiceDestroyed || !wasTriggered) {
            state = BubbleVoiceState.IDLE
            setBubbleListeningGlow(false)
            return
        }
        val cleanCmd = if (inlineCmd.isNotEmpty()) {
            inlineCmd
        } else {
            HinataOfflineWakeEngine.extractWakeMatch(fullTxt, wakeWordName).inlineCommand.trim()
        }
        if (cleanCmd.isNotEmpty()) {
            val inlineParsed = CommandParser.parse(cleanCmd, hasApiKey = false, inGame = false)
            val words = cleanCmd.split(Regex("\\s+")).count { it.isNotBlank() }
            if (inlineParsed !is ParsedCommand.NeedsAiRouter || words >= 2) {
                state = BubbleVoiceState.EXECUTING
                removePopup(stopAudio = false)
                handleUniversalBubbleCommand(cleanCmd)
                state = BubbleVoiceState.IDLE
                mainHandler.postDelayed({
                    if (!isServiceDestroyed && !isCaptureOrExecuting()) {
                        setBubbleListeningGlow(false)
                    }
                }, 650L)
                scheduleGameBubbleDim()
                scheduleOfflineWakeResume(if (voiceHelper?.isSpeaking() == true) 1200L else 600L)
                return
            }
        }
        // 2-step wake ("LD" only): completely destroy wake recognizer, stay silent (no overlapping TTS), wait clean 400ms settle.
        if (MainActivity.isMainActivityForeground || HinataTaskNotifier.isAnyHinataScreenActive()) {
            state = BubbleVoiceState.IDLE
            setBubbleListeningGlow(false)
            removePopup(stopAudio = false)
            return
        }
        startInServiceVoiceCapture(fromWakeFollowUp = true)
    }

    private fun finishWakeUnmatchedOrTimeout() {
        destroyWakeCheckRecognizer()
        if (state != BubbleVoiceState.WAKE_LISTENING) return
        setBubbleListeningGlow(false)
        if (isServiceDestroyed || !wakeWordEnabled) return
        val am = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        val musicPlaying = try { am?.isMusicActive == true } catch (_: Exception) { false }
        val cooldownMs = if (musicPlaying) {
            wakeMediaNoiseStreak = (wakeMediaNoiseStreak + 1).coerceAtMost(4)
            (1600L + wakeMediaNoiseStreak * 750L).coerceAtMost(4500L)
        } else {
            wakeMediaNoiseStreak = 0
            650L
        }
        scheduleOfflineWakeResume(cooldownMs)
    }

    private fun performBubbleHaptic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(40L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createOneShot(40L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(40L)
                }
            }
        } catch (_: Exception) {}
    }

    private fun ensureMicrophoneForegroundService() {
        if (!hasPromotedMicFgs && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (hasMic) {
                startForegroundNotification()
            }
        }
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
    }

    private fun startInServiceVoiceCapture(fromWakeFollowUp: Boolean = false) {
        if (isServiceDestroyed) return
        val isManualTap = !fromWakeFollowUp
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
        val wasSpeaking = voiceHelper?.isSpeaking() == true
        state = BubbleVoiceState.TRANSITIONING
        val myToken = ++captureToken
        wakeHandler.removeCallbacksAndMessages(null)
        restoreBubbleFullOpacity()
        stopSpeaking()
        stopOfflineWakeStandby()
        destroyOneShotCommandRecognizer()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (tappedInsideHinata) MainActivity.notifyBubbleManualCaptureFinished()
            state = BubbleVoiceState.IDLE
            setBubbleListeningGlow(false)
            showPopup("Mic Permission", "Settings mein Hinata AI ko Mic permission allow karein.", autoHide = true, hideDelayMs = 3200L)
            speakHindi("Sir, mic permission allow kar dijiye.")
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

        if (!fromWakeFollowUp) {
            val amSnap = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
            wasMediaPlayingBeforeCapture = try { amSnap?.isMusicActive == true } catch (_: Exception) { false }
        }
        currentCaptureIsManualTap = isManualTap
        lastCommandPartial = ""
        oneShotRetryCount = 0
        oneShotUseFallbackLocale = false
        setBubbleListeningGlow(true)
        showListeningPillNearBubble("🎤 Sun rahi hoon...")

        val now = SystemClock.elapsedRealtime()
        val audioSettle = (100L - (now - lastAudioRecordReleasedAtMs)).coerceAtLeast(0L)
        val srMinGap = if (fromWakeFollowUp) 400L else 220L
        val srSettle = (srMinGap - (now - lastRecognizerDestroyedAtMs)).coerceAtLeast(0L)
        val ttsSettle = if (wasSpeaking) 140L else 0L
        val handoffSettle = if (tappedInsideHinata) 220L else 0L
        val settleDelay = max(max(audioSettle, handoffSettle), max(srSettle, ttsSettle)).coerceIn(0L, 480L)

        val starter = Runnable {
            pendingCommandDispatchRunnable = null
            if (!isServiceDestroyed && state == BubbleVoiceState.TRANSITIONING && captureToken == myToken) {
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
        if (state != BubbleVoiceState.TRANSITIONING && state != BubbleVoiceState.COMMAND_LISTENING) return
        destroyStandbyWakeRecognizer()
        destroyOneShotCommandRecognizer()
        state = BubbleVoiceState.COMMAND_LISTENING
        commandStartedAtMs = SystemClock.elapsedRealtime()

        try {
            val cr = SpeechRecognizer.createSpeechRecognizer(applicationContext)
            commandRecognizer = cr
            cr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (state != BubbleVoiceState.COMMAND_LISTENING || commandRecognizer !== cr || captureToken != token) return
                    mainHandler.removeCallbacks(commandTimeoutRunnable)
                    mainHandler.postDelayed(commandTimeoutRunnable, 10500L)
                }
                override fun onBeginningOfSpeech() {
                    if (state != BubbleVoiceState.COMMAND_LISTENING || commandRecognizer !== cr || captureToken != token) return
                    mainHandler.removeCallbacks(commandTimeoutRunnable)
                    mainHandler.postDelayed(commandTimeoutRunnable, 9500L)
                }
                override fun onRmsChanged(rmsdB: Float) {
                    val lvl = (((rmsdB + 2f) / 12f) * 100f).toInt().coerceIn(0, 100)
                    HinataVoicePrintEngine.updateLiveMicStats(level = lvl)
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    if (state != BubbleVoiceState.COMMAND_LISTENING || commandRecognizer !== cr || captureToken != token) return
                    val partial = lastCommandPartial.trim()
                    if (partial.isNotBlank()) {
                        finishOneShotCommandCapture(partial)
                        return
                    }
                    val elapsed = SystemClock.elapsedRealtime() - commandStartedAtMs
                    HinataBlackBoxLogger.record(
                        this@BubbleService,
                        "BUBBLE_CMD",
                        "CMD_SR_ERR_$error",
                        "Bubble command capture failed (elapsed=${elapsed}ms, attempt=$oneShotRetryCount)"
                    )
                    val isLocaleErr = error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                    val isTransientErr = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_SERVER ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                        (error == SpeechRecognizer.ERROR_NO_MATCH && elapsed < 1200L)

                    if ((isLocaleErr || isTransientErr) && oneShotRetryCount < 2) {
                        oneShotRetryCount++
                        if (isLocaleErr) oneShotUseFallbackLocale = !oneShotUseFallbackLocale
                        destroyOneShotCommandRecognizer()
                        val retryTask = Runnable {
                            pendingCommandDispatchRunnable = null
                            if (!isServiceDestroyed && state == BubbleVoiceState.COMMAND_LISTENING && captureToken == token) {
                                launchOneShotRecognizerAttempt(token)
                            }
                        }
                        pendingCommandDispatchRunnable = retryTask
                        mainHandler.postDelayed(retryTask, 280L)
                        return
                    }

                    val manualTapAtErr = currentCaptureIsManualTap
                    finishOneShotCommandCapture("")
                    if (manualTapAtErr) {
                        val errHint = when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission allow karein"
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network ya Offline Speech pack check karein"
                            else -> "Kuch sunai nahi diya — fir tap karein"
                        }
                        showListeningPillNearBubble(errHint)
                        schedulePopupAutoHide(2100L)
                    }
                }
                override fun onResults(results: Bundle?) {
                    if (state != BubbleVoiceState.COMMAND_LISTENING || commandRecognizer !== cr || captureToken != token) return
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                        .ifEmpty { lastCommandPartial.trim() }
                    finishOneShotCommandCapture(spoken)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    if (state != BubbleVoiceState.COMMAND_LISTENING || commandRecognizer !== cr || captureToken != token) return
                    val txt = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        lastCommandPartial = txt
                        HinataVoicePrintEngine.updateLiveMicStats(level = 45, heardText = txt)
                        showListeningPillNearBubble("🎤 $txt")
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
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 5000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            }
            mainHandler.postDelayed(commandTimeoutRunnable, 10500L)
            cr.startListening(cmdIntent)
        } catch (ex: Exception) {
            HinataBlackBoxLogger.record(
                this@BubbleService,
                "BUBBLE_CMD",
                "CMD_INIT_EX",
                ex.message ?: "Command SpeechRecognizer init failed"
            )
            if (oneShotRetryCount < 2) {
                oneShotRetryCount++
                destroyOneShotCommandRecognizer()
                val retryTask = Runnable {
                    pendingCommandDispatchRunnable = null
                    if (!isServiceDestroyed && state == BubbleVoiceState.COMMAND_LISTENING && captureToken == token) {
                        launchOneShotRecognizerAttempt(token)
                    }
                }
                pendingCommandDispatchRunnable = retryTask
                mainHandler.postDelayed(retryTask, 280L)
                return
            }
            val manualTapAtCatch = currentCaptureIsManualTap
            destroyOneShotCommandRecognizer()
            finishOneShotCommandCapture("")
            if (manualTapAtCatch) {
                showListeningPillNearBubble("Mic busy tha — fir tap karein")
                schedulePopupAutoHide(1900L)
            }
        }
    }

    private fun finishOneShotCommandCapture(spokenCommand: String) {
        if (state != BubbleVoiceState.COMMAND_LISTENING && state != BubbleVoiceState.TRANSITIONING) return
        val wasManualTap = currentCaptureIsManualTap
        val cleanCmd = spokenCommand.trim().ifEmpty { lastCommandPartial.trim() }
        currentCaptureIsManualTap = false
        lastCommandPartial = ""
        captureToken++
        state = if (cleanCmd.isNotBlank()) BubbleVoiceState.EXECUTING else BubbleVoiceState.IDLE
        destroyOneShotCommandRecognizer()
        setBubbleListeningGlow(false)
        removePopup(stopAudio = false)

        if (cleanCmd.isNotBlank()) {
            handleUniversalBubbleCommand(cleanCmd)
        }
        state = BubbleVoiceState.IDLE
        if (wasManualTap) {
            MainActivity.notifyBubbleManualCaptureFinished()
        }
        scheduleGameBubbleDim()
        if (!MainActivity.isMainActivityForeground && !HinataTaskNotifier.isAnyHinataScreenActive()) {
            scheduleOfflineWakeResume(if (voiceHelper?.isSpeaking() == true) 1200L else 450L)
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
            if (speakStep) speakHindi("Ji Sir, apne home page par wapas aa gayi.")
        } catch (_: Exception) {
            showPopup("Hinata AI", "${prefix}Home page open nahi ho saka.", autoHide = true)
        }
    }

    private fun speakHindi(text: String) {
        voiceHelper?.speak(text)
    }

    private fun stopSpeaking() {
        voiceHelper?.stop()
    }

    private fun startForegroundNotification() {
        val channelId = "hinata_bubble_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Hinata Bubble", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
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
            .setContentTitle("Hinata AI")
            .setContentText(notifDesc)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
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
                startForeground(
                    1001,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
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
            setPadding(dp(2), dp(2), dp(2), dp(2))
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
            captureToken++
            lastCommandPartial = ""
            state = BubbleVoiceState.IDLE
            wakeHandler.removeCallbacksAndMessages(null)
            destroyWakeCheckRecognizer()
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
        showPopup("Hinata AI", waitMsg, autoHide = true, hideDelayMs = 5000L)

        ioExecutor.execute {
            val summary = callGeminiSummary(apiKey, screenTxt, isOwner, customCommand)
            mainHandler.post {
                if (isServiceDestroyed) return@post
                val title = if (customCommand.isNotBlank()) "Hinata • Focused Read" else "Hinata • Screen Summary"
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
            showPopup("👁️ Camera Vision", "Camera khol rahi hoon...", autoHide = true, hideDelayMs = 2400L)
            speakHindi("Ji Sir! Camera khol rahi hoon, object dikhaiye.")
        } catch (_: Exception) {
            showPopup("Hinata Camera", "Camera nahi khul saka.", autoHide = true)
        }
    }

    private fun notifyDone(resultSummary: String) {
        if (lastSpokenCommand.isNotBlank() && resultSummary.isNotBlank()) {
            HinataTaskNotifier.notifyTaskCompleted(this, lastSpokenCommand, resultSummary)
        }
    }

    private fun presentLaunchOutcome(outcome: LaunchOutcome, hideDelayMs: Long = 2800L, verify: Boolean = false) {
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
            if (speakStep) speakHindi("Ji Sir! Aaj ka din note save kar liya hai.")
            return
        }
        db.saveTodayJournalAsync { journal ->
            if (isServiceDestroyed) return@saveTodayJournalAsync
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Hinata Daily Note", journal))
            } catch (_: Exception) {}
            val msg = "${prefix}Aaj ka din note save ho gaya (clipboard ready)."
            showPopup("📝 Daily Note Saved", msg, autoHide = true, hideDelayMs = 3600L)
            notifyDone(msg)
            if (speakStep) speakHindi("Ji Sir! Aaj ki baatein aur din ka note background mein save kar liya hai.")
        }
    }

    private fun fetchWeatherAndMoodAsync(wantsWeather: Boolean, wantsMood: Boolean, prefix: String, speakStep: Boolean) {
        val db = memoryDb
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val city = prefs.getString("user_city", "Dhaka,Bihar")?.trim().orEmpty().ifEmpty { "Dhaka,Bihar" }
        if (wantsWeather) {
            showPopup("🌤️ Hinata Weather", "${prefix}Mausam check kar rahi hoon...", autoHide = true, hideDelayMs = 3500L)
        }
        ioExecutor.execute {
            val moodLine = if (wantsMood) db?.analyzeRecentMood().orEmpty() else ""
            if (!wantsWeather) {
                val reply = prefix + moodLine.ifEmpty { "Aaj aapka mood kaafi achha lag raha hai!" }
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    showPopup("💜 Hinata Mood", reply, autoHide = true, hideDelayMs = 4500L)
                    if (speakStep) speakHindi(reply)
                }
                return@execute
            }
            var weatherPart = "Mausam data abhi nahi mila."
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://wttr.in/" + Uri.encode(city) + "?format=j1")
                val activeConn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "HinataAI/30.0")
                    connectTimeout = 5000
                    readTimeout = 6000
                }
                conn = activeConn
                if (activeConn.responseCode in 200..299) {
                    val body: String = activeConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val cur = JSONObject(body).optJSONArray("current_condition")?.optJSONObject(0)
                    if (cur != null) {
                        val tempC = cur.optString("temp_C", "").trim()
                        val desc = cur.optJSONArray("weatherDesc")?.optJSONObject(0)?.optString("value", "")?.trim().orEmpty()
                        if (tempC.isNotEmpty()) {
                            weatherPart = "$city: ${tempC}°C${if (desc.isNotEmpty()) " ($desc)" else ""}."
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            val combined = listOf(weatherPart, moodLine).filter { it.isNotBlank() }.joinToString(" ")
            mainHandler.post {
                if (isServiceDestroyed) return@post
                showPopup("🌤️ Hinata", prefix + combined, autoHide = true, hideDelayMs = 5000L)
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
            val ok = if (isUp) HinataAccessibilityService.scrollUp(gentle) else HinataAccessibilityService.scrollDown(gentle)
            mainHandler.postDelayed({
                if (isServiceDestroyed) return@postDelayed
                if (ok) {
                    val label = if (isUp) (if (gentle) "Thoda upar" else "Upar ho gaya") else (if (gentle) "Thoda neeche" else "Neeche ho gaya")
                    showPopup("Hinata Gesture", "$prefix$label", autoHide = true, hideDelayMs = 900L)
                    scheduleMediaAutoResumeIfNeeded()
                } else {
                    val msg = "Scroll nahi ho saka"
                    showPopup("Hinata Gesture", "$prefix$msg", autoHide = true, hideDelayMs = 1400L)
                    scheduleMediaAutoResumeIfNeeded()
                }
            }, 340L)
        }, 70L)
    }

    private fun executePerformBack(prefix: String = "", speakStep: Boolean = true) {
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (HinataAccessibilityService.isPaymentOrBankingPackage(fgPkg)) {
            val msg = "Safety rule: Payment apps automate nahi karti."
            showPopup("🛡️ Hinata Safety", "$prefix$msg", autoHide = true, hideDelayMs = 3000L)
            if (speakStep) speakHindi(msg)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Back karne")
        if (accErr.isNotEmpty()) {
            showPopup("Hinata Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        removePopup(stopAudio = false)
        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val ok = HinataAccessibilityService.performBack()
            showPopup("Hinata Navigation", if (ok) "${prefix}Back" else "${prefix}Back nahi hua", autoHide = true, hideDelayMs = 900L)
            scheduleMediaAutoResumeIfNeeded()
        }, 60L)
    }

    private fun executePerformHome(prefix: String = "", speakStep: Boolean = true) {
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Home jaane")
        if (accErr.isNotEmpty()) {
            showPopup("Hinata Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        removePopup(stopAudio = false)
        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val ok = HinataAccessibilityService.performHome()
            showPopup("Hinata Navigation", if (ok) "${prefix}Home" else "${prefix}Home nahi hua", autoHide = true, hideDelayMs = 900L)
        }, 45L)
    }

    private fun executePerformRecents(prefix: String = "", speakStep: Boolean = true) {
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Recent apps kholne")
        if (accErr.isNotEmpty()) {
            showPopup("Hinata Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        removePopup(stopAudio = false)
        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            val ok = HinataAccessibilityService.performRecents()
            showPopup("Hinata Navigation", if (ok) "${prefix}Recents" else "${prefix}Recents nahi khula", autoHide = true, hideDelayMs = 900L)
            scheduleMediaAutoResumeIfNeeded()
        }, 45L)
    }

    private fun executeToggleMediaPlayPause(prefix: String = "", speakStep: Boolean = true) {
        val ok = HinataAccessibilityService.toggleMediaPlayPause(this)
        val msg = if (ok) "⏯️ Play / Pause toggle kar diya." else "Media control kaam nahi kiya."
        showPopup("Hinata Media", "$prefix$msg", autoHide = true, hideDelayMs = 1800L)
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
        if (speakStep) speakHindi(if (ok) "Ji Sir! $msg" else msg)
    }

    private fun executeCancelUniversalSleepTimer(prefix: String = "", speakStep: Boolean = true) {
        val (_, msg) = HinataSleepTimer.cancelTimer()
        showPopup("🌙 Sleep Timer", "$prefix$msg", autoHide = true, hideDelayMs = 2800L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeReadNotifications(prefix: String = "", speakStep: Boolean = true) {
        val (_, msg) = HinataNotificationListener.readLatestMessages(this)
        showPopup("💬 Hinata Messages", "$prefix$msg", autoHide = true, hideDelayMs = 4800L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeReplyNotification(replyText: String, prefix: String = "", speakStep: Boolean = true) {
        val (ok, msg) = HinataNotificationListener.replyToLatest(this, replyText)
        showPopup(if (ok) "✅ Reply Sent" else "💬 Hinata Reply", "$prefix$msg", autoHide = true, hideDelayMs = 3800L)
        if (ok) notifyDone(msg)
        if (speakStep) speakHindi(msg)
    }

    private fun executeToggleFlashlight(enable: Boolean, prefix: String = "", speakStep: Boolean = true) {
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

    private fun executeAdjustVolume(mode: String, percent: Int, prefix: String = "", speakStep: Boolean = true) {
        val (_, msg) = HinataDeviceControls.adjustVolume(this, mode, percent)
        showPopup("🔊 Volume", "$prefix$msg", autoHide = true, hideDelayMs = 2400L)
        if (speakStep) speakHindi(msg)
    }

    private fun executeToggleDnd(enable: Boolean, prefix: String = "", speakStep: Boolean = true) {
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

    private fun executeTranslateOrSummarizeScreen(prefix: String = "", speakStep: Boolean = true) {
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (HinataAccessibilityService.isPaymentOrBankingPackage(fgPkg)) {
            val msg = "Safety rule: Payment ya banking screen read ya translate nahi karti."
            showPopup("🛡️ Hinata Safety", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
            if (speakStep) speakHindi(msg)
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this, "Screen translate karne")
        if (accErr.isNotEmpty()) {
            showPopup("Hinata Accessibility", "$prefix$accErr", autoHide = true, hideDelayMs = 3800L)
            if (speakStep) speakHindi(accErr)
            return
        }
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        val isOwner = prefs.getBoolean("owner_mode", false)
        showPopup("🌐 Hinata Summary", "${prefix}Screen dekh rahi hoon...", autoHide = true, hideDelayMs = 3200L)
        ioExecutor.execute {
            val screenTxt = HinataAccessibilityService.readLiveScreenStrict()
            if (!HinataAccessibilityService.hasReadableScreenText(screenTxt)) {
                val emptyMsg = "Abhi screen par padhne layak koi text nahi dikh raha."
                mainHandler.post {
                    if (isServiceDestroyed) return@post
                    showPopup("🌐 Hinata Screen", "$prefix$emptyMsg", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi(emptyMsg)
                }
                return@execute
            }
            HinataDocReader.translateOrSummarizeScreenAsync(apiKey, screenTxt, isOwner) { summary ->
                if (isServiceDestroyed) return@translateOrSummarizeScreenAsync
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
            if (speakStep) speakHindi("Ji Sir! Document ya PDF chunein, main padh kar suna dungi.")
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

    private fun handleUniversalBubbleCommand(raw: String) {
        lastSpokenCommand = raw.trim()
        memoryDb?.logDailyInteractionAsync(raw)
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        val inGame = CommandParser.isGamePackage(fgPkg)

        when (val cmd = CommandParser.parse(raw, hasApiKey = apiKey.isNotEmpty(), inGame = inGame)) {
            is ParsedCommand.SafetyPaymentRefusal -> {
                val msg = "Safety rule: Payment sirf aap khud karein."
                showPopup("Hinata Safety", msg, autoHide = true, hideDelayMs = 3500L)
                speakHindi("Maaf kijiye Sir, safety ke liye main payment ya paise transfer nahi karti.")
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
                executeAdjustVolume(cmd.mode, cmd.percent)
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
                speakHindi("Ji Sir! Roz ka default morning alarm $t save kar diya hai.")
            }
            is ParsedCommand.SwipeUpScroll -> {
                executeSwipeGesture(isUp = true, gentle = cmd.gentle)
            }
            is ParsedCommand.SwipeDownScroll -> {
                executeSwipeGesture(isUp = false, gentle = cmd.gentle)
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
                val msg = "Mini player band kar diya."
                showPopup("🎵 Mini Player", msg, autoHide = true, hideDelayMs = 2400L)
                speakHindi("Mini player band kar diya Sir.")
            }
            is ParsedCommand.ReturnToHinataApp -> {
                returnToHinataHome()
            }
            is ParsedCommand.ToggleWakeWord -> {
                setWakeWordMode(cmd.enable, announce = true)
            }
            is ParsedCommand.StopLocalMusic -> {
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
                miniPlayer?.show(cmd.query)
                val msg = "Mini window: ${cmd.query}"
                showPopup("🎵 Mini YouTube", msg, autoHide = true, hideDelayMs = 3000L)
                notifyDone(msg)
                speakHindi("Ji Sir! Chhote window mein ${cmd.query} chala rahi hoon.")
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
                        showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 3200L)
                        speakHindi(msg)
                    }
                } else {
                    memoryDb?.deleteMatchingMemoryAsync(cmd.keyword) { removed ->
                        if (isServiceDestroyed) return@deleteMatchingMemoryAsync
                        val msg = if (removed != null) "Memory hata di: ${removed.content}" else "'${cmd.keyword}' se judi memory nahi mili."
                        showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 3500L)
                        speakHindi(msg)
                    }
                }
            }
            is ParsedCommand.RecallMemory -> {
                memoryDb?.searchOrRecentAsync(cmd.query, 5) { saved ->
                    if (isServiceDestroyed) return@searchOrRecentAsync
                    val msg = if (saved.isEmpty()) {
                        if (cmd.query.length >= 2) "'${cmd.query}' ke baare mein koi memory nahi mili." else "Abhi koi custom memory save nahi hai."
                    } else {
                        saved.joinToString(" | ") { it.content }
                    }
                    showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 4500L)
                    speakHindi(
                        if (saved.isEmpty()) "Abhi is baare mein koi save memory nahi hai Sir."
                        else "Ji Sir! Mujhe yaad hai: " + saved.take(2).joinToString(", ") { it.content }
                    )
                }
            }
            is ParsedCommand.SaveMemory -> {
                memoryDb?.rememberWithStatusAsync("preference", cmd.fact) { res ->
                    if (isServiceDestroyed) return@rememberWithStatusAsync
                    val isNew = res.second
                    val msg = if (isNew) "Memory save: ${cmd.fact}" else "Pehle se saved tha (updated): ${cmd.fact}"
                    showPopup("🧠 Saved to Memory", msg, autoHide = true, hideDelayMs = 3500L)
                    notifyDone(msg)
                    speakHindi(if (isNew) "Ji Sir! Maine yeh baat apni permanent memory mein save kar li hai." else "Ji Sir! Yeh memory pehle se thi, maine update kar di hai.")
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
                            showPopup("Hinata Dialer", msg, autoHide = true, hideDelayMs = 3200L)
                            speakHindi("Sir, ${cmd.targetName} naam ka contact nahi mila.")
                        }
                    }
                } else {
                    val msg = "Contact nahi mila — naam ya number bolein."
                    showPopup("Hinata Dialer", msg, autoHide = true, hideDelayMs = 3200L)
                    speakHindi("Sir, naam ya number saaf bolein.")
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
                            showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3000L)
                            speakHindi(msg)
                        }
                    } else {
                        val removed = HinataReminderManager.deleteMatching(this, cmd.keyword)
                        val msg = if (removed != null) "Hata diya: ${removed.title}" else "'${cmd.keyword}' naam ka reminder nahi mila."
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3500L)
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
                        val whenStr = HinataReminderManager.formatReadableTime(triggerMs)
                        val msg = "Reminder set: $taskTitle ($whenStr)"
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            showPopup("Hinata Reminder", msg, autoHide = true, hideDelayMs = 4500L)
                            notifyDone(msg)
                            speakHindi("Ji Sir! Maine apne reminder mein set kar diya hai: $taskTitle, $whenStr par. Main khud yaad dila dungi!")
                        }
                    } else {
                        mainHandler.post {
                            if (isServiceDestroyed) return@post
                            val msg = "Time bolein, jaise: kal 2:30 baje yaad dilana"
                            showPopup("Hinata Reminder", msg, autoHide = true, hideDelayMs = 3800L)
                            speakHindi("Sir, kripya time bhi bataiye, jaise kal 2:30 baje test ka yaad dilana.")
                        }
                    }
                }
            }
            is ParsedCommand.CreateNote -> {
                if (inGame) {
                    memoryDb?.rememberWithStatusAsync("note", cmd.text)
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Hinata Note", cmd.text))
                    } catch (_: Exception) {}
                    val msg = "Game-Safe Note saved: ${cmd.text}"
                    showPopup("📝 Note Saved", msg, autoHide = true, hideDelayMs = 3400L)
                    speakHindi("Ji Sir! Game se bahar nikale bina note save kar diya hai.")
                } else {
                    presentLaunchOutcome(AppLauncher.openNotePreFill(this, cmd.text), hideDelayMs = 3500L)
                }
            }
            is ParsedCommand.DailyFinanceBrief -> {
                showPopup("Hinata Finance Brief", "Live India & Global finance news la rahi hoon...", autoHide = false)
                HinataFinanceNewsManager.fetchAndSummarizeBriefAsync(this, forceRefresh = true) { brief ->
                    mainHandler.post {
                        if (isServiceDestroyed) return@post
                        showPopup("📈 Hinata Daily Finance Brief", brief, autoHide = true, hideDelayMs = 11000L)
                        speakHindi(brief)
                    }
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
                    speakHindi("Ji Sir! $msg")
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
                presentLaunchOutcome(AppLauncher.openYouTube(this, cmd.query), verify = true)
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
                            showPopup("Hinata AI", info, autoHide = true)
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
            speakHindi("Ji Sir! ${found.first} ka number copy kar diya hai: ${found.second}.")
        } else {
            val msg = "Number nahi mila — naam ya screen saaf rakhein."
            showPopup("Hinata Contacts", msg, autoHide = true, hideDelayMs = 3500L)
            speakHindi("Sir, mujhe woh number nahi mila. Naam thoda saaf boliye.")
        }
    }

    private fun routeViaAiPlannerOrFallback(apiKey: String, raw: String, inGame: Boolean) {
        if (apiKey.isNotEmpty()) {
            val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
            showPopup("Hinata AI", if (inGame) "Game-Safe mode: samajh rahi hoon..." else "Samajh rahi hoon...", autoHide = true, hideDelayMs = 4500L)
            val db = memoryDb
            if (db != null) {
                db.formatMemorySummaryAsync(5) { memSum ->
                    if (isServiceDestroyed) return@formatMemorySummaryAsync
                    dispatchToolRouter(apiKey, raw, fgPkg, memSum, inGame)
                }
            } else {
                dispatchToolRouter(apiKey, raw, fgPkg, "", inGame)
            }
            return
        }
        if (inGame) {
            showPopup("Hinata Game-Safe", "API key add karein multi-task ke liye.", autoHide = true, hideDelayMs = 3200L)
        } else {
            fallbackGoogleSearch(raw)
        }
    }

    private fun dispatchToolRouter(apiKey: String, raw: String, fgPkg: String, memSum: String, inGame: Boolean) {
        HinataToolRouter.routePlanAsync(apiKey, raw, fgPkg, memSum, inGame = inGame, context = this@BubbleService) { plan ->
            mainHandler.post {
                if (isServiceDestroyed) return@post
                if (plan == null || plan.steps.isEmpty()) {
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
        val prefixRule = if (isOwner) {
            "You are Hinata, LD Sir's caring best friend. Start with 'Ji LD Sir,' and"
        } else {
            "You are Hinata AI, a friendly assistant. Start with 'Ji,' and"
        }

        val focusRule = if (userCommand.isNotBlank()) {
            "STRICT RULE: The user asked: \"$userCommand\". Read and explain ONLY that exact requested part from the visible screen text below in 1 to 2 very short Roman Hinglish sentences. Do NOT read or mention any other text, menus, or sections on the screen."
        } else {
            "Read ONLY the main visible foreground content (like the main message, article, or price) in 2 short Roman Hinglish sentences (max 30 words). Ignore navigation bars, menus, buttons, timestamps, and sidebars."
        }

        val prompt = "$prefixRule write ONLY in very short, natural Roman Hinglish (English alphabet letters, Hindi words — NEVER Devanagari script) without any markdown or symbols. $focusRule\n\nVisible Screen Text:\n$screenTxt"
        val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
        val res = HinataAiRouter.generateContentWithFallback(
            context = this@BubbleService,
            apiKey = apiKey,
            contents = contents,
            connectTimeoutMs = 4200,
            readTimeoutMs = 6500,
            overallBudgetMs = 12000L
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

    private fun showListeningPillNearBubble(bodyText: String) {
        if (!Settings.canDrawOverlays(this)) return
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) return
        mainHandler.removeCallbacks(autoHideRunnable)
        if (popupView != null && popupTitleView?.text == "Hinata Listening" && popupBodyView != null) {
            try { popupView?.animate()?.cancel() } catch (_: Exception) {}
            popupView?.alpha = 1f
            popupBodyView?.text = bodyText
            return
        }
        removePopup(stopAudio = false)
        showPopup("Hinata Listening", bodyText, autoHide = false)
        val pView = popupView ?: return
        val bp = bubbleParams ?: return
        try {
            val dm = resources.displayMetrics
            val bubbleW = dp(46)
            val margin = dp(10)
            val estChipW = dp(200)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = if (bp.x + bubbleW / 2 < dm.widthPixels / 2) {
                    (bp.x + bubbleW + dp(8)).coerceAtMost((dm.widthPixels - estChipW - margin).coerceAtLeast(margin))
                } else {
                    (bp.x - estChipW - dp(8)).coerceAtLeast(margin)
                }
                y = bp.y.coerceIn(dp(36), (dm.heightPixels - dp(96)).coerceAtLeast(dp(36)))
            }
            windowManager.updateViewLayout(pView, lp)
        } catch (_: Exception) {}
    }

    private fun showPopup(
        title: String,
        bodyText: String,
        autoHide: Boolean = true,
        hideDelayMs: Long = 900L,
        onPopupClick: (() -> Unit)? = null
    ) {
        if (!Settings.canDrawOverlays(this)) return
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        val effectiveAutoHide = if (inGameNow) true else autoHide
        val effectiveDelay = if (inGameNow) hideDelayMs.coerceAtMost(4500L) else hideDelayMs
        mainHandler.removeCallbacks(autoHideRunnable)
        if (popupView != null && popupTitleView?.text == title && popupTitleView != null && popupBodyView != null) {
            try { popupView?.animate()?.cancel() } catch (_: Exception) {}
            popupView?.alpha = 1f
            popupView?.translationY = 0f
            popupBodyView?.text = bodyText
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
        val params = WindowManager.LayoutParams(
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
            text = title
            visibility = View.GONE
        }

        val dm = resources.displayMetrics
        val bodyView = TextView(this).apply {
            text = bodyText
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
            "Namaste! LD Sir abhi busy hain, thodi der mein call karenge. — Hinata AI"
        } else {
            "Namaste! Main abhi busy hoon, thodi der mein call karunga."
        }
        return prefs.getString("call_reply_template", def)?.takeIf { it.isNotBlank() } ?: def
    }

    private fun fallbackGoogleSearch(raw: String) {
        val low = raw.lowercase()
        if (low.contains("screen") || low.contains("स्क्रीन") || low.contains("padho") || low.contains("पढ़ो")) {
            val msg = "Abhi screen par padhne layak koi text nahi dikh raha."
            showPopup("Hinata Screen", msg, autoHide = true, hideDelayMs = 3000L)
            speakHindi(msg)
            return
        }
        if (low.contains("google") || low.contains("search") || low.contains("सर्च") || low.contains("youtube")) {
            presentLaunchOutcome(AppLauncher.openGoogleSearch(this, raw))
        } else {
            val msg = "API key ya internet check karein — abhi offline local commands hi chal sakte hain."
            showPopup("Hinata AI", msg, autoHide = true, hideDelayMs = 3200L)
            speakHindi(msg)
        }
    }

    private fun verifyAppOpened(expectedHint: String, label: String) {
        if (HinataAccessibilityService.instance == null) return
        mainHandler.postDelayed({
            val curPkg = HinataAccessibilityService.getCurrentForegroundPackage().lowercase()
            val hint = expectedHint.lowercase()
            if (curPkg.isNotEmpty() && !curPkg.contains(hint) && !hint.contains(curPkg)) {
                showPopup("Hinata Check", "$label check karein — screen par confirm nahi hua.", autoHide = true, hideDelayMs = 3000L)
            }
        }, 1200L)
    }

    private fun executeAgentPlan(plan: AgentPlan, raw: String, inGame: Boolean = false) {
        val steps = plan.steps
        if (steps.isEmpty()) {
            if (!inGame) fallbackGoogleSearch(raw)
            return
        }
        runAgentStepAt(steps, 0, raw, plan.summaryHinglish, inGame)
    }

    private fun runAgentStepAt(steps: List<ToolDecision>, index: Int, raw: String, planSummary: String, inGame: Boolean) {
        if (index >= steps.size) {
            if (steps.size > 1 && planSummary.isNotBlank()) {
                showPopup("Hinata Agent", planSummary, autoHide = true, hideDelayMs = 3800L)
                speakHindi(planSummary)
            }
            return
        }
        val step = steps[index]
        val isMulti = steps.size > 1
        val stepPrefix = if (isMulti) "Step ${index + 1}/${steps.size}: " else ""
        val expectedPkg = executeSingleStep(step, raw, stepPrefix, speakStep = !isMulti, inGame = inGame)

        if (index + 1 >= steps.size) {
            if (isMulti && planSummary.isNotBlank()) {
                mainHandler.postDelayed({
                    showPopup("Hinata Agent", planSummary, autoHide = true, hideDelayMs = 3800L)
                    speakHindi(planSummary)
                    notifyDone(planSummary)
                }, 900L)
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
                        runAgentStepAt(steps, index + 1, raw, planSummary, inGame)
                    }, 900L)
                    return@postDelayed
                }
            }
            runAgentStepAt(steps, index + 1, raw, planSummary, inGame)
        }, delayMs)
    }

    private fun executeSingleStep(d: ToolDecision, raw: String, prefix: String, speakStep: Boolean, inGame: Boolean): String {
        when (d.action) {
            "camera_vision" -> {
                launchCameraVision(d.query.ifEmpty { raw })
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
                        if (speakStep) speakHindi("Ji Sir! $msg")
                    } else {
                        val out = AppLauncher.setAlarm(this, h, m)
                        showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                        if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    }
                } else {
                    val parsed = HinataReminderManager.parseNaturalReminder(src)
                    if (parsed != null) {
                        HinataReminderManager.scheduleReminder(this, "Hinata Alarm", parsed.first)
                        val whenStr = HinataReminderManager.formatReadableTime(parsed.first)
                        showPopup("⏰ Alarm Set", "${prefix}Alarm ($whenStr)", autoHide = true, hideDelayMs = 3500L)
                        if (speakStep) speakHindi("Ji Sir! $whenStr ka alarm set kar diya hai.")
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
                executeBatteryStatus(prefix = prefix, speakStep = speakStep)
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
                val q = d.query.ifEmpty { d.task.ifEmpty { "hindi love song" } }
                miniPlayer?.show(q)
                showPopup("🎵 Mini YouTube", "${prefix}Chhote window mein: $q", autoHide = true, hideDelayMs = 3000L)
                if (speakStep) speakHindi("Ji Sir! Chhote window mein $q chala rahi hoon.")
            }
            "close_mini_player" -> {
                miniPlayer?.close()
                showPopup("🎵 Mini Player", "${prefix}Mini player band kar diya.", autoHide = true, hideDelayMs = 2400L)
                if (speakStep) speakHindi("Mini player band kar diya Sir.")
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
                showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3200L)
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
                    showPopup("Hinata Reminder", "$prefix$finalTask ($whenStr)", autoHide = true, hideDelayMs = 4200L)
                    if (speakStep) speakHindi("Ji Sir! Reminder set ho gaya: $finalTask, $whenStr par.")
                } else {
                    showPopup("Hinata Reminder", "${prefix}Time thoda saaf bolein.", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi("Sir, kripya time bhi bataiye.")
                }
            }
            "save_memory" -> {
                val fact = d.task.ifEmpty { d.query.ifEmpty { raw } }
                memoryDb?.rememberWithStatusAsync("preference", fact) { res ->
                    if (isServiceDestroyed) return@rememberWithStatusAsync
                    val isNew = res.second
                    val label = if (isNew) "${prefix}Memory save: $fact" else "${prefix}Memory updated: $fact"
                    showPopup("🧠 Memory Saved", label, autoHide = true, hideDelayMs = 3500L)
                    if (speakStep) speakHindi("Ji Sir! Maine yeh apni permanent memory mein save kar liya hai.")
                }
            }
            "search_memory" -> {
                val q = d.query.ifEmpty { d.task }
                memoryDb?.searchOrRecentAsync(q, 5) { saved ->
                    if (isServiceDestroyed) return@searchOrRecentAsync
                    val msg = if (saved.isEmpty()) "${prefix}Koi matching memory nahi mili." else prefix + saved.joinToString(" | ") { it.content }
                    showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 4500L)
                    if (speakStep) speakHindi(if (saved.isEmpty()) "Is baare mein koi memory nahi mili Sir." else "Ji Sir! Mujhe yaad hai: " + saved.first().content)
                }
            }
            "delete_memory" -> {
                val q = d.query.ifEmpty { d.task }
                memoryDb?.deleteMatchingMemoryAsync(q) { rem ->
                    if (isServiceDestroyed) return@deleteMatchingMemoryAsync
                    val msg = if (rem != null) "${prefix}Memory hata di: ${rem.content}" else "${prefix}Matching memory nahi mili."
                    showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 3500L)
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
                            showPopup("Hinata Dialer", "${prefix}Contact nahi mila.", autoHide = true)
                            if (speakStep) speakHindi("Sir, contact nahi mila.")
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
                        if (speakStep) speakHindi("Ji Sir! ${pair.first} ka number copy kar diya hai: ${pair.second}.")
                    } else {
                        showPopup("Hinata Contacts", "${prefix}Number nahi mila.", autoHide = true)
                        if (speakStep) speakHindi("Sir, number nahi mila.")
                    }
                }
            }
            "create_note" -> {
                val txtNote = d.task.ifEmpty { d.query }
                if (inGame) {
                    memoryDb?.rememberWithStatus("note", txtNote)
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Hinata Note", txtNote))
                    } catch (_: Exception) {}
                    showPopup("📝 Note Saved", "${prefix}Game-Safe Note saved.", autoHide = true, hideDelayMs = 3200L)
                    if (speakStep) speakHindi("Ji Sir! Note background mein save kar diya hai.")
                } else {
                    val out = AppLauncher.openNotePreFill(this, txtNote)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3500L)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return out.packageName
                }
            }
            "open_notes" -> {
                if (inGame) {
                    saveTodayJournalSilently(prefix, speakStep)
                } else {
                    val out = AppLauncher.openNotesApp(this)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3000L)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return out.packageName
                }
            }
            "search_in_app" -> {
                val app = d.appName.lowercase()
                val q = d.query.ifEmpty { raw }
                if (app.contains("youtube") || app.contains("यूट्यूब")) {
                    if (inGame) {
                        miniPlayer?.show(q)
                        showPopup("🎵 Mini YouTube", "${prefix}Chhote window mein: $q", autoHide = true)
                        if (speakStep) speakHindi("Ji Sir! Chhote window mein $q chala rahi hoon.")
                        return ""
                    }
                    val out = AppLauncher.openYouTube(this, q)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return out.packageName
                }
                val shop = AppLauncher.lookupShopTarget(app, q)
                if (shop != null && !inGame) {
                    val out = AppLauncher.openAppProductSearch(this, shop.first, shop.second, shop.third, q)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                    return out.packageName
                }
                val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
                if (!inGame && HinataAccessibilityService.instance != null && !AppLauncher.isPaymentOrBankingPackage(fgPkg)) {
                    HinataAccessibilityService.performInAppSearch(q) { ok, info ->
                        mainHandler.post {
                            showPopup("Hinata AI", prefix + info, autoHide = true)
                            if (ok && speakStep) speakHindi("Search kar diya.")
                        }
                    }
                } else if (!inGame) {
                    val out = AppLauncher.openGoogleSearch(this, q)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                }
            }
            "open_app" -> {
                if (inGame && (d.appName.lowercase().contains("youtube") || d.appName.lowercase().contains("यूट्यूब"))) {
                    miniPlayer?.show(d.query.ifEmpty { "hindi love song" })
                    showPopup("🎵 Mini YouTube", "${prefix}Mini YouTube khol diya.", autoHide = true)
                    if (speakStep) speakHindi("Ji Sir! Mini YouTube chalu kar diya hai.")
                    return ""
                }
                val out = AppLauncher.openDynamicApp(this, d.appName)
                showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                return out.packageName
            }
            "search_photos" -> {
                val q = d.query.ifEmpty { raw }
                val out = AppLauncher.openGooglePhotosSearch(this, q)
                showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3500L)
                if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                return out.packageName
            }
            "answer_only" -> {
                val reply = d.replyHinglish.ifEmpty { "Ji Sir! Samajh gayi." }
                showPopup("Hinata AI", prefix + reply, autoHide = true, hideDelayMs = 4500L)
                if (speakStep) speakHindi(reply)
            }
            else -> {
                if (!inGame) {
                    val out = AppLauncher.openGoogleSearch(this, d.query.ifEmpty { raw })
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                }
            }
        }
        return ""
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
