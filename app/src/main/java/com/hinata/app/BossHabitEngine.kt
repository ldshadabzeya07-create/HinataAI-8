package com.hinata.app

import android.content.Context
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Passively tracks lightweight local routine timestamps (study, gaming, sleep, protocol counts)
 * and infers Boss mood/urgency cues so Hinata adapts reply crispness without nagging.
 */
object BossHabitEngine {

    private const val PREF_NAME = "hinata_habit_brain"
    private const val KEY_STUDY_HOURS = "study_hour_hist_json"
    private const val KEY_SLEEP_HOUR_SUM = "sleep_hour_sum"
    private const val KEY_SLEEP_COUNT = "sleep_count"
    private const val KEY_PROTOCOL_COUNTS = "protocol_counts_json"
    private const val KEY_LAST_MOOD = "last_detected_mood"
    private const val KEY_LAST_MOOD_TS = "last_detected_mood_ts"
    private const val KEY_LAST_PROTOCOL = "last_protocol"

    enum class BossMood(val label: String, val isCrispMode: Boolean, val directive: String) {
        RUSHED(
            "rushed",
            true,
            "User seems in a hurry. Answer FIRST in 1-2 short punchy lines. Zero filler or small talk."
        ),
        STRESSED(
            "stressed",
            true,
            "User sounds stressed or irritated. Keep tone calm, supportive, direct, max 1-3 short crisp lines. Zero lecturing."
        ),
        TIRED(
            "tired",
            true,
            "User seems tired or sleepy. Be gentle, warm, brief, low mental load."
        ),
        RELAXED(
            "relaxed",
            false,
            "User seems relaxed and conversational. Natural warm Hinglish companion tone."
        ),
        NORMAL(
            "normal",
            false,
            ""
        )
    }

    private val RUSHED_RX = Regex(
        "(?:jaldi|fatafat|turant|abhi\\s+ke\\s+abhi|short\\s*mein|short\\s*me|quick|fast|hurry|time\\s+nahi|late\\s+ho\\s+raha|busy\\s+hoon|जल्दी|फटाफट|तुरंत|बिजी)",
        RegexOption.IGNORE_CASE
    )
    private val STRESSED_RX = Regex(
        "(?:tension|stress|pareshan|dimag\\s+kharab|irrita|frustrat|bakwas|gussa|samajh\\s+nahi\\s+aa|mushkil|bore|headache|sar\\s+dard|परेशान|टेंशन|दिमाग\\s+खराब|थक\\s+गया|गुस्सा)",
        RegexOption.IGNORE_CASE
    )
    private val TIRED_RX = Regex(
        "(?:thak\\s+gaya|thak\\s+gayi|neend|sleepy|tired|exhaust|sona\\s+hai|so\\s+ja|thakan|नींद|सोना\\s+है|थकान)",
        RegexOption.IGNORE_CASE
    )
    private val RELAXED_RX = Regex(
        "(?:chill|maza|mazak|baat\\s+karo|free\\s+hoon|timepass|funny|hasee|story|चिल|मजा|मज़ाक)",
        RegexOption.IGNORE_CASE
    )

    fun classifyMoodAndTone(rawQuery: String): BossMood {
        val q = rawQuery.trim()
        if (q.isEmpty()) return BossMood.NORMAL
        return when {
            RUSHED_RX.containsMatchIn(q) -> BossMood.RUSHED
            STRESSED_RX.containsMatchIn(q) -> BossMood.STRESSED
            TIRED_RX.containsMatchIn(q) -> BossMood.TIRED
            RELAXED_RX.containsMatchIn(q) -> BossMood.RELAXED
            else -> {
                val cal = Calendar.getInstance()
                val hr = cal.get(Calendar.HOUR_OF_DAY)
                if (hr in 0..4 && q.length < 36) BossMood.TIRED else BossMood.NORMAL
            }
        }
    }

    fun observeQueryAndLog(context: Context, rawQuery: String): BossMood {
        val mood = classifyMoodAndTone(rawQuery)
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val ed = prefs.edit()
        if (mood != BossMood.NORMAL) {
            ed.putString(KEY_LAST_MOOD, mood.label)
            ed.putLong(KEY_LAST_MOOD_TS, System.currentTimeMillis())
        }
        val low = rawQuery.lowercase(Locale.ROOT)
        val cal = Calendar.getInstance()
        val hr = cal.get(Calendar.HOUR_OF_DAY)
        if (Regex("(?:physics|chemistry|maths|biology|hindi|english|exam|syllabus|padhai|revision|chapter)", RegexOption.IGNORE_CASE).containsMatchIn(low)) {
            incrementHourBucket(prefs.getString(KEY_STUDY_HOURS, "{}") ?: "{}", hr)?.let {
                ed.putString(KEY_STUDY_HOURS, it)
            }
        }
        ed.apply()
        return mood
    }

