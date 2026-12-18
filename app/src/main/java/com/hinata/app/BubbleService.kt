package com.hinata.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.core.content.ContextCompat
import android.content.Intent
import android.net.Uri
import android.telephony.SmsManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.app.SearchManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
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
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.abs

class BubbleService : Service() {

    companion object {
        const val ACTION_CALL_ALERT = "com.hinata.app.ACTION_CALL_ALERT"
        const val ACTION_SCAM_ALERT = "com.hinata.app.ACTION_SCAM_ALERT"
        const val ACTION_EXECUTE_VOICE_CMD = "com.hinata.app.ACTION_EXECUTE_VOICE_CMD"
        const val ACTION_REMINDER_ALERT = "com.hinata.app.ACTION_REMINDER_ALERT"
        const val ACTION_MORNING_BRIEFING = "com.hinata.app.ACTION_MORNING_BRIEFING"
        const val ACTION_TOGGLE_WAKE_WORD = "com.hinata.app.ACTION_TOGGLE_WAKE_WORD"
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
                    isManualVoiceActive = false
                    if (spoken.isNotEmpty()) {
                        handleUniversalBubbleCommand(spoken)
                    } else {
                        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
                        if (!inGameNow) {
                            showPopup("Hinata AI", "Kuch sunai nahi diya, fir bolein.", autoHide = true, hideDelayMs = 2400L)
                        } else {
                            removePopup(stopAudio = false)
                        }
                    }
                    scheduleWakeRestart(1800L)
                }
            }
            ACTION_TOGGLE_WAKE_WORD -> {
                val en = intent.getBooleanExtra("enabled", true)
                mainHandler.post {
                    setWakeWordMode(en, announce = false)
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
        return START_STICKY
    }

    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var popupView: LinearLayout? = null
    private var popupTitleView: TextView? = null
    private var popupBodyView: TextView? = null
    private var voiceHelper: HinataVoiceHelper? = null
    private var memoryDb: HinataMemoryDb? = null
    private var miniPlayer: MiniPlayerOverlay? = null
    private var lastSpokenCommand: String = ""
    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastCapturedScreenText: String = ""
    private var lastPartialText: String = ""
    private var wakeWordEnabled: Boolean = true
    private var wakeRecognizer: SpeechRecognizer? = null
    private var isWakeListening: Boolean = false
    private var isAwaitingFollowUpCmd: Boolean = false
    private var isManualVoiceActive: Boolean = false
    private var lastWakeHandledMs: Long = 0L
    private val wakeRestartRunnable = Runnable { startWakeWordStandby() }
    private val followUpTimeoutRunnable = Runnable {
        isAwaitingFollowUpCmd = false
        removePopup(stopAudio = false)
        scheduleGameBubbleDim()
        scheduleWakeRestart(700L)
    }
    private val gameBubbleDimRunnable = Runnable {
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) {
            removePopup(stopAudio = false)
            bubbleView?.animate()?.alpha(0.42f)?.scaleX(0.86f)?.scaleY(0.86f)?.setDuration(240L)?.start()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        voiceHelper = HinataVoiceHelper(this)
        memoryDb = HinataMemoryDb(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        miniPlayer = MiniPlayerOverlay(this, windowManager)
        wakeWordEnabled = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            .getBoolean("wake_word_enabled", true)
        showFloatingBubble()
        if (wakeWordEnabled) {
            scheduleWakeRestart(1400L)
        }
    }

    private fun restoreBubbleFullOpacity() {
        mainHandler.removeCallbacks(gameBubbleDimRunnable)
        bubbleView?.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)?.setDuration(150L)?.start()
    }

    private fun scheduleGameBubbleDim() {
        mainHandler.removeCallbacks(gameBubbleDimRunnable)
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        if (inGameNow) {
            mainHandler.postDelayed(gameBubbleDimRunnable, 5000L)
        }
    }

    private fun setWakeWordMode(enable: Boolean, announce: Boolean = true) {
        wakeWordEnabled = enable
        getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("wake_word_enabled", enable).apply()
        if (enable) {
            scheduleWakeRestart(600L)
            if (announce) {
                showPopup("🎙️ Hands-Free ON", "Ab sirf Hinata bol kar command dein.", autoHide = true, hideDelayMs = 3000L)
                speakHindi("Ji Sir! Hands-free wake word chalu hai. Bas Hinata bolein.")
            }
        } else {
            stopWakeWordStandby()
            if (announce) {
                showPopup("🎙️ Hands-Free OFF", "Bubble tap karke command dein.", autoHide = true, hideDelayMs = 2600L)
                speakHindi("Hands-free mode band kar diya Sir.")
            }
        }
    }

    private fun scheduleWakeRestart(delayMs: Long = 900L) {
        mainHandler.removeCallbacks(wakeRestartRunnable)
        if (!wakeWordEnabled || isManualVoiceActive) return
        mainHandler.postDelayed(wakeRestartRunnable, delayMs)
    }

    private fun stopWakeWordStandby() {
        mainHandler.removeCallbacks(wakeRestartRunnable)
        mainHandler.removeCallbacks(followUpTimeoutRunnable)
        isWakeListening = false
        try { wakeRecognizer?.cancel() } catch (_: Exception) {}
        try { wakeRecognizer?.destroy() } catch (_: Exception) {}
        wakeRecognizer = null
    }

    private fun startWakeWordStandby() {
        if (!wakeWordEnabled || isManualVoiceActive) return
        if (voiceHelper?.isSpeaking() == true) {
            scheduleWakeRestart(1200L)
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic || !SpeechRecognizer.isRecognitionAvailable(this)) return
        if (isWakeListening) return

        try {
            try { wakeRecognizer?.destroy() } catch (_: Exception) {}
            wakeRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            wakeRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isWakeListening = true
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    isWakeListening = false
                }
                override fun onError(error: Int) {
                    isWakeListening = false
                    val backoff = when (error) {
                        SpeechRecognizer.ERROR_AUDIO,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 3500L
                        else -> 750L
                    }
                    if (isAwaitingFollowUpCmd) {
                        isAwaitingFollowUpCmd = false
                        removePopup(stopAudio = false)
                        scheduleGameBubbleDim()
                    }
                    scheduleWakeRestart(backoff)
                }
                override fun onResults(results: Bundle?) {
                    isWakeListening = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    handleWakeUtterance(text, isFinal = true)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty() && !isAwaitingFollowUpCmd) {
                        val wakeOnly = Regex("^(hey\\s+|ok\\s+|hello\\s+|ओके\\s+|हे\\s+)?(hinata|हिनाता|हीनता|हीनाता|heena|हीना|जिनाका)$", RegexOption.IGNORE_CASE)
                        if (wakeOnly.matches(text)) {
                            // Wait briefly for final results in case user continues speaking command
                        }
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, if (isAwaitingFollowUpCmd) 2000L else 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            }
            wakeRecognizer?.startListening(intent)
        } catch (_: Exception) {
            isWakeListening = false
            scheduleWakeRestart(3000L)
        }
    }

    private fun handleWakeUtterance(text: String, isFinal: Boolean) {
        if (text.isBlank()) {
            if (isAwaitingFollowUpCmd) {
                isAwaitingFollowUpCmd = false
                removePopup(stopAudio = false)
                scheduleGameBubbleDim()
            }
            scheduleWakeRestart(750L)
            return
        }
        val now = System.currentTimeMillis()
        if (isAwaitingFollowUpCmd) {
            mainHandler.removeCallbacks(followUpTimeoutRunnable)
            isAwaitingFollowUpCmd = false
            restoreBubbleFullOpacity()
            handleUniversalBubbleCommand(text)
            scheduleGameBubbleDim()
            scheduleWakeRestart(2200L)
            return
        }
        val wakeRegex = Regex("(hinata|हिनाता|हीनता|हीनाता|heena|हीना|जिनाका|नाता)", RegexOption.IGNORE_CASE)
        val m = wakeRegex.find(text)
        if (m != null && now - lastWakeHandledMs > 1200L) {
            lastWakeHandledMs = now
            restoreBubbleFullOpacity()
            val afterWake = text.substring(m.range.last + 1)
                .trim(' ', ',', '.', '?', '!', '-')
            if (afterWake.length >= 2) {
                handleUniversalBubbleCommand(afterWake)
                scheduleGameBubbleDim()
                scheduleWakeRestart(2400L)
            } else {
                stopWakeWordStandby()
                isAwaitingFollowUpCmd = true
                showPopup("Hinata", "Yes Sir! Boliye...", autoHide = true, hideDelayMs = 5000L)
                speakHindi("Yes Sir!")
                mainHandler.postDelayed(followUpTimeoutRunnable, 5000L)
                scheduleWakeRestart(950L)
            }
        } else {
            scheduleWakeRestart(700L)
        }
    }

    private fun returnToHinataHome(prefix: String = "", speakStep: Boolean = true) {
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
        val notif = builder
            .setContentTitle("Hinata AI")
            .setContentText("Floating bubble active — tap to read & listen to any screen")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            try {
                startForeground(1001, notif, fgsType)
            } catch (_: Exception) {
                startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
        } else {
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

    private fun showFloatingBubble() {
        val bubbleSize = dp(46)
        val params = WindowManager.LayoutParams(
            bubbleSize, bubbleSize,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(14)
            y = dp(220)
        }

        val ringBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E60F0A1E"))
            setStroke(dp(2), Color.parseColor("#A78BFA"))
        }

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
        var moved = false

        wrapper.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    wrapper.animate().cancel()
                    wrapper.animate().scaleX(0.90f).scaleY(0.90f).setDuration(90L).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        moved = true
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
                    wrapper.animate().cancel()
                    wrapper.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(180L)
                        .setInterpolator(OvershootInterpolator(1.6f))
                        .start()
                    if (!moved && abs(event.rawX - touchX) < 12 && abs(event.rawY - touchY) < 12 && event.action == MotionEvent.ACTION_UP) {
                        onBubbleTapped()
                    } else if (moved) {
                        val dm = resources.displayMetrics
                        val margin = dp(10)
                        val targetX = if (params.x + bubbleSize / 2 < dm.widthPixels / 2) {
                            margin
                        } else {
                            (dm.widthPixels - bubbleSize - margin).coerceAtLeast(margin)
                        }
                        val startX = params.x
                        ValueAnimator.ofInt(startX, targetX).apply {
                            duration = 170L
                            interpolator = DecelerateInterpolator()
                            addUpdateListener { anim ->
                                params.x = anim.animatedValue as Int
                                try { windowManager.updateViewLayout(wrapper, params) } catch (_: Exception) {}
                            }
                            start()
                        }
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
            .start()
    }

    private fun onBubbleTapped(customCommand: String = "") {
        stopSpeaking()
        startVoiceCommandForScreen()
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

        thread {
            val summary = callGeminiSummary(apiKey, screenTxt, isOwner, customCommand)
            mainHandler.post {
                val title = if (customCommand.isNotBlank()) "Hinata • Focused Read" else "Hinata • Screen Summary"
                showPopup(title, summary, autoHide = true, hideDelayMs = 4500L)
                speakHindi(summary)
            }
        }
    }

    private fun startVoiceCommandForScreen() {
        restoreBubbleFullOpacity()
        isManualVoiceActive = true
        isAwaitingFollowUpCmd = false
        stopWakeWordStandby()
        stopSpeaking()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showPopup("Hinata AI", "Phone par voice command available nahi hai.", autoHide = true)
            return
        }
        try {
            val intent = Intent(this, VoiceCommandActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
            startActivity(intent)
        } catch (_: Exception) {
            showPopup("Hinata AI", "Mic start nahi hua, permission check karein.", autoHide = true)
        }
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
        val journal = memoryDb?.buildTodayJournalText() ?: "Daily Note: Aaj ka din save kiya."
        memoryDb?.rememberWithStatus("daily_journal", journal)
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Hinata Daily Note", journal))
        } catch (_: Exception) {}
        val msg = "${prefix}Aaj ka din note save ho gaya (clipboard ready)."
        showPopup("📝 Daily Note Saved", msg, autoHide = true, hideDelayMs = 3600L)
        notifyDone(msg)
        if (speakStep) speakHindi("Ji Sir! Aaj ki baatein aur din ka note background mein save kar liya hai.")
    }

    private fun fetchWeatherAndMoodAsync(wantsWeather: Boolean, wantsMood: Boolean, prefix: String, speakStep: Boolean) {
        val moodLine = if (wantsMood) memoryDb?.analyzeRecentMood().orEmpty() else ""
        if (!wantsWeather) {
            val reply = prefix + moodLine.ifEmpty { "Aaj aapka mood kaafi achha lag raha hai!" }
            showPopup("💜 Hinata Mood", reply, autoHide = true, hideDelayMs = 4500L)
            if (speakStep) speakHindi(reply)
            return
        }
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val city = prefs.getString("user_city", "Dhaka,Bihar")?.trim().orEmpty().ifEmpty { "Dhaka,Bihar" }
        showPopup("🌤️ Hinata Weather", "${prefix}Mausam check kar rahi hoon...", autoHide = true, hideDelayMs = 3500L)
        thread {
            var weatherPart = "Mausam data abhi nahi mila."
            try {
                val url = URL("https://wttr.in/" + Uri.encode(city) + "?format=j1")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "HinataAI/23.0")
                    connectTimeout = 5000
                    readTimeout = 6000
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val cur = JSONObject(body).optJSONArray("current_condition")?.optJSONObject(0)
                    if (cur != null) {
                        val tempC = cur.optString("temp_C", "").trim()
                        val desc = cur.optJSONArray("weatherDesc")?.optJSONObject(0)?.optString("value", "")?.trim().orEmpty()
                        if (tempC.isNotEmpty()) {
                            weatherPart = "$city: ${tempC}°C${if (desc.isNotEmpty()) " ($desc)" else ""}."
                        }
                    }
                }
            } catch (_: Exception) {}
            val combined = listOf(weatherPart, moodLine).filter { it.isNotBlank() }.joinToString(" ")
            mainHandler.post {
                showPopup("🌤️ Hinata", prefix + combined, autoHide = true, hideDelayMs = 5000L)
                notifyDone(combined)
                if (speakStep) speakHindi(combined)
            }
        }
    }

    private fun handleUniversalBubbleCommand(raw: String) {
        lastSpokenCommand = raw.trim()
        memoryDb?.logDailyInteraction(raw)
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
                val msg = HinataMusicPlayer.stopMusic()
                showPopup("🎵 Local Music", msg, autoHide = true, hideDelayMs = 2600L)
                speakHindi(msg)
            }
            is ParsedCommand.PlayLocalMusic -> {
                val (ok, msg) = HinataMusicPlayer.playLocalMusic(
                    this, cmd.query, cmd.sleepMinutes
                ) { stopMsg ->
                    mainHandler.post {
                        showPopup("🌙 Sleep Timer", stopMsg, autoHide = true, hideDelayMs = 3200L)
                        notifyDone(stopMsg)
                    }
                }
                showPopup(if (ok) "🎵 Local Music" else "Hinata Music", msg, autoHide = true, hideDelayMs = 3200L)
                speakHindi(if (ok) "Ji Sir! $msg" else msg)
                if (ok) notifyDone(msg)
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
                    val cnt = memoryDb?.clearAllMemories() ?: 0
                    val msg = if (cnt > 0) "$cnt memories saaf kar di gayi." else "Koi saved memory nahi thi."
                    showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 3200L)
                    speakHindi(msg)
                } else {
                    val removed = memoryDb?.deleteMatchingMemory(cmd.keyword)
                    val msg = if (removed != null) "Memory hata di: ${removed.content}" else "'${cmd.keyword}' se judi memory nahi mili."
                    showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(msg)
                }
            }
            is ParsedCommand.RecallMemory -> {
                val saved = if (cmd.query.length >= 2) {
                    memoryDb?.searchMemories(cmd.query, 5).orEmpty()
                } else {
                    memoryDb?.getRecentMemories(5).orEmpty()
                }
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
            is ParsedCommand.SaveMemory -> {
                val res = memoryDb?.rememberWithStatus("preference", cmd.fact)
                val isNew = res?.second ?: true
                val msg = if (isNew) "Memory save: ${cmd.fact}" else "Pehle se saved tha (updated): ${cmd.fact}"
                showPopup("🧠 Saved to Memory", msg, autoHide = true, hideDelayMs = 3500L)
                notifyDone(msg)
                speakHindi(if (isNew) "Ji Sir! Maine yeh baat apni permanent memory mein save kar li hai." else "Ji Sir! Yeh memory pehle se thi, maine update kar di hai.")
            }
            is ParsedCommand.CopyNumber -> {
                val found: Pair<String, String>? = if (cmd.nameQuery.length >= 2) {
                    lookupContactPhone(cmd.nameQuery)
                } else {
                    val screenTxt = HinataAccessibilityService.readCurrentScreenNow()
                    val numMatch = Regex("(?:\\+91[\\s-]?)?[6-9]\\d{4}[\\s-]?\\d{5}|\\b\\d{10}\\b").find(screenTxt)
                    if (numMatch != null) "Screen Number" to numMatch.value.replace(Regex("[\\s-]"), "") else null
                }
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
            is ParsedCommand.CallContact -> {
                val dialPair: Pair<String, String>? = when {
                    cmd.rawDigits.length >= 10 -> cmd.rawDigits to cmd.rawDigits
                    cmd.targetName.length >= 2 -> lookupContactPhone(cmd.targetName)
                    else -> null
                }
                if (dialPair != null) {
                    presentLaunchOutcome(AppLauncher.openDialer(this, dialPair.first, dialPair.second), hideDelayMs = 3500L)
                } else {
                    val msg = "Contact nahi mila — naam ya number bolein."
                    showPopup("Hinata Dialer", msg, autoHide = true, hideDelayMs = 3200L)
                    speakHindi("Sir, ${cmd.targetName} naam ka contact nahi mila.")
                }
            }
            is ParsedCommand.ListReminders -> showRemindersListPopup()
            is ParsedCommand.DeleteReminder -> {
                if (cmd.deleteAll) {
                    val cnt = HinataReminderManager.clearAllReminders(this)
                    val msg = if (cnt > 0) "$cnt reminders hata diye gaye." else "Koi pending reminder nahi tha."
                    showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3000L)
                    speakHindi(msg)
                } else {
                    val removed = HinataReminderManager.deleteMatching(this, cmd.keyword)
                    val msg = if (removed != null) "Hata diya: ${removed.title}" else "'${cmd.keyword}' naam ka reminder nahi mila."
                    showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3500L)
                    speakHindi(msg)
                }
            }
            is ParsedCommand.SetReminder -> {
                val parsed = HinataReminderManager.parseNaturalReminder(cmd.raw)
                if (parsed != null) {
                    val (triggerMs, taskTitle) = parsed
                    HinataReminderManager.scheduleReminder(this, taskTitle, triggerMs)
                    val whenStr = HinataReminderManager.formatReadableTime(triggerMs)
                    val msg = "Reminder set: $taskTitle ($whenStr)"
                    showPopup("Hinata Reminder", msg, autoHide = true, hideDelayMs = 4500L)
                    notifyDone(msg)
                    speakHindi("Ji Sir! Maine apne reminder mein set kar diya hai: $taskTitle, $whenStr par. Main khud yaad dila dungi!")
                } else {
                    val msg = "Time bolein, jaise: kal 2:30 baje yaad dilana"
                    showPopup("Hinata Reminder", msg, autoHide = true, hideDelayMs = 3800L)
                    speakHindi("Sir, kripya time bhi bataiye, jaise kal 2:30 baje test ka yaad dilana.")
                }
            }
            is ParsedCommand.CreateNote -> {
                if (inGame) {
                    memoryDb?.rememberWithStatus("note", cmd.text)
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
            is ParsedCommand.OpenNotesOnly -> {
                val res = AppLauncher.openNotesApp(this)
                if (res.ok) presentLaunchOutcome(res, hideDelayMs = 2800L, verify = true)
                else routeViaAiPlannerOrFallback(apiKey, raw, inGame)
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
                val res = AppLauncher.openDynamicApp(this, cmd.strippedName)
                if (res.ok) presentLaunchOutcome(res, verify = true)
                else routeViaAiPlannerOrFallback(apiKey, raw, inGame)
            }
            is ParsedCommand.NeedsAiRouter -> {
                routeViaAiPlannerOrFallback(apiKey, raw, inGame)
            }
        }
    }

    private fun routeViaAiPlannerOrFallback(apiKey: String, raw: String, inGame: Boolean) {
        if (apiKey.isNotEmpty()) {
            val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
            val memSum = memoryDb?.formatMemorySummary(5).orEmpty()
            showPopup("Hinata AI", if (inGame) "Game-Safe mode: samajh rahi hoon..." else "Samajh rahi hoon...", autoHide = true, hideDelayMs = 4500L)
            HinataToolRouter.routePlanAsync(apiKey, raw, fgPkg, memSum, inGame = inGame) { plan ->
                mainHandler.post {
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
            return
        }
        if (inGame) {
            showPopup("Hinata Game-Safe", "API key add karein multi-task ke liye.", autoHide = true, hideDelayMs = 3200L)
        } else {
            fallbackGoogleSearch(raw)
        }
    }

    private fun callGeminiSummary(apiKey: String, screenTxt: String, isOwner: Boolean, userCommand: String): String {
        val models = listOf("gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-3.8-flash")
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

        val strictRule = "STRICT RULE: NEVER read time, battery percentage, Wi-Fi speed, status bar icons, or unrelated buttons. If the user asks for a specific part/topic, read ONLY that exact part in 2-4 crisp lines."
        val prompt = "$prefixRule write ONLY in very short, natural Roman Hinglish (English alphabet letters, Hindi words — NEVER Devanagari script) without any markdown or symbols. $focusRule\n\nVisible Screen Text:\n$screenTxt"

        for (model in models) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 10000
                    readTimeout = 12000
                    doOutput = true
                }
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", prompt)
                        }))
                    }))
                }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                if (conn.responseCode in 200..299) {
                    val resp = conn.inputStream.bufferedReader().readText()
                    val json = JSONObject(resp)
                    val text = json.getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .optString("text", "")
                    if (text.isNotBlank()) return text.trim()
                }
            } catch (_: Exception) {}
        }
        val lines = screenTxt.split("\n").map { it.trim() }.filter { it.length > 15 }
        return if (lines.isNotEmpty()) lines.sortedByDescending { it.length }.take(6).joinToString("\n").take(900) else screenTxt.take(900)
    }

    private val autoHideRunnable = Runnable {
        val v = popupView
        if (v != null) {
            v.animate().alpha(0f).setDuration(160L).withEndAction {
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

    private fun showPopup(title: String, bodyText: String, autoHide: Boolean = true, hideDelayMs: Long = 2600L) {
        val inGameNow = CommandParser.isGamePackage(HinataAccessibilityService.getCurrentForegroundPackage())
        val effectiveAutoHide = if (inGameNow) true else autoHide
        val effectiveDelay = if (inGameNow) hideDelayMs.coerceAtMost(5000L) else hideDelayMs
        mainHandler.removeCallbacks(autoHideRunnable)
        if (popupView != null && popupTitleView != null && popupBodyView != null) {
            try { popupView?.animate()?.cancel() } catch (_: Exception) {}
            popupView?.alpha = 1f
            popupView?.translationY = 0f
            popupBodyView?.text = bodyText
            if (effectiveAutoHide) schedulePopupAutoHide(effectiveDelay)
            if (inGameNow) scheduleGameBubbleDim()
            return
        }
        removePopup(stopAudio = false)
        val params = WindowManager.LayoutParams(
            dp(282),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(42)
        }

        val cardBg = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(Color.parseColor("#F2110C22"))
            setStroke(dp(1), Color.parseColor("#8B5CF6"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg
            elevation = dp(10).toFloat()
            setPadding(dp(9), dp(7), dp(9), dp(7))
        }

        val cmdBtn = TextView(this).apply {
            text = "🎙️"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#7C3AED"))
                setStroke(dp(1), Color.parseColor("#C4B5FD"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { startVoiceCommandForScreen() }
        }

        val titleView = TextView(this).apply {
            text = title
            visibility = View.GONE
        }

        val bodyView = TextView(this).apply {
            text = bodyText
            textSize = 13f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(Color.parseColor("#FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }

        val cornerCloseBtn = TextView(this).apply {
            text = "✕"
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E11D48"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            setOnClickListener {
                stopSpeaking()
                removePopup(stopAudio = true)
            }
        }

        container.addView(titleView)
        container.addView(cmdBtn)
        container.addView(bodyView)
        container.addView(cornerCloseBtn)

        popupTitleView = titleView
        popupBodyView = bodyView
        container.alpha = 0f
        container.translationY = -dp(10).toFloat()
        popupView = container
        windowManager.addView(container, params)
        container.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator())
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
        presentLaunchOutcome(AppLauncher.openGoogleSearch(this, raw))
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
                val tm = Regex("(\\d{1,2})(?:[:.](\\d{2}))?").find(src)
                if (tm != null) {
                    var h = tm.groupValues[1].toIntOrNull() ?: 7
                    val m = tm.groupValues[2].toIntOrNull() ?: 0
                    val sl = src.lowercase()
                    val isPm = Regex("(pm|shaam|sham|raat|dopahar|शाम|रात|दोपहर)", RegexOption.IGNORE_CASE).containsMatchIn(sl)
                    val isAm = Regex("(am|subah|सुबह|सवेरे)", RegexOption.IGNORE_CASE).containsMatchIn(sl)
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
                val msg = HinataMusicPlayer.stopMusic()
                showPopup("🎵 Local Music", "$prefix$msg", autoHide = true, hideDelayMs = 2600L)
                if (speakStep) speakHindi(msg)
            }
            "play_local_music" -> {
                val sleepMins = Regex("(\\d{1,3})").find(d.whenText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val (ok, msg) = HinataMusicPlayer.playLocalMusic(
                    this, d.query, sleepMins
                ) { stopMsg ->
                    mainHandler.post {
                        showPopup("🌙 Sleep Timer", stopMsg, autoHide = true, hideDelayMs = 3200L)
                        notifyDone(stopMsg)
                    }
                }
                showPopup(if (ok) "🎵 Local Music" else "Hinata Music", "$prefix$msg", autoHide = true, hideDelayMs = 3200L)
                if (speakStep) speakHindi(if (ok) "Ji Sir! $msg" else msg)
                if (ok) notifyDone(msg)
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
                val res = memoryDb?.rememberWithStatus("preference", fact)
                val isNew = res?.second ?: true
                val label = if (isNew) "${prefix}Memory save: $fact" else "${prefix}Memory updated: $fact"
                showPopup("🧠 Memory Saved", label, autoHide = true, hideDelayMs = 3500L)
                if (speakStep) speakHindi("Ji Sir! Maine yeh apni permanent memory mein save kar liya hai.")
            }
            "search_memory" -> {
                val q = d.query.ifEmpty { d.task }
                val saved = memoryDb?.searchMemories(q, 5).orEmpty()
                val msg = if (saved.isEmpty()) "${prefix}Koi matching memory nahi mili." else prefix + saved.joinToString(" | ") { it.content }
                showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 4500L)
                if (speakStep) speakHindi(if (saved.isEmpty()) "Is baare mein koi memory nahi mili Sir." else "Ji Sir! Mujhe yaad hai: " + saved.first().content)
            }
            "delete_memory" -> {
                val q = d.query.ifEmpty { d.task }
                val rem = memoryDb?.deleteMatchingMemory(q)
                val msg = if (rem != null) "${prefix}Memory hata di: ${rem.content}" else "${prefix}Matching memory nahi mili."
                showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 3500L)
                if (speakStep) speakHindi(msg)
            }
            "call_contact" -> {
                val tgt = d.target.ifEmpty { d.query }
                val pair = if (tgt.replace(Regex("[^0-9+]"), "").length >= 10) {
                    tgt to tgt.replace(Regex("[^0-9+]"), "")
                } else {
                    lookupContactPhone(tgt)
                }
                if (pair != null) {
                    val out = AppLauncher.openDialer(this, pair.first, pair.second)
                    showPopup(out.popupTitle, prefix + out.popupText, autoHide = true, hideDelayMs = 3500L)
                    if (speakStep && out.speakText.isNotEmpty()) speakHindi(out.speakText)
                } else {
                    showPopup("Hinata Dialer", "${prefix}Contact nahi mila.", autoHide = true)
                    if (speakStep) speakHindi("Sir, contact nahi mila.")
                }
            }
            "copy_number" -> {
                val tgt = d.target.ifEmpty { d.query }
                val pair = lookupContactPhone(tgt)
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
                    val num = cursor.getString(1)?.replace(Regex("[\\s-]"), "")?.trim().orEmpty()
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
        showPopup("☀️ Morning Briefing", body, autoHide = true, hideDelayMs = 6500L)
        speakHindi(speech)
    }

    private fun showRemindersListPopup() {
        val items = HinataReminderManager.getUpcomingReminders(this)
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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
            setOnClickListener { removePopup(stopAudio = true) }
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
                val digits = callerNumber.replace(Regex("[^0-9]"), "")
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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
            setOnClickListener { removePopup(stopAudio = true) }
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
    }

    override fun onDestroy() {
        super.onDestroy()
        miniPlayer?.close()
        miniPlayer = null
        stopWakeWordStandby()
        mainHandler.removeCallbacks(gameBubbleDimRunnable)
        removePopup(stopAudio = true)
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        voiceHelper?.shutdown()
        bubbleView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
            bubbleView = null
        }
    }
}
