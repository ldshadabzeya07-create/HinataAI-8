package com.hinata.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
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
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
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
    private var bubbleView: ImageView? = null
    private var popupView: LinearLayout? = null
    private var popupTitleView: TextView? = null
    private var popupBodyView: TextView? = null
    private var voiceHelper: HinataVoiceHelper? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastCapturedScreenText: String = ""
    private var lastPartialText: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        voiceHelper = HinataVoiceHelper(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        showFloatingBubble()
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
        startForeground(1001, notif)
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
        val params = WindowManager.LayoutParams(
            dp(44), dp(44),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(220)
        }

        val bubble = ImageView(this).apply {
            setImageResource(R.drawable.bubble_web_icon)
            scaleType = ImageView.ScaleType.CENTER_CROP
            elevation = 12f
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        params.x = initX + dx.toInt()
                        params.y = initY + dy.toInt()
                        try { windowManager.updateViewLayout(bubble, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.rawX - touchX) < 12 && abs(event.rawY - touchY) < 12) {
                        onBubbleTapped()
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = bubble
        windowManager.addView(bubble, params)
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
            showPopup("Screen Text (API Key Missing)", shortTxt)
            speakHindi(shortTxt)
            return
        }

        val waitMsg = when {
            customCommand.isNotBlank() -> "Sirf \"$customCommand\" dekh rahi hoon..."
            isOwner -> "Main padh rahi hoon..."
            else -> "Main padh rahi hoon..."
        }
        showPopup("Hinata AI", waitMsg)

        thread {
            val summary = callGeminiSummary(apiKey, screenTxt, isOwner, customCommand)
            mainHandler.post {
                val title = if (customCommand.isNotBlank()) "Hinata • Focused Read" else "Hinata • Screen Summary"
                showPopup(title, summary)
                speakHindi(summary)
            }
        }
    }

    private fun startVoiceCommandForScreen() {
        stopSpeaking()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showPopup("Hinata AI", "Phone par voice command available nahi hai.", autoHide = true)
            return
        }
        mainHandler.post {
            try {
                lastPartialText = ""
                speechRecognizer?.destroy()
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            showPopup("Hinata AI", "Sun rahi hoon... boliye")
                        }
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {
                            showPopup("Hinata AI", "Samajh rahi hoon...")
                        }
                        override fun onError(error: Int) {
                            if (lastPartialText.isNotBlank() &&
                                (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                                val recovered = lastPartialText
                                lastPartialText = ""
                                handleUniversalBubbleCommand(recovered)
                                return
                            }
                            val hint = when (error) {
                                SpeechRecognizer.ERROR_AUDIO -> "Mic audio blocked (err 3)"
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission off (err 9)"
                                SpeechRecognizer.ERROR_NO_MATCH -> "Awaz saaf nahi aayi, fir bolein"
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Kuch sunai nahi diya, fir bolein"
                                else -> "Mic error ($error), fir try karein"
                            }
                            showPopup("Hinata AI", hint, autoHide = true)
                        }
                        override fun onResults(results: Bundle?) {
                            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val spoken = list?.firstOrNull()?.trim().orEmpty().ifBlank { lastPartialText }
                            lastPartialText = ""
                            if (spoken.isNotEmpty()) {
                                handleUniversalBubbleCommand(spoken)
                            } else {
                                showPopup("Hinata AI", "Kuch sunai nahi diya, fir bolein.", autoHide = true)
                            }
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()?.trim().orEmpty()
                            if (partial.isNotEmpty()) {
                                lastPartialText = partial
                                showPopup("Hinata AI", "Sun rahi hoon: $partial")
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2500L)
                }
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
                showPopup("Hinata AI", "Mic start nahi hua, permission check karein.", autoHide = true)
            }
        }
    }

    private fun handleUniversalBubbleCommand(raw: String) {
        val l = raw.lowercase().trim()
        // 1. Alarm
        if (l.contains("alarm") || l.contains("अलार्म")) {
            val tm = Regex("(\\d{1,2})(?:[:.](\\d{2}))?").find(raw)
            if (tm != null) {
                var h = tm.groupValues[1].toIntOrNull() ?: 7
                val m = tm.groupValues[2].toIntOrNull() ?: 0
                val isPm = Regex("(pm|shaam|sham|raat|dopahar|शाम|रात|दोपहर)", RegexOption.IGNORE_CASE).containsMatchIn(l)
                val isAm = Regex("(am|subah|सुबह|सवेरे)", RegexOption.IGNORE_CASE).containsMatchIn(l)
                if (isPm && h < 12) h += 12
                if (isAm && h == 12) h = 0
                try {
                    val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, h.coerceIn(0, 23))
                        putExtra(AlarmClock.EXTRA_MINUTES, m.coerceIn(0, 59))
                        putExtra(AlarmClock.EXTRA_MESSAGE, "Hinata Alarm")
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                    val ampm = if (h >= 12) "PM" else "AM"
                    val h12 = if (h % 12 == 0) 12 else h % 12
                    val msg = "Alarm ${h12}:${"%02d".format(m)} $ampm set ho gaya."
                    showPopup("Hinata AI", msg, autoHide = true)
                    speakHindi(msg)
                    return
                } catch (_: Exception) {}
            }
        }

        // 2. Timer
        if (l.contains("timer") || l.contains("टाइमर")) {
            val tm = Regex("(\\d+)").find(raw)
            if (tm != null) {
                val v = tm.groupValues[1].toIntOrNull() ?: 1
                val secs = when {
                    Regex("(hour|ghante|घंटे|घंटा)", RegexOption.IGNORE_CASE).containsMatchIn(l) -> v * 3600
                    Regex("(sec|second|सेकंड)", RegexOption.IGNORE_CASE).containsMatchIn(l) -> v
                    else -> v * 60
                }
                try {
                    val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, secs.coerceAtLeast(1))
                        putExtra(AlarmClock.EXTRA_MESSAGE, "Hinata Timer")
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                    val msg = "Timer set ho gaya."
                    showPopup("Hinata AI", msg, autoHide = true)
                    speakHindi(msg)
                    return
                } catch (_: Exception) {}
            }
        }

        // 3. Google Search
        if (Regex("(google|गूगल|search|सर्च)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            !Regex("(youtube|यूट्यूब|युट्यूब|युटुब|यूटुब|spotify|स्पॉटिफाई|jiocinema|hotstar)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
            val q = raw
                .replace(Regex("(hinata|हिनाता|हीनता|google|गूगल|pe|par|पर|mein|में|search|सर्च|karo|करो|kar|do|दो|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (q.isNotEmpty()) {
                try {
                    val url = "https://www.google.com/search?q=" + Uri.encode(q)
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    val msg = "Google par \"$q\" search kar rahi hoon."
                    showPopup("Hinata AI", msg, autoHide = true)
                    speakHindi(msg)
                    return
                } catch (_: Exception) {}
            }
        }

        // 3b. Direct YouTube App Launch / Search (NEVER opens Chrome!)
        if (Regex("(youtube|youtub|utube|यूट्यूब|युट्यूब|युटुब|यूटुब|यू\\s*ट्यूब)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
            val q = raw
                .replace(Regex("(hinata|heena|youtube|youtub|utube|open|kholo|khol|on|karo|kar|karke|pe|par|se|ka|ki|ke|ko|me|mein|play|chalao|chala|bajao|gaana|gana|song|video|videos|please|search|dikhao)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|यूट्यूब|युट्यूब|युटुब|यूटुब|यू\\s*ट्यूब|ओपन|खोलो|खोल|ऑन|करके|करो|कर|पे|पर|में|को|का|की|के|से|वीडियो|विडियो|गाना|गीत|सॉन्ग|प्ले|चलाओ|चला|बजाओ|सर्च|दिखाओ|दो)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            try {
                if (q.isNotEmpty()) {
                    val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                        setPackage("com.google.android.youtube")
                        putExtra(SearchManager.QUERY, q)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(searchIntent)
                    val msg = "YouTube par $q khol rahi hoon."
                    showPopup("Hinata AI", msg, autoHide = true)
                    speakHindi(msg)
                    return
                } else {
                    val launch = packageManager.getLaunchIntentForPackage("com.google.android.youtube")
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                        val msg = "YouTube app khol rahi hoon."
                        showPopup("Hinata AI", msg)
                        speakHindi(msg)
                        return
                    }
                }
            } catch (_: Exception) {
                try {
                    val launch = packageManager.getLaunchIntentForPackage("com.google.android.youtube")
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                        val msg = "YouTube app khol rahi hoon."
                        showPopup("Hinata AI", msg)
                        speakHindi(msg)
                        return
                    }
                } catch (_: Exception) {}
            }
        }

        // 4. Open Spotify / JioCinema / Hotstar / WhatsApp / Instagram / UPI / Chrome / any installed app
        val openHints = listOf(
            "spotify" to "com.spotify.music",
            "स्पॉटिफाई" to "com.spotify.music",
            "स्पाटिफाई" to "com.spotify.music",
            "whatsapp" to "com.whatsapp",
            "व्हाट्सएप" to "com.whatsapp",
            "वॉट्सएप" to "com.whatsapp",
            "instagram" to "com.instagram.android",
            "इंस्टाग्राम" to "com.instagram.android",
            "jiocinema" to "com.jio.media.ondemand",
            "jio cinema" to "com.jio.media.ondemand",
            "जियो सिनेमा" to "com.jio.media.ondemand",
            "hotstar" to "in.startv.hotstar",
            "हॉटस्टार" to "in.startv.hotstar",
            "netflix" to "com.netflix.mediaclient",
            "नेटफ्लिक्स" to "com.netflix.mediaclient",
            "chrome" to "com.android.chrome",
            "क्रोम" to "com.android.chrome",
            "telegram" to "org.telegram.messenger",
            "टेलीग्राम" to "org.telegram.messenger",
            "facebook" to "com.facebook.katana",
            "google pay" to "com.google.android.apps.nbu.paisa.user",
            "gpay" to "com.google.android.apps.nbu.paisa.user",
            "गूगल पे" to "com.google.android.apps.nbu.paisa.user",
            "phonepe" to "com.phonepe.app",
            "फोनपे" to "com.phonepe.app",
            "paytm" to "net.one97.paytm",
            "पेटीएम" to "net.one97.paytm"
        )
        val hit = openHints.firstOrNull { l.contains(it.first) }
        if (hit != null) {
            try {
                val launch = packageManager.getLaunchIntentForPackage(hit.second)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                    val msg = "${hit.first} khol rahi hoon."
                    showPopup("Hinata AI", msg, autoHide = true)
                    speakHindi(msg)
                    return
                }
            } catch (_: Exception) {}
        }
        val wantsOpen = Regex("(open|kholo|खोलो|खोल|ओपन|play|प्ले|chalao|चलाओ|bajao|बजाओ|on karo|चला)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsOpen) {
            if (l.contains("setting") || l.contains("सेटिंग")) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    showPopup("Hinata AI", "Settings khol rahi hoon.", autoHide = true)
                    return
                } catch (_: Exception) {}
            }
            // Scan all installed launchable apps dynamically before falling back to Chrome
            val strippedName = l
                .replace(Regex("(hinata|open|kholo|khol|on karo|karo|app|ऐप|ओपन|खोलो|खोल)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (strippedName.length >= 3) {
                try {
                    val pmIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
                    val resolved = packageManager.queryIntentActivities(pmIntent, 0)
                    val match = resolved.firstOrNull {
                        it.loadLabel(packageManager).toString().lowercase().contains(strippedName)
                    }
                    if (match != null) {
                        val pkg = match.activityInfo.packageName
                        val launch = packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(launch)
                            val label = match.loadLabel(packageManager).toString()
                            val msg = "$label khol rahi hoon."
                            showPopup("Hinata AI", msg)
                            speakHindi(msg)
                            return
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // 5. Fallback: Google search anything else the user asked
        try {
            val url = "https://www.google.com/search?q=" + Uri.encode(raw)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val msg = "Google par search kar rahi hoon."
            showPopup("Hinata AI", msg, autoHide = true)
            speakHindi(msg)
        } catch (_: Exception) {
            val msg = "App, alarm, timer ya Google search bolein."
            showPopup("Hinata AI", msg, autoHide = true)
            speakHindi(msg)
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
        removePopup(stopAudio = false)
    }

    private fun schedulePopupAutoHide(delayMs: Long = 2600L) {
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, delayMs)
    }

    private fun showPopup(title: String, bodyText: String, autoHide: Boolean = false) {
        mainHandler.removeCallbacks(autoHideRunnable)
        if (popupView != null && popupTitleView != null && popupBodyView != null) {
            popupBodyView?.text = bodyText
            if (autoHide) schedulePopupAutoHide()
            return
        }
        removePopup(stopAudio = false)
        val params = WindowManager.LayoutParams(
            dp(268),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(44)
        }

        val cardBg = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(Color.parseColor("#E6130D26"))
            setStroke(dp(1), Color.parseColor("#7C3AED"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        val cmdBtn = TextView(this).apply {
            text = "🎙️"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#6D28D9"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener { startVoiceCommandForScreen() }
        }

        val titleView = TextView(this).apply {
            text = title
            visibility = android.view.View.GONE
        }

        val bodyView = TextView(this).apply {
            text = bodyText
            textSize = 12.5f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(6)
            }
        }

        val cornerCloseBtn = TextView(this).apply {
            text = "✕"
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#BE123C"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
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
        popupView = container
        windowManager.addView(container, params)
        if (autoHide) schedulePopupAutoHide()
    }

    private fun removePopup(stopAudio: Boolean = true) {
        mainHandler.removeCallbacks(autoHideRunnable)
        if (stopAudio) stopSpeaking()
        popupView?.let {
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
        removePopup(stopAudio = true)
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        voiceHelper?.shutdown()
        bubbleView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
            bubbleView = null
        }
    }
}
