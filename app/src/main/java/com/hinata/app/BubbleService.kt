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
import android.provider.ContactsContract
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
        const val ACTION_EXECUTE_VOICE_CMD = "com.hinata.app.ACTION_EXECUTE_VOICE_CMD"
        const val ACTION_REMINDER_ALERT = "com.hinata.app.ACTION_REMINDER_ALERT"
        const val ACTION_MORNING_BRIEFING = "com.hinata.app.ACTION_MORNING_BRIEFING"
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
                        handleUniversalBubbleCommand(spoken)
                    } else {
                        showPopup("Hinata AI", "Kuch sunai nahi diya, fir bolein.", autoHide = true)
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
        return START_STICKY
    }

    private lateinit var windowManager: WindowManager
    private var bubbleView: ImageView? = null
    private var popupView: LinearLayout? = null
    private var popupTitleView: TextView? = null
    private var popupBodyView: TextView? = null
    private var voiceHelper: HinataVoiceHelper? = null
    private var memoryDb: HinataMemoryDb? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastCapturedScreenText: String = ""
    private var lastPartialText: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        voiceHelper = HinataVoiceHelper(this)
        memoryDb = HinataMemoryDb(this)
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
            showPopup("Screen Text (API Key Missing)", shortTxt, autoHide = true, hideDelayMs = 4000L)
            speakHindi(shortTxt)
            return
        }

        val waitMsg = when {
            customCommand.isNotBlank() -> "Sirf \"$customCommand\" dekh rahi hoon..."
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

    private fun handleUniversalBubbleCommand(raw: String) {
        val l = raw.lowercase().trim()
        // 0e. Persistent SQLite Memory ("yaad rakhna ...", "mere baare mein kya yaad hai")
        val wantsRecall = Regex("(kya\\s+yaad\\s+hai|yaad\\s+hai\\s+kya|memories|मेरी\\s+मेमोरी|क्या\\s+याद\\s+है)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsRecall) {
            val saved = memoryDb?.getRecentMemories(5).orEmpty()
            val msg = if (saved.isEmpty()) {
                "Abhi koi custom memory save nahi hai."
            } else {
                saved.joinToString(" | ") { it.content }
            }
            showPopup("🧠 Hinata Memory", msg, autoHide = true, hideDelayMs = 4500L)
            speakHindi(if (saved.isEmpty()) "Abhi mere paas koi save memory nahi hai Sir." else "Ji Sir! Mujhe yaad hai: " + saved.take(2).joinToString(", ") { it.content })
            return
        }
        val wantsSaveMem = Regex("(yaad\\s+rakhna|note\\s+rakhna|याद\\s+रखना)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            !Regex("(reminder|baje|kal|parso|monday|tuesday|wednesday|thursday|friday|saturday|sunday|मिनट|घंटे|बजे)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsSaveMem) {
            val fact = raw
                .replace(Regex("(hinata|heena|yaad\\s+rakhna|yaad\\s+rakh|ki|note\\s+rakhna)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|याद\\s+रखना|कि)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (fact.length >= 4) {
                memoryDb?.remember("preference", fact)
                val msg = "Memory save: $fact"
                showPopup("🧠 Saved to Memory", msg, autoHide = true, hideDelayMs = 3500L)
                speakHindi("Ji Sir! Maine yeh baat apni permanent memory mein save kar li hai.")
                return
            }
        }

        // 0d. Phone Dialer: Call Contact / Number (ACTION_DIAL) & Copy Number (from Contacts or active Dialer screen)
        val wantsCopyNum = Regex("(number|no\\.?|नंबर|फ़ोन\\s*नंबर)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(copy|batao|bata|nikalo|dikhao|कॉपी|बताओ|निकालो|दिखाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsCopyNum) {
            val nameQ = raw
                .replace(Regex("(hinata|heena|mere|mera|ka|ki|ke|iska|uska|is\\s+contact|phone|dialer|se|mein|number|no\\.?|copy|karo|kar|do|batao|bata|nikalo|dikhao|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरा|मेरे|का|की|के|इसका|उसका|फोन|डायलर|से|में|नंबर|कॉपी|करो|कर|दो|बताओ|निकालो|दिखाओ)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            val found: Pair<String, String>? = if (nameQ.length >= 2) {
                lookupContactPhone(nameQ)
            } else {
                // Read currently visible phone number from Dialer / Call Log screen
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
                return
            } else {
                val msg = "Number nahi mila — naam ya screen saaf rakhein."
                showPopup("Hinata Contacts", msg, autoHide = true, hideDelayMs = 3500L)
                speakHindi("Sir, mujhe woh number nahi mila. Naam thoda saaf boliye.")
                return
            }
        }

        val wantsCall = Regex("(call|phone|dial|कॉल|फोन|फ़ोन|डायल)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(karo|lagao|laga|kar|milo|milao|करो|लगाओ|लगा|मिलाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            !Regex("(reminder|रिमाइंडर|note|नोट)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsCall) {
            val rawDigits = raw.replace(Regex("[^0-9+]"), "")
            val targetName = raw
                .replace(Regex("(hinata|heena|ko|pe|par|call|phone|dial|karo|lagao|laga|kar|do|milo|milao|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|को|पे|पर|कॉल|फोन|फ़ोन|डायल|करो|लगाओ|लगा|दो|मिलाओ)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            val dialPair: Pair<String, String>? = when {
                rawDigits.length >= 10 -> rawDigits to rawDigits
                targetName.length >= 2 -> lookupContactPhone(targetName)
                else -> null
            }
            if (dialPair != null) {
                try {
                    val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(dialPair.second))).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(dialIntent)
                    val msg = "Dialer: ${dialPair.first} (${dialPair.second})"
                    showPopup("📞 Call Ready", msg, autoHide = true, hideDelayMs = 3500L)
                    speakHindi("Ji Sir! ${dialPair.first} ka number dialer mein laga diya hai.")
                    return
                } catch (_: Exception) {}
            } else {
                val msg = "Contact nahi mila — naam ya number bolein."
                showPopup("Hinata Dialer", msg, autoHide = true, hideDelayMs = 3200L)
                speakHindi("Sir, $targetName naam ka contact nahi mila.")
                return
            }
        }

        // 0a. Voice Reminder List & Delete ("mere reminders dikhao", "Monday wala reminder hata do")
        val wantsListReminders = Regex("(reminders?\\s*(dikhao|batao|list|show|kya\\s+hain)|kaun\\s*kaun\\s*se\\s*reminder|aaj\\s+ke\\s+reminder|रिमाइंडर\\s*(दिखाओ|बताओ|लिस्ट))", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsListReminders) {
            showRemindersListPopup()
            return
        }
        val wantsDeleteReminder = Regex("(reminder|रिमाइंडर)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(hata\\s*do|delete|remove|cancel|band\\s*karo|saaf\\s*karo|हटा\\s*दो|डिलीट|बंद\\s*करो|कैंसल)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsDeleteReminder) {
            if (Regex("(saare|sab|sabhi|all|सारे|सभी|सब)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
                val cnt = HinataReminderManager.clearAllReminders(this)
                val msg = if (cnt > 0) "$cnt reminders hata diye gaye." else "Koi pending reminder nahi tha."
                showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3000L)
                speakHindi(msg)
                return
            }
            val kw = raw
                .replace(Regex("(hinata|mere|mera|wala|wali|reminder|reminders|hata\\s*do|delete|remove|cancel|band\\s*karo|karo|do|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरा|मेरे|वाला|वाली|रिमाइंडर|हटा\\s*दो|डिलीट|कैंसल|बंद\\s*करो|करो|दो)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            val removed = HinataReminderManager.deleteMatching(this, kw)
            val msg = if (removed != null) "Hata diya: ${removed.title}" else "'$kw' naam ka reminder nahi mila."
            showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3500L)
            speakHindi(msg)
            return
        }

        // 0. Built-in Hinata Reminder System (NOT Alarm app!)
        val wantsReminder = Regex("(reminder|remind|yaad\\s*dila|yaad\\s*dilana|yaad\\s*rakh|रिमाइंडर|याद\\s*दिला)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsReminder) {
            val parsed = HinataReminderManager.parseNaturalReminder(raw)
            if (parsed != null) {
                val (triggerMs, taskTitle) = parsed
                HinataReminderManager.scheduleReminder(this, taskTitle, triggerMs)
                val whenStr = HinataReminderManager.formatReadableTime(triggerMs)
                val msg = "Reminder set: $taskTitle ($whenStr)"
                showPopup("Hinata Reminder", msg, autoHide = true, hideDelayMs = 4500L)
                speakHindi("Ji Sir! Maine apne reminder mein set kar diya hai: $taskTitle, $whenStr par. Main khud yaad dila dungi!")
                return
            } else {
                val msg = "Time bolein, jaise: kal 2:30 baje yaad dilana"
                showPopup("Hinata Reminder", msg, autoHide = true, hideDelayMs = 3800L)
                speakHindi("Sir, kripya time bhi bataiye, jaise kal 2:30 baje test ka yaad dilana.")
                return
            }
        }

        // 0b. Notes App Open + Auto-Type / Pre-fill Text
        val wantsNote = Regex("(note|notes|notepad|नोट|नोट्स|नोटपैड)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(likho|likh|save|type|write|banao|add|लिखो|लिख|सेव|टाइप|बनाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsNote) {
            val noteText = raw
                .replace(Regex("^.*?(?:likho|likh\\s+do|likh\\s+kar|type\\s+karke|write|save\\s+karo|mein\\s+likho|लिखो|लिख\\s+दो|टाइप\\s+करके|सेव\\s+करो)\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("(save\\s+karo|save\\s+kar\\s+do|सेव\\s+करो|सेव\\s+कर\\s+दो)$", RegexOption.IGNORE_CASE), "")
                .trim(' ', ':', ',', '-')
            if (noteText.isNotEmpty()) {
                // Always copy to clipboard as backup
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Hinata Note", noteText))
                } catch (_: Exception) {}
                // Try direct share/note intent into Keep or default Notes app first
                var opened = false
                try {
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, noteText)
                        setPackage("com.google.android.keep")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(sendIntent)
                    opened = true
                } catch (_: Exception) {}
                if (!opened) {
                    try {
                        val genericNote = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, noteText)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val chooser = Intent.createChooser(genericNote, "Save Note").apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(chooser)
                        opened = true
                    } catch (_: Exception) {}
                }
                if (opened) {
                    val msg = "Note taiyaar hai — bas Save dabayein."
                    showPopup("Hinata Notes", msg, autoHide = true, hideDelayMs = 3500L)
                    speakHindi("Ji Sir! Note mein text daal diya hai, bas Save daba dijiye.")
                    return
                }
            }
        }

        // 0c. Gallery / Google Photos Smart Visual Search
        val wantsPhotos = Regex("(gallery|photos|photo|pic|tasveer|गैलरी|फोटो|फ़ोटो|तस्वीर)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(dhundho|dhoondo|search|dikhao|find|wala|wali|ढूंढो|सर्च|दिखाओ|वाला|वाली)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsPhotos) {
            val pq = raw
                .replace(Regex("(hinata|heena|mere\\s+liye|tum|gallery|photos|photo|pic|tasveer|mein|me|jao|jakar|aur|aisa|waisa|wala|wali|dhundho|dhoondo|search|dikhao|find|karo|do|please|agar|nahi|hai|to|batao)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरे\\s+लिए|गैलरी|फोटो|फ़ोटो|तस्वीर|में|जाओ|जाकर|और|ऐसा|वैसा|वाला|वाली|ढूंढो|सर्च|दिखाओ|करो|दो|अगर|नहीं|है|तो|बताओ)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            val qUse = pq.ifEmpty { "recent" }
            try {
                val pIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://photos.google.com/search/" + Uri.encode(qUse))).apply {
                    setPackage("com.google.android.apps.photos")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(pIntent)
                val msg = "Google Photos mein '$qUse' search kiya."
                showPopup("Hinata Photos", msg, autoHide = true, hideDelayMs = 3500L)
                speakHindi("Ji Sir! Google Photos mein $qUse dhoond rahi hoon.")
                return
            } catch (_: Exception) {
                try {
                    val launch = packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
                        ?: packageManager.getLaunchIntentForPackage("com.coloros.gallery3d")
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                        val msg = "Gallery khol rahi hoon (search karein)."
                        showPopup("Hinata Photos", msg, autoHide = true, hideDelayMs = 3500L)
                        speakHindi("Ji Sir! Gallery khol di hai — kapde ya scene ke hisaab se Google Photos mein search karna sabse sahi rehta hai.")
                        return
                    }
                } catch (_: Exception) {}
            }
        }

        // Safety: Never automate payment or bank transactions
        if (Regex("(pay\\s+karo|paise\\s+bhejo|transfer\\s+karo|upi\\s+pin|send\\s+money|पैसे\\s+भेजो|पेमेंट\\s+करो)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
            val msg = "Safety rule: Payment sirf aap khud karein."
            showPopup("Hinata Safety", msg, autoHide = true, hideDelayMs = 3500L)
            speakHindi("Maaf kijiye Sir, safety ke liye main payment ya paise transfer nahi karti.")
            return
        }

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

        // 3. Google Search (only when Google is explicitly requested!)
        if (Regex("(google|गूगल)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            !Regex("(youtube|यूट्यूब|युट्यूब|युटुब|यूटुब|spotify|स्पॉटिफाई|jiocinema|hotstar|amazon|अमेजॉन|अमेज़ॉन|अमेजन|अमेज़न|flipkart|फ्लिपकार्ट|फ्लिपकार्ड|myntra|मिंत्रा|meesho|मीशो|maps|मैप्स|play\\s*store|प्ले\\s*स्टोर)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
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
                        showPopup("Hinata AI", msg, autoHide = true)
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
                        showPopup("Hinata AI", msg, autoHide = true)
                        speakHindi(msg)
                        return
                    }
                } catch (_: Exception) {}
            }
        }

        // 3c. Direct Shopping / App Product Search (Amazon, Flipkart, Myntra, Meesho, Play Store, Maps)
        // AND smart in-page search ("yahan se juta search karo") inside the currently open app!
        fun openAppProductSearch(pkg: String, deepUrl: String, label: String, q: String): Boolean {
            return try {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(deepUrl)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
                val msg = "$label par $q search kar rahi hoon."
                showPopup("Hinata AI", msg, autoHide = true)
                speakHindi(msg)
                true
            } catch (_: Exception) {
                try {
                    val launch = packageManager.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                        val msg = "$label khol rahi hoon."
                        showPopup("Hinata AI", msg, autoHide = true)
                        speakHindi(msg)
                        true
                    } else {
                        val web = Intent(Intent.ACTION_VIEW, Uri.parse(deepUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(web)
                        val msg = "$label par $q khol rahi hoon."
                        showPopup("Hinata AI", msg, autoHide = true)
                        speakHindi(msg)
                        true
                    }
                } catch (_: Exception) { false }
            }
        }

        fun extractProductQuery(src: String): String {
            return src
                .replace(Regex("(hinata|heena|mere\\s+liye|kya\\s+karo|tum|abhi|yahan\\s+se|yaha\\s+se|is\\s+page\\s+pe|is\\s+page\\s+par|yahan|amazon|flipkart|myntra|meesho|play\\s*store|playstore|maps|google\\s*maps|open|kholo|khol|jao|jakar|jaker|aur|pe|par|se|ka|ki|ke|ko|me|mein|koi|accha\\s+sa|acha\\s+sa|achha\\s+sa|good|best|product|search|dikhao|rakho|rakhiye|karke|karo|kar|do|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरे\\s+लिए|तुम|अभी|यहाँ\\s+से|यहां\\s+से|इस\\s+पेज\\s+पे|इस\\s+पेज\\s+पर|यहाँ|यहां|अमेजन|कनाडा|इनाता|इनता|हिंटा|अमेजॉन|अमेज़ॉन|अमेज़न|अमेज़ॉन|फ्लिपकार्ट|फ्लिपकार्ड|मिंत्रा|मीशो|प्ले\\s*स्टोर|मैप्स|ओपन|खोलो|खोल|जाओ|जाकर|और|पे|पर|से|का|की|के|को|में|कोई|अच्छा\\s+सा|बढ़िया|प्रोडक्ट|सर्च|दिखाओ|रखो|रखिए|करके|करो|कर|दो)"), " ")
                .replace(Regex("\\s+"), " ").trim()
        }

        val hasSearchIntent = Regex("(search|सर्च|dikhao|दिखाओ|dhundho|ढूंढो|dhoondo|find|karke\\s+rakho|करके\\s+रखो|रखो)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val hasHereIntent = Regex("(yahan\\s+se|yaha\\s+se|is\\s+page|यहाँ\\s+से|यहां\\s+से|इस\\s+पेज|isi\\s+app|इसी\\s+ऐप)", RegexOption.IGNORE_CASE).containsMatchIn(l)

        val shopTargets = listOf(
            Triple(Regex("(amazon|अमेजॉन|अमेज़ॉन|अमेजन|अमेज़न|अमेज़ॉन|अमज़ॉन|अमजॉन)", RegexOption.IGNORE_CASE), "in.amazon.mShop.android.shopping", "Amazon") to { q: String -> "https://www.amazon.in/s?k=" + Uri.encode(q) },
            Triple(Regex("(flipkart|फ्लिपकार्ट|फ्लिपकार्ड)", RegexOption.IGNORE_CASE), "com.flipkart.android", "Flipkart") to { q: String -> "https://www.flipkart.com/search?q=" + Uri.encode(q) },
            Triple(Regex("(myntra|मिंत्रा|मिंटरा|मंत्रा)", RegexOption.IGNORE_CASE), "com.myntra.android", "Myntra") to { q: String -> "https://www.myntra.com/" + Uri.encode(q.replace(" ", "-")) },
            Triple(Regex("(meesho|मीशो)", RegexOption.IGNORE_CASE), "com.meesho.supply", "Meesho") to { q: String -> "https://www.meesho.com/search?q=" + Uri.encode(q) },
            Triple(Regex("(play\\s*store|playstore|प्ले\\s*स्टोर)", RegexOption.IGNORE_CASE), "com.android.vending", "Play Store") to { q: String -> "market://search?q=" + Uri.encode(q) },
            Triple(Regex("(google\\s*maps|maps|मैप्स)", RegexOption.IGNORE_CASE), "com.google.android.apps.maps", "Maps") to { q: String -> "geo:0,0?q=" + Uri.encode(q) }
        )

        val wantsCart = Regex("(cart|add\\s*to\\s*cart|bucket|bag|कार्ट|ऐड\\s*टू\\s*कार्ट|एडमिट\\s*कार्ड|एक्टिव\\s*कार्ड|कार्ड)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val namedShop = shopTargets.firstOrNull { it.first.first.containsMatchIn(l) }
        if (namedShop != null) {
            val (pkg, label) = namedShop.first.second to namedShop.first.third
            if (wantsCart) {
                val cartUrl = when (pkg) {
                    "in.amazon.mShop.android.shopping" -> "https://www.amazon.in/gp/cart/view.html"
                    "com.flipkart.android" -> "https://www.flipkart.com/viewcart"
                    "com.myntra.android" -> "https://www.myntra.com/checkout/cart"
                    else -> ""
                }
                if (cartUrl.isNotEmpty()) {
                    try {
                        val ci = Intent(Intent.ACTION_VIEW, Uri.parse(cartUrl)).apply {
                            setPackage(pkg)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(ci)
                        val msg = "$label ka Cart khol rahi hoon."
                        showPopup("Hinata AI", msg, autoHide = true, hideDelayMs = 3500L)
                        speakHindi("Ji Sir! $label app ka cart khol rahi hoon.")
                        return
                    } catch (_: Exception) {}
                }
                // Guaranteed fallback: open NATIVE app directly (NEVER Chrome!)
                try {
                    val launch = packageManager.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                        val msg = "$label app khol diya — Cart check karein."
                        showPopup("Hinata AI", msg, autoHide = true, hideDelayMs = 3500L)
                        speakHindi("Ji Sir! $label app khol diya hai, upar Cart par tap karein.")
                        return
                    }
                } catch (_: Exception) {}
            }
            val q = extractProductQuery(raw)
            if (q.length >= 2) {
                if (openAppProductSearch(pkg, namedShop.second(q), label, q)) return
            } else {
                try {
                    val launch = packageManager.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                        val msg = "$label khol rahi hoon."
                        showPopup("Hinata AI", msg, autoHide = true)
                        speakHindi(msg)
                        return
                    }
                } catch (_: Exception) {}
            }
        }

        // If user is ALREADY inside a shopping/video app and says "yahan se X search karo" or "X search karo"
        if (hasHereIntent || (hasSearchIntent && !Regex("(google|गूगल)", RegexOption.IGNORE_CASE).containsMatchIn(l))) {
            val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
            val q = extractProductQuery(raw)
            if (q.length >= 2) {
                val fgShop = shopTargets.firstOrNull { it.first.second == fgPkg }
                if (fgShop != null) {
                    if (openAppProductSearch(fgShop.first.second, fgShop.second(q), fgShop.first.third, q)) return
                }
                if (fgPkg == "com.google.android.youtube") {
                    try {
                        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                            setPackage("com.google.android.youtube")
                            putExtra(SearchManager.QUERY, q)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(searchIntent)
                        val msg = "YouTube par $q search kar rahi hoon."
                        showPopup("Hinata AI", msg, autoHide = true)
                        speakHindi(msg)
                        return
                    } catch (_: Exception) {}
                }
                // Generic Accessibility in-app search bar fill + Enter for ANY other open app!
                if (HinataAccessibilityService.instance != null) {
                    HinataAccessibilityService.performInAppSearch(q) { ok, info ->
                        mainHandler.post {
                            showPopup("Hinata AI", info, autoHide = true)
                            if (ok) speakHindi("Search kar diya.")
                        }
                    }
                    return
                }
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
                            showPopup("Hinata AI", msg, autoHide = true)
                            speakHindi(msg)
                            return
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // 5. Smart Gemini Tool-Calling Brain (v11.0): handles ANY natural/mixed Hindi-English command!
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        if (apiKey.isNotEmpty()) {
            val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
            val memSum = memoryDb?.formatMemorySummary(5).orEmpty()
            showPopup("Hinata AI", "Samajh rahi hoon...", autoHide = true, hideDelayMs = 4000L)
            HinataToolRouter.routeAsync(apiKey, raw, fgPkg, memSum) { decision ->
                mainHandler.post {
                    if (decision == null) {
                        fallbackGoogleSearch(raw)
                    } else {
                        executeToolDecision(decision, raw)
                    }
                }
            }
            return
        }
        fallbackGoogleSearch(raw)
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
        mainHandler.removeCallbacks(autoHideRunnable)
        if (popupView != null && popupTitleView != null && popupBodyView != null) {
            try { popupView?.animate()?.cancel() } catch (_: Exception) {}
            popupView?.alpha = 1f
            popupBodyView?.text = bodyText
            if (autoHide) schedulePopupAutoHide(hideDelayMs)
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
        container.alpha = 0f
        popupView = container
        windowManager.addView(container, params)
        container.animate().alpha(1f).setDuration(140L).start()
        if (autoHide) schedulePopupAutoHide(hideDelayMs)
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
        try {
            val url = "https://www.google.com/search?q=" + Uri.encode(raw)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val msg = "Google par search kar rahi hoon."
            showPopup("Hinata AI", msg, autoHide = true)
            speakHindi(msg)
        } catch (_: Exception) {
            val msg = "App, reminder, call ya search bolein."
            showPopup("Hinata AI", msg, autoHide = true)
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

    private fun executeToolDecision(d: ToolDecision, raw: String) {
        when (d.action) {
            "list_reminders" -> showRemindersListPopup()
            "delete_reminder" -> {
                val kw = d.query.ifEmpty { d.task }
                val rem = HinataReminderManager.deleteMatching(this, kw)
                val msg = if (rem != null) "Hata diya: ${rem.title}" else "Reminder nahi mila."
                showPopup("Hinata Reminders", msg, autoHide = true, hideDelayMs = 3200L)
                speakHindi(msg)
            }
            "set_reminder" -> {
                val combine = "${d.whenText} ${d.task}".trim().ifEmpty { raw }
                val parsed = HinataReminderManager.parseNaturalReminder(combine)
                if (parsed != null) {
                    val (ms, t) = parsed
                    val finalTask = d.task.ifEmpty { t }
                    HinataReminderManager.scheduleReminder(this, finalTask, ms)
                    val whenStr = HinataReminderManager.formatReadableTime(ms)
                    showPopup("Hinata Reminder", "$finalTask ($whenStr)", autoHide = true, hideDelayMs = 4500L)
                    speakHindi("Ji Sir! Reminder set ho gaya: $finalTask, $whenStr par.")
                } else {
                    showPopup("Hinata Reminder", "Time thoda saaf bolein.", autoHide = true, hideDelayMs = 3200L)
                    speakHindi("Sir, kripya time bhi bataiye.")
                }
            }
            "save_memory" -> {
                val fact = d.task.ifEmpty { d.query.ifEmpty { raw } }
                memoryDb?.remember("preference", fact)
                showPopup("🧠 Memory Saved", fact, autoHide = true, hideDelayMs = 3500L)
                speakHindi("Ji Sir! Maine yeh apni permanent memory mein save kar liya hai.")
            }
            "call_contact" -> {
                val tgt = d.target.ifEmpty { d.query }
                val pair = if (tgt.replace(Regex("[^0-9+]"), "").length >= 10) {
                    tgt to tgt.replace(Regex("[^0-9+]"), "")
                } else {
                    lookupContactPhone(tgt)
                }
                if (pair != null) {
                    try {
                        startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(pair.second))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        showPopup("📞 Call Ready", "${pair.first} (${pair.second})", autoHide = true, hideDelayMs = 3500L)
                        speakHindi("Ji Sir! ${pair.first} ka number dialer mein laga diya hai.")
                    } catch (_: Exception) {
                        showPopup("Hinata Dialer", "Dialer open nahi hua.", autoHide = true)
                    }
                } else {
                    showPopup("Hinata Dialer", "Contact nahi mila.", autoHide = true)
                    speakHindi("Sir, contact nahi mila.")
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
                    showPopup("📋 Number Copied", "${pair.first} — ${pair.second}", autoHide = true, hideDelayMs = 4500L)
                    speakHindi("Ji Sir! ${pair.first} ka number copy kar diya hai: ${pair.second}.")
                } else {
                    showPopup("Hinata Contacts", "Number nahi mila.", autoHide = true)
                    speakHindi("Sir, number nahi mila.")
                }
            }
            "create_note" -> {
                val txt = d.task.ifEmpty { d.query }
                if (txt.isNotEmpty()) {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Hinata Note", txt))
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, txt)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(Intent.createChooser(sendIntent, "Save Note").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        showPopup("Hinata Notes", "Note taiyaar hai — Save dabayein.", autoHide = true, hideDelayMs = 3500L)
                        speakHindi("Ji Sir! Note mein text daal diya hai, bas Save daba dijiye.")
                    } catch (_: Exception) {}
                }
            }
            "search_in_app" -> {
                val app = d.appName.lowercase()
                val q = d.query.ifEmpty { raw }
                val targetPair: Pair<String, String>? = when {
                    app.contains("amazon") -> "in.amazon.mShop.android.shopping" to ("https://www.amazon.in/s?k=" + Uri.encode(q))
                    app.contains("flipkart") -> "com.flipkart.android" to ("https://www.flipkart.com/search?q=" + Uri.encode(q))
                    app.contains("myntra") -> "com.myntra.android" to ("https://www.myntra.com/" + Uri.encode(q.replace(" ", "-")))
                    app.contains("meesho") -> "com.meesho.supply" to ("https://www.meesho.com/search?q=" + Uri.encode(q))
                    app.contains("play") -> "com.android.vending" to ("market://search?q=" + Uri.encode(q))
                    app.contains("map") -> "com.google.android.apps.maps" to ("geo:0,0?q=" + Uri.encode(q))
                    else -> null
                }
                if (targetPair != null) {
                    try {
                        val i = Intent(Intent.ACTION_VIEW, Uri.parse(targetPair.second)).apply {
                            setPackage(targetPair.first)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(i)
                        showPopup("Hinata AI", "$app par '$q' search kiya.", autoHide = true)
                        speakHindi("Ji Sir! $q search kar rahi hoon.")
                        verifyAppOpened(targetPair.first, app)
                    } catch (_: Exception) {
                        fallbackGoogleSearch(q)
                    }
                } else if (HinataAccessibilityService.instance != null) {
                    HinataAccessibilityService.performInAppSearch(q) { ok, info ->
                        mainHandler.post {
                            showPopup("Hinata AI", info, autoHide = true)
                            if (ok) speakHindi("Search kar diya.")
                        }
                    }
                } else {
                    fallbackGoogleSearch(q)
                }
            }
            "open_app" -> {
                val app = d.appName.lowercase()
                try {
                    val pmIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
                    val match = packageManager.queryIntentActivities(pmIntent, 0).firstOrNull {
                        it.loadLabel(packageManager).toString().lowercase().contains(app)
                    }
                    if (match != null) {
                        val pkg = match.activityInfo.packageName
                        val launch = packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(launch)
                            val label = match.loadLabel(packageManager).toString()
                            showPopup("Hinata AI", "$label khol rahi hoon.", autoHide = true)
                            speakHindi("$label khol rahi hoon.")
                            verifyAppOpened(pkg, label)
                            return
                        }
                    }
                } catch (_: Exception) {}
                showPopup("Hinata AI", "'$app' app nahi mila.", autoHide = true)
                speakHindi("Sir, $app app phone par nahi mila.")
            }
            "search_photos" -> {
                val q = d.query.ifEmpty { raw }
                try {
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://photos.google.com/search/" + Uri.encode(q))).apply {
                        setPackage("com.google.android.apps.photos")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                    showPopup("Hinata Photos", "Google Photos: '$q'", autoHide = true, hideDelayMs = 3500L)
                    speakHindi("Ji Sir! Google Photos mein $q dhoond rahi hoon.")
                } catch (_: Exception) {
                    showPopup("Hinata Photos", "Google Photos nahi khula.", autoHide = true)
                }
            }
            "answer_only" -> {
                val reply = d.replyHinglish.ifEmpty { "Ji Sir! Samajh gayi." }
                showPopup("Hinata AI", reply, autoHide = true, hideDelayMs = 4500L)
                speakHindi(reply)
            }
            else -> fallbackGoogleSearch(d.query.ifEmpty { raw })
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
        removePopup(stopAudio = true)
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        voiceHelper?.shutdown()
        bubbleView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
            bubbleView = null
        }
    }
}