    fun recordProtocolHabit(context: Context, protocol: String) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val cal = Calendar.getInstance()
        val hr = cal.get(Calendar.HOUR_OF_DAY)
        val cleanProto = protocol.trim().lowercase(Locale.ROOT)
        val rawCounts = prefs.getString(KEY_PROTOCOL_COUNTS, "{}") ?: "{}"
        val countsObj = try { JSONObject(rawCounts) } catch (_: Exception) { JSONObject() }
        countsObj.put(cleanProto, countsObj.optInt(cleanProto, 0) + 1)

        val ed = prefs.edit()
            .putString(KEY_PROTOCOL_COUNTS, countsObj.toString())
            .putString(KEY_LAST_PROTOCOL, cleanProto)

        if (cleanProto == "study") {
            incrementHourBucket(prefs.getString(KEY_STUDY_HOURS, "{}") ?: "{}", hr)?.let {
                ed.putString(KEY_STUDY_HOURS, it)
            }
        } else if (cleanProto == "sleep") {
            val normalizedHr = if (hr < 12) hr + 24 else hr
            ed.putInt(KEY_SLEEP_HOUR_SUM, prefs.getInt(KEY_SLEEP_HOUR_SUM, 0) + normalizedHr)
            ed.putInt(KEY_SLEEP_COUNT, prefs.getInt(KEY_SLEEP_COUNT, 0) + 1)
        }
        ed.apply()
    }

    private fun incrementHourBucket(jsonStr: String, hour: Int): String? {
        return try {
            val obj = JSONObject(jsonStr)
            val key = hour.toString()
            obj.put(key, obj.optInt(key, 0) + 1)
            obj.toString()
        } catch (_: Exception) {
            null
        }
    }

    fun getHabitSummaryForHud(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val parts = mutableListOf<String>()
        val topStudyHr = findPeakHour(prefs.getString(KEY_STUDY_HOURS, "{}") ?: "{}")
        if (topStudyHr >= 0) {
            parts.add("Peak study ~${formatHourShort(topStudyHr)}")
        }
        val sleepCnt = prefs.getInt(KEY_SLEEP_COUNT, 0)
        if (sleepCnt > 0) {
            val avg = (prefs.getInt(KEY_SLEEP_HOUR_SUM, 0) / sleepCnt) % 24
            parts.add("Usual sleep ~${formatHourShort(avg)}")
        }
        val lastProto = prefs.getString(KEY_LAST_PROTOCOL, "")?.trim().orEmpty()
        if (lastProto.isNotEmpty()) {
            parts.add("Last protocol: $lastProto")
        }
        return if (parts.isEmpty()) "Learning routine passively" else parts.joinToString(" | ")
    }

    private fun findPeakHour(jsonStr: String): Int {
        return try {
            val obj = JSONObject(jsonStr)
            var bestHr = -1
            var bestCnt = 0
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val hr = k.toIntOrNull() ?: continue
                val c = obj.optInt(k, 0)
                if (c > bestCnt) {
                    bestCnt = c
                    bestHr = hr
                }
            }
            bestHr
        } catch (_: Exception) {
            -1
        }
    }

    private fun formatHourShort(h24: Int): String {
        val h = ((h24 % 24) + 24) % 24
        val ampm = if (h >= 12) "PM" else "AM"
        val h12 = if (h % 12 == 0) 12 else h % 12
        return "$h12 $ampm"
    }

    /**
     * Compact prompt hint injected into Gemini calls so Hinata automatically shortens and sharpens answers
     * when Boss sounds busy or stressed, without ever nagging about exams or habits.
     */
    fun buildPromptContext(context: Context, rawQuery: String): String {
        val mood = observeQueryAndLog(context, rawQuery)
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val recentMood = if (mood != BossMood.NORMAL) {
            mood
        } else {
            val lastTs = prefs.getLong(KEY_LAST_MOOD_TS, 0L)
            if (System.currentTimeMillis() - lastTs < 10L * 60_000L) {
                val lbl = prefs.getString(KEY_LAST_MOOD, "").orEmpty()
                BossMood.values().firstOrNull { it.label == lbl } ?: BossMood.NORMAL
            } else {
                BossMood.NORMAL
            }
        }
        val habitNote = getHabitSummaryForHud(context)
        val lines = mutableListOf<String>()
        if (recentMood != BossMood.NORMAL && recentMood.directive.isNotEmpty()) {
            lines.add("[BOSS_TONE: ${recentMood.label} | ${recentMood.directive}]")
        }
        if (habitNote.isNotEmpty() && !habitNote.startsWith("Learning")) {
            lines.add("[BOSS_HABIT_CONTEXT (passive, never nag): $habitNote]")
        }
        return lines.joinToString("\n")
    }
}
