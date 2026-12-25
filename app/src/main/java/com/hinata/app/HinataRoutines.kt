package com.hinata.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

data class RoutineOutcome(
    val title: String,
    val popupText: String,
    val speakText: String
)

/**
 * Hinata v30.0 Local Routine Engine (Antigravity-style reusable skills).
 * Runs multi-step workflows locally with zero network latency and zero main-thread blocking.
 */
object HinataRoutines {

    private const val PREFS_NAME = "hinata_prefs"
    private const val KEY_DEF_ALARM_H = "default_morning_alarm_hour"
    private const val KEY_DEF_ALARM_M = "default_morning_alarm_minute"

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val GOOD_NIGHT_REGEX = Regex(
        "(good\\s*night|गुड\\s*नाइट(\\s*रूटीन)?|sone\\s*ja\\s*raha|sone\\s*ja\\s*rahi|सोने\\s*जा\\s*रहा(\\s*हूं|\\s*हूँ)?|सोने\\s*जा\\s*रही(\\s*हूं|\\s*हूँ)?|night\\s*routine|sleep\\s*routine)",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_LOCK_ONLY_RX = Regex(
        "(screen\\s*lock|phone\\s*lock|screen\\s*band|phone\\s*band|lock\\s*kar|स्क्रीन\\s*लॉक|फोन\\s*लॉक|स्क्रीन\\s*बंद|फोन\\s*बंद)",
        RegexOption.IGNORE_CASE
    )
    private val MORNING_BRIEF_REGEX = Regex(
        "(?:^|\\b)(morning\\s*brief(?:ing)?|subah\\s*k[aei]\\s*brief(?:ing)?|good\\s*morning\\s*brief(?:ing)?|मॉर्निंग\\s*ब्रीफ|सुबह\\s*क[ाेी]\\s*ब्रीफ)(?:\\b|$)",
        RegexOption.IGNORE_CASE
    )
    private val FOCUS_MODE_REGEX = Regex(
        "(focus\\s*mode|study\\s*mode|padhai\\s*mode|padhai\\s*(?:shuru|start)(?:\\s*karo)?|study\\s*(?:shuru|start)(?:\\s*karo)?|पढ़ाई\\s*(?:मोड|शुरू(?:\\s*करो)?)|फोकस\\s*मोड|स्टडी\\s*(?:मोड|शुरू(?:\\s*करो)?))",
        RegexOption.IGNORE_CASE
    )
    private val DEFAULT_ALARM_SET_REGEX = Regex(
        "(default\\s*(morning\\s*)?alarm|morning\\s*alarm\\s*default|सुबह\\s*का\\s*डिफ़ॉल्ट\\s*अलार्म)",
        RegexOption.IGNORE_CASE
    )
    private val ALARM_EXPLICIT_TIME_REGEX = Regex(
        "(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|baje|बजे)",
        RegexOption.IGNORE_CASE
    )
    private val ALARM_KEYWORD_TIME_REGEX = Regex(
        "(?:alarm|अलार्म|subah|सुबह|utha|उठा)\\s*(?:ka|के|के\\s*लिए|for|at)?\\s*(\\d{1,2})(?:[:.](\\d{2}))?(?!\\s*(?:min|minute|minutes|मिनट|ghant|घंट|hr|hour))",
        RegexOption.IGNORE_CASE
    )
    private val DURATION_REGEX = Regex(
        "(\\d{1,3})\\s*(ghante|ghanta|hour|hours|hr|hrs|घंटे|घंटा|घन्टे|minute|minutes|min|mins|मिनट|मीनिट|sec|second|seconds|सेकंड)",
        RegexOption.IGNORE_CASE
    )
    private val HALF_HOUR_REGEX = Regex("(aadha\\s*ghanta|half\\s*hour|आधा\\s*घंटा)", RegexOption.IGNORE_CASE)
    private val ONE_HOUR_REGEX = Regex("(ek\\s*ghante|ek\\s*ghanta|one\\s*hour|एक\\s*घंटे|एक\\s*घंटा)", RegexOption.IGNORE_CASE)
    private val PM_HINT_REGEX = Regex("(pm|shaam|sham|raat|dopahar|शाम|रात|दोपहर)", RegexOption.IGNORE_CASE)
    private val AM_HINT_REGEX = Regex("(am|subah|savere|सुबह|सवेरे)", RegexOption.IGNORE_CASE)

    fun parseRoutineCommand(raw: String): ParsedCommand? {
        val l = raw.lowercase().trim()
        if (l.isEmpty()) return null

        if (DEFAULT_ALARM_SET_REGEX.containsMatchIn(l)) {
            val pair = extractAlarmTime(raw, l)
            if (pair != null) {
                return ParsedCommand.SetDefaultMorningAlarm(pair.first, pair.second)
            }
        }

        if (MORNING_BRIEF_REGEX.containsMatchIn(l)) {
            return ParsedCommand.MorningBriefRoutine
        }

        if (GOOD_NIGHT_REGEX.containsMatchIn(l)) {
            val alarmPair = extractAlarmTime(raw, l)
            val sleepMins = extractMinutes(l, defaultMinutes = 15).coerceIn(1, 240)
            return ParsedCommand.GoodNightRoutine(
                alarmHour = alarmPair?.first,
                alarmMinute = alarmPair?.second,
                sleepMinutes = sleepMins,
                raw = raw
            )
        }

        if (FOCUS_MODE_REGEX.containsMatchIn(l)) {
            val timerSecs = extractSeconds(l)
            return ParsedCommand.FocusModeRoutine(timerSeconds = timerSecs, raw = raw)
        }

        return null
    }

    private val ALARM_ANYWHERE_TIME_REGEX = Regex(
        "(\\d{1,2})(?:[:.](\\d{2}))?(?!\\s*(?:min|minute|minutes|मिनट|ghant|घंट|hr|hour))",
        RegexOption.IGNORE_CASE
    )
    private val ALARM_HINT_REGEX = Regex("(alarm|अलार्म|utha|उठा)", RegexOption.IGNORE_CASE)

    private fun extractAlarmTime(raw: String, lower: String): Pair<Int, Int>? {
        val m = ALARM_EXPLICIT_TIME_REGEX.find(raw)
            ?: ALARM_KEYWORD_TIME_REGEX.find(raw)
            ?: (if (ALARM_HINT_REGEX.containsMatchIn(lower)) ALARM_ANYWHERE_TIME_REGEX.find(raw) else null)
            ?: return null
        var h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val suffix = if (m.groupValues.size > 3) m.groupValues[3].lowercase() else ""
        val isPm = suffix.contains("pm") || suffix.contains("p.m") || PM_HINT_REGEX.containsMatchIn(lower)
        val isAm = suffix.contains("am") || suffix.contains("a.m") || AM_HINT_REGEX.containsMatchIn(lower)
        if (isPm && h < 12) h += 12
        if (isAm && h == 12) h = 0
        return h.coerceIn(0, 23) to min.coerceIn(0, 59)
    }

    private fun extractMinutes(lower: String, defaultMinutes: Int): Int {
        val dm = DURATION_REGEX.find(lower)
        if (dm != null) {
            val v = dm.groupValues[1].toIntOrNull() ?: defaultMinutes
            val u = dm.groupValues[2].lowercase()
            return when {
                u.contains("ghant") || u.contains("hour") || u == "hr" || u == "hrs" || u.contains("घंट") || u.contains("घन्टे") -> v * 60
                u.contains("sec") || u.contains("सेकंड") -> (v / 60).coerceAtLeast(1)
                else -> v
            }
        }
        if (HALF_HOUR_REGEX.containsMatchIn(lower)) return 30
        if (ONE_HOUR_REGEX.containsMatchIn(lower)) return 60
        return defaultMinutes
    }

    private fun extractSeconds(lower: String): Int {
        val dm = DURATION_REGEX.find(lower)
        if (dm != null) {
            val v = dm.groupValues[1].toIntOrNull() ?: 0
            if (v <= 0) return 0
            val u = dm.groupValues[2].lowercase()
            return when {
                u.contains("ghant") || u.contains("hour") || u == "hr" || u == "hrs" || u.contains("घंट") || u.contains("घन्टे") -> v * 3600
                u.contains("sec") || u.contains("सेकंड") -> v
                else -> v * 60
            }
        }
        if (HALF_HOUR_REGEX.containsMatchIn(lower)) return 1800
        if (ONE_HOUR_REGEX.containsMatchIn(lower)) return 3600
        return 0
    }

    fun saveDefaultMorningAlarm(context: Context, hour: Int, minute: Int) {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_DEF_ALARM_H, h)
            .putInt(KEY_DEF_ALARM_M, m)
            .apply()
    }

