package com.hinata.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.Calendar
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
    private val FOCUS_MODE_REGEX = Regex(
        "(focus\\s*mode|study\\s*mode|padhai\\s*mode|पढ़ाई\\s*मोड|फोकस\\s*मोड|स्टडी\\s*मोड)",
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

        if (GOOD_NIGHT_REGEX.containsMatchIn(l)) {
            val alarmPair = extractAlarmTime(raw, l)
            val sleepMins = extractMinutes(l, defaultMinutes = 30).coerceIn(1, 240)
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

    fun runGoodNightRoutineAsync(
        context: Context,
        memoryDb: HinataMemoryDb?,
        alarmHour: Int?,
        alarmMinute: Int?,
        sleepMinutes: Int = 30,
        inGame: Boolean = false,
        onMusicAutoStopped: ((String) -> Unit)? = null,
        onComplete: (RoutineOutcome) -> Unit
    ) {
        val appCtx = context.applicationContext
        val db = memoryDb ?: HinataMemoryDb(appCtx)
        bgExecutor.execute {
            // 1. Resolve alarm time (explicit or saved default morning alarm)
            val resolvedAlarm = if (alarmHour != null && alarmMinute != null) {
                alarmHour.coerceIn(0, 23) to alarmMinute.coerceIn(0, 59)
            } else {
                getDefaultMorningAlarm(appCtx)
            }

            // 2. Save today's quick daily journal note in HinataMemoryDb
            val journalText = db.buildTodayJournalText()
            db.rememberWithStatus("daily_journal", journalText)

            // 3. Start random local music with explicit Good Night sleep timer (protected by Game Booyah Guard)
            val mins = sleepMinutes.coerceIn(1, 240)
            val (musicOk, musicMsg) = HinataMusicPlayer.playLocalMusic(
                appCtx,
                query = "",
                sleepMinutes = mins,
                lockScreenOnEnd = true,
                onFinishedCallback = onMusicAutoStopped
            )

            mainHandler.post {
                // 1b. Schedule alarm cleanly on main thread if configured/requested
                var alarmNote = ""
                var askAlarm = false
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
                } else {
                    askAlarm = true
                }

                val popupParts = mutableListOf<String>()
                if (alarmNote.isNotEmpty()) popupParts.add("⏰ $alarmNote")
                popupParts.add("📝 Daily note saved")
                popupParts.add(if (musicOk) "🎵 $musicMsg" else "🎵 $musicMsg")
                if (askAlarm) popupParts.add("Subah alarm ke liye time bolein")

                val speakText = buildString {
                    append("Good night Sir! ")
                    if (alarmNote.isNotEmpty()) append("$alarmNote kar diya hai. ")
                    append("Aaj ka daily note save kar liya hai. ")
                    if (musicOk) {
                        append("$mins minute sleep timer ke saath music chalu hai, khatam hote hi screen lock ho jayegi. ")
                    } else {
                        append("$musicMsg ")
                    }
                    if (askAlarm) append("Subah ka alarm chahiye to time bata dein.")
                }.trim()

                onComplete(
                    RoutineOutcome(
                        title = "🌙 Good Night Routine",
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
}