    fun getDefaultMorningAlarm(context: Context): Pair<Int, Int>? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val h = prefs.getInt(KEY_DEF_ALARM_H, -1)
        val m = prefs.getInt(KEY_DEF_ALARM_M, -1)
        return if (h in 0..23 && m in 0..59) (h to m) else null
    }

    fun formatTime12h(hour: Int, minute: Int): String {
        val ampm = if (hour >= 12) "PM" else "AM"
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        return "${h12}:${"%02d".format(minute)} $ampm"
    }

    fun buildMorningBriefAsync(
        context: Context,
        onComplete: (RoutineOutcome) -> Unit
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val istTz = TimeZone.getTimeZone("Asia/Kolkata")
            val now = Date()
            val timeStr = SimpleDateFormat("h:mm a", Locale.ENGLISH).apply { timeZone = istTz }.format(now)
            val dateStr = SimpleDateFormat("EEEE, d MMM yyyy", Locale.ENGLISH).apply { timeZone = istTz }.format(now)
            val batt = HinataBatteryMonitor.getBatteryCompactText(appCtx)

            val freshCached = HinataFinanceNewsManager.getCachedHeadlines(appCtx, allowStale = false).take(3)
            val headlines = if (freshCached.isNotEmpty()) {
                freshCached
            } else {
                HinataFinanceNewsManager.fetchHeadlinesBlocking(appCtx, forceRefresh = false, maxWallMs = 4200L).take(3)
            }
            val creator = HinataMemoryDb.isCreatorUnlocked(appCtx)
            val greet = if (creator) "Good morning LD Sir!" else "Morning Brief ready!"

            val popupText = buildString {
                append("🕒 $dateStr • $timeStr IST\n")
                append("🔋 Battery: $batt\n")
                if (headlines.isNotEmpty()) {
                    append("📈 Top Finance Updates:\n")
                    headlines.forEachIndexed { idx, h ->
                        append("${idx + 1}. ${h.title} (${h.source})\n")
                    }
                } else {
                    append("📈 Finance News: Offline (cached headlines unavailable)")
                }
            }.trim()

            val speakText = buildString {
                append("$greet Abhi IST time $timeStr hai, aur phone ki battery $batt hai. ")
                if (headlines.isNotEmpty()) {
                    append("Aaj ki top ${headlines.size} finance headlines: ")
                    headlines.forEachIndexed { idx, h ->
                        append("${idx + 1}, ${h.source} ke mutabik ${h.title}. ")
                    }
                } else {
                    append("Abhi live finance headlines offline hain.")
                }
            }.trim()

            mainHandler.post {
                onComplete(
                    RoutineOutcome(
                        title = "☀️ Morning Brief",
                        popupText = popupText,
                        speakText = speakText
                    )
                )
            }
        }
    }

    fun runGoodNightRoutineAsync(
        context: Context,
        memoryDb: HinataMemoryDb?,
        alarmHour: Int?,
        alarmMinute: Int?,
        sleepMinutes: Int = 15,
        inGame: Boolean = false,
        rawCommand: String = "",
        onMusicAutoStopped: ((String) -> Unit)? = null,
        onComplete: (RoutineOutcome) -> Unit
    ) {
        val appCtx = context.applicationContext
        val db = memoryDb ?: HinataMemoryDb(appCtx)
        bgExecutor.execute {
            val resolvedAlarm = if (alarmHour != null && alarmMinute != null) {
                alarmHour.coerceIn(0, 23) to alarmMinute.coerceIn(0, 59)
            } else {
                null
            }

            // 1. Save today's quick daily journal note in HinataMemoryDb cleanly
            val journalText = db.buildTodayJournalText()
            db.rememberWithStatus("daily_journal", journalText)

            // 2. If local music IS already playing, set a clean sleep timer (default 15 min, NO forced screen lock unless asked!)
            val mins = sleepMinutes.coerceIn(1, 240)
            val explicitLock = rawCommand.isNotBlank() && EXPLICIT_LOCK_ONLY_RX.containsMatchIn(rawCommand)
            val timerApplied = if (HinataMusicPlayer.isPlaying()) {
                HinataMusicPlayer.applySleepTimerToCurrentPlayback(
                    minutes = mins,
                    lockScreenOnEnd = explicitLock,
                    onFinishedCallback = onMusicAutoStopped
                )
            } else {
                false
            }

            // 3. Confirm tomorrow's Daily Finance Brief time (defaults to 8:30 AM IST)
            HinataFinanceScheduler.ensureScheduled(appCtx)
            val briefHour = HinataFinanceScheduler.getHour(appCtx)
            val briefMin = HinataFinanceScheduler.getMinute(appCtx)
            val briefTimeStr = formatTime12h(briefHour, briefMin)
            val briefEnabled = HinataFinanceScheduler.isEnabled(appCtx)
            val creator = HinataMemoryDb.isCreatorUnlocked(appCtx)

            mainHandler.post {
                var alarmNote = ""
                if (resolvedAlarm != null) {
                    val (ah, am) = resolvedAlarm
                    val timeStr = formatTime12h(ah, am)
                    if (inGame) {
                        val cal = Calendar.getInstance().apply {
                            set(Calendar.HOUR_OF_DAY, ah)
                            set(Calendar.MINUTE, am)
                            set(Calendar.SECOND, 0)
                            set(Calendar.MILLISECOND, 0)
                            if (timeInMillis <= System.currentTimeMillis() + 5000L) {
                                add(Calendar.DAY_OF_YEAR, 1)
                            }
                        }
                        HinataReminderManager.scheduleReminder(appCtx, "Morning Alarm $timeStr", cal.timeInMillis)
                        alarmNote = "Alarm $timeStr set"
                    } else {
                        val out = AppLauncher.setAlarm(appCtx, ah, am)
                        if (out.ok) {
                            alarmNote = "Alarm $timeStr set"
                        } else {
                            val cal = Calendar.getInstance().apply {
                                set(Calendar.HOUR_OF_DAY, ah)
                                set(Calendar.MINUTE, am)
                                set(Calendar.SECOND, 0)
                                set(Calendar.MILLISECOND, 0)
                                if (timeInMillis <= System.currentTimeMillis() + 5000L) {
                                    add(Calendar.DAY_OF_YEAR, 1)
                                }
                            }
                            HinataReminderManager.scheduleReminder(appCtx, "Morning Alarm $timeStr", cal.timeInMillis)
                            alarmNote = "Alarm $timeStr reminder set"
                        }
                    }
                }

                val popupParts = mutableListOf<String>()
                if (timerApplied) {
                    popupParts.add("🎵 ${mins}m music sleep timer set${if (explicitLock) " + lock" else ""}")
                }
                if (briefEnabled) {
                    popupParts.add("📈 Tomorrow's $briefTimeStr Finance Brief ready")
                }
                if (alarmNote.isNotEmpty()) popupParts.add("⏰ $alarmNote")
                popupParts.add("Good night!")

                val warmLine = if (creator) {
                    "Good night LD Sir!"
                } else {
                    "Good night!"
                }
                val speakText = buildString {
                    append(warmLine)
                    if (timerApplied) {
                        append(" Aapka music $mins minute baad band ho jayega")
                        if (explicitLock) append(" aur screen lock ho jayegi")
                        append(".")
                    }
                    if (briefEnabled) {
                        append(" Kal subah $briefTimeStr ka Finance Brief scheduled hai.")
                    }
                    if (alarmNote.isNotEmpty()) {
                        append(" $alarmNote kar diya hai.")
                    }
                    append(" Aaram se so jaiye!")
                }.trim()

                onComplete(
                    RoutineOutcome(
                        title = "🌙 Good Night",
                        popupText = popupParts.joinToString(" • "),
                        speakText = speakText
                    )
                )
            }
        }
    }

    fun runFocusModeRoutine(
        context: Context,
        timerSeconds: Int = 0,
        inGame: Boolean = false,
        closeMiniPlayer: (() -> Unit)? = null
    ): RoutineOutcome {
        val appCtx = context.applicationContext
        HinataMusicPlayer.stopMusic()
        closeMiniPlayer?.invoke()

        var timerPart = ""
        if (timerSeconds > 0) {
            val mins = (timerSeconds / 60).coerceAtLeast(1)
            val label = if (timerSeconds >= 60) "$mins minute" else "$timerSeconds second"
            if (inGame) {
                HinataReminderManager.scheduleReminder(
                    appCtx,
                    "Study Timer ($label)",
                    System.currentTimeMillis() + timerSeconds * 1000L
                )
                timerPart = " • ⏱️ $label timer set"
            } else {
                val res = AppLauncher.setTimer(appCtx, timerSeconds)
                timerPart = if (res.ok) " • ⏱️ $label timer set" else ""
            }
        }

        val popup = "Focus Mode ON — music aur mini player band$timerPart"
        val speak = if (timerSeconds > 0) {
            val label = if (timerSeconds >= 60) "${(timerSeconds / 60).coerceAtLeast(1)} minute" else "$timerSeconds second"
            "Focus mode chalu hai Sir! Music band kar diya hai aur $label ka study timer set ho gaya hai. Best of luck!"
        } else {
            "Focus mode chalu hai Sir! Music aur mini player band kar diya hai — aaram se padhai shuru karein."
        }

        return RoutineOutcome(
            title = "📚 Focus Mode ON",
            popupText = popup,
            speakText = speak
        )
    }

    /**
     * House Party Protocols ("study" / "game" / "sleep") shared cleanly by BubbleService & MainActivity.
     */
    fun executeJarvisProtocol(
        context: Context,
        protocol: String,
        inGame: Boolean = false,
        closeMiniPlayer: (() -> Unit)? = null
    ): RoutineOutcome {
        val appCtx = context.applicationContext
        val p = protocol.trim().lowercase(Locale.ROOT)
        BossHabitEngine.recordProtocolHabit(appCtx, p)
        return when (p) {
            "study" -> {
                HinataDeviceControls.toggleDnd(appCtx, true)
                HinataDeviceControls.adjustVolume(appCtx, "percent", 15)
                val (_, brightMsg) = HinataDeviceControls.setComfortableBrightness(appCtx, 55)
                HinataMusicPlayer.stopMusic()
                closeMiniPlayer?.invoke()
                val examDb = HinataExamCoachDb(appCtx)
                val (_, _, rem) = try { examDb.getOverallCounts() } finally { try { examDb.close() } catch (_: Exception) {} }
                val nextNote = if (rem > 0) " • 📚 $rem Exam Q&As ready" else ""
                RoutineOutcome(
                    title = "⚡ Protocol Study Active",
                    popupText = "DND ON • Vol 15% • $brightMsg$nextNote",
                    speakText = "Protocol Study chalu Boss! DND on kar diya hai, volume kam hai aur brightness comfortable set kar di hai. Chaliye shuru karte hain!"
                )
            }
            "game" -> {
                HinataDeviceControls.toggleDnd(appCtx, true)
                HinataDeviceControls.adjustVolume(appCtx, "percent", 85)
                val (_, brightMsg) = HinataDeviceControls.setComfortableBrightness(appCtx, 90)
                RoutineOutcome(
                    title = "🎮 Protocol Game Active",
                    popupText = "DND ON • Vol 85% • $brightMsg • Booyah Guard Armed",
                    speakText = "Protocol Game activate kar diya Boss! Notifications silent hain, sound boost aur Booyah Guard ready hai. GG!"
                )
            }
            else -> {
                HinataDeviceControls.toggleDnd(appCtx, true)
                HinataDeviceControls.adjustVolume(appCtx, "percent", 15)
                val (_, brightMsg) = HinataDeviceControls.setComfortableBrightness(appCtx, 15)
                val timerApplied = if (HinataMusicPlayer.isPlaying()) {
                    HinataMusicPlayer.applySleepTimerToCurrentPlayback(20, lockScreenOnEnd = false)
                } else false
                val alarmPrefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val ah = alarmPrefs.getInt(KEY_DEF_ALARM_H, -1)
                val am = alarmPrefs.getInt(KEY_DEF_ALARM_M, 0)
                val alarmNote = if (ah in 0..23) " • ⏰ Alarm ${formatTime12h(ah, am)}" else ""
                val timerNote = if (timerApplied) " • 🎵 20m sleep timer" else ""
                RoutineOutcome(
                    title = "🌙 Protocol Sleep Active",
                    popupText = "DND ON • Vol 15% • $brightMsg$alarmNote$timerNote",
                    speakText = "Protocol Sleep active hai Boss! DND on, volume quiet aur brightness kam kar di hai. Aaram se so jaiye!"
                )
            }
        }
    }

    /**
     * Jarvis 3-Bullet Screen Scan with ironclad payment/banking/password privacy guard.
     */
    fun runJarvisScreenScanAsync(
        context: Context,
        apiKey: String,
        onComplete: (ok: Boolean, title: String, text: String) -> Unit
    ) {
        val appCtx = context.applicationContext
        if (HinataAccessibilityService.hasSensitivePasswordOrPaymentUi()) {
            mainHandler.post {
                onComplete(
                    false,
                    "🛡️ Jarvis Security Shield",
                    "Security Shield: Banking, UPI ya password screen ko scan karna mana hai Boss."
                )
            }
            return
        }
        val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(appCtx, "Screen scan karne")
        if (accErr.isNotEmpty()) {
            mainHandler.post { onComplete(false, "Hinata Accessibility", accErr) }
            return
        }
        bgExecutor.execute {
            val screenTxt = HinataAccessibilityService.readLiveScreenStrict().trim()
            if (!HinataAccessibilityService.hasReadableScreenText(screenTxt)) {
                mainHandler.post {
                    onComplete(false, "🔍 Jarvis Screen Scan", "Abhi screen par scan karne layak text nahi dikh raha Boss.")
                }
                return@execute
            }
            val prompt = "You are Jarvis AI giving Tony Stark a razor-sharp screen analysis. " +
                "Analyze this visible phone screen and reply in natural Roman Hinglish with EXACTLY 3 tight bullets (max 55 words total):\n" +
                "• Screen: what this screen shows\n" +
                "• Key Info: important numbers, prices, or facts\n" +
                "• Next Action: best 1-step suggestion\n\n" +
                "Visible Screen:\n${screenTxt.take(2400)}"

            val fallbackLines = screenTxt.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.take(3)
            val fallbackSummary = if (fallbackLines.isNotEmpty()) {
                "• Screen: ${fallbackLines.joinToString(" | ").take(140)}\n• Key Info: Offline scan complete\n• Next Action: Detail chahiye toh bolein."
            } else {
                "Screen scan complete Boss."
            }

            if (apiKey.isBlank()) {
                mainHandler.post { onComplete(true, "🔍 Jarvis Screen Scan", fallbackSummary) }
                return@execute
            }
            val contents = org.json.JSONArray().put(
                org.json.JSONObject().put("parts", org.json.JSONArray().put(org.json.JSONObject().put("text", prompt)))
            )
            val res = HinataAiRouter.generateContentWithFallback(
                context = appCtx,
                apiKey = apiKey,
                contents = contents,
                connectTimeoutMs = 4500,
                readTimeoutMs = 7500,
                overallBudgetMs = 12000L
            )
            val out = if (res.ok && res.text.isNotBlank()) res.text.trim() else fallbackSummary
            mainHandler.post { onComplete(true, "🔍 Jarvis Screen Scan", out) }
        }
    }
}
