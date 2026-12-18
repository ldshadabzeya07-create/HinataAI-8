package com.hinata.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class HinataReminder(
    val id: Int,
    val title: String,
    val triggerAtMs: Long,
    val active: Boolean = true
)

object HinataReminderManager {
    private const val PREFS = "hinata_reminders_prefs"
    private const val KEY_LIST = "reminders_json"
    private const val KEY_NEXT_ID = "next_id"

    fun scheduleReminder(context: Context, title: String, triggerAtMs: Long): HinataReminder {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getInt(KEY_NEXT_ID, 2001)
        prefs.edit().putInt(KEY_NEXT_ID, id + 1).apply()

        val reminder = HinataReminder(id = id, title = title.trim().ifEmpty { "Task Reminder" }, triggerAtMs = triggerAtMs, active = true)
        saveReminder(context, reminder)
        setSystemAlarm(context, reminder)
        return reminder
    }

    fun markDone(context: Context, id: Int) {
        cancelSystemAlarm(context, id)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]")
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optInt("id") == id) continue
            out.put(obj)
        }
        prefs.edit().putString(KEY_LIST, out.toString()).apply()
    }

    fun snoozeReminder(context: Context, id: Int, title: String, extraMinutes: Int = 10): HinataReminder {
        markDone(context, id)
        val newTime = System.currentTimeMillis() + extraMinutes * 60_000L
        return scheduleReminder(context, title, newTime)
    }

    fun getUpcomingReminders(context: Context): List<HinataReminder> {
        val now = System.currentTimeMillis() - 60_000L
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]")
        val list = mutableListOf<HinataReminder>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val t = obj.optLong("triggerAtMs", 0L)
            if (t >= now) {
                list.add(
                    HinataReminder(
                        id = obj.optInt("id"),
                        title = obj.optString("title", "Task Reminder"),
                        triggerAtMs = t,
                        active = true
                    )
                )
            }
        }
        return list.sortedBy { it.triggerAtMs }
    }

    fun getTodayReminders(context: Context): List<HinataReminder> {
        val calNow = Calendar.getInstance()
        val y = calNow.get(Calendar.YEAR)
        val d = calNow.get(Calendar.DAY_OF_YEAR)
        return getUpcomingReminders(context).filter { r ->
            val c = Calendar.getInstance().apply { timeInMillis = r.triggerAtMs }
            c.get(Calendar.YEAR) == y && c.get(Calendar.DAY_OF_YEAR) == d
        }
    }

    fun deleteMatching(context: Context, keyword: String): HinataReminder? {
        val k = keyword.lowercase(Locale.ROOT).trim()
        if (k.isEmpty()) return null
        val target = getUpcomingReminders(context).firstOrNull { r ->
            r.title.lowercase(Locale.ROOT).contains(k) ||
                formatReadableTime(r.triggerAtMs).lowercase(Locale.ROOT).contains(k)
        } ?: return null
        markDone(context, target.id)
        return target
    }

    fun clearAllReminders(context: Context): Int {
        val all = getUpcomingReminders(context)
        all.forEach { cancelSystemAlarm(context, it.id) }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LIST, "[]").apply()
        return all.size
    }

    fun restoreAllAfterBoot(context: Context) {
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]")
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val t = obj.optLong("triggerAtMs", 0L)
            if (t > now) {
                setSystemAlarm(
                    context,
                    HinataReminder(
                        id = obj.optInt("id"),
                        title = obj.optString("title", "Task Reminder"),
                        triggerAtMs = t,
                        active = true
                    )
                )
            }
        }
    }

    private fun saveReminder(context: Context, r: HinataReminder) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray(prefs.getString(KEY_LIST, "[]") ?: "[]")
        val obj = JSONObject().apply {
            put("id", r.id)
            put("title", r.title)
            put("triggerAtMs", r.triggerAtMs)
            put("active", r.active)
        }
        arr.put(obj)
        prefs.edit().putString(KEY_LIST, arr.toString()).apply()
    }

    private fun setSystemAlarm(context: Context, r: HinataReminder) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_TRIGGER_REMINDER
            putExtra("reminder_id", r.id)
            putExtra("reminder_title", r.title)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            r.id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMs, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMs, pi)
                }
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.triggerAtMs, pi)
            }
        } catch (_: Exception) {
            try {
                am.set(AlarmManager.RTC_WAKEUP, r.triggerAtMs, pi)
            } catch (_: Exception) {}
        }
    }

    private fun cancelSystemAlarm(context: Context, id: Int) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_TRIGGER_REMINDER
        }
        val pi = PendingIntent.getBroadcast(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try { am.cancel(pi) } catch (_: Exception) {}
    }

    fun formatReadableTime(ms: Long): String {
        val sdf = SimpleDateFormat("EEE, dd MMM • h:mm a", Locale("en", "IN"))
        return sdf.format(ms)
    }

    /**
     * Parses natural Hindi/Hinglish reminders like:
     * - "kal Monday ko 2:30 baje yaad dila dena ki exam test dena hai"
     * - "10 minute baad paani peene ka reminder set karo"
     * - "aaj shaam 6 baje meeting ka reminder lagao"
     */
    fun parseNaturalReminder(raw: String): Pair<Long, String>? {
        val l = raw.lowercase(Locale.ROOT)
        val cal = Calendar.getInstance()
        val nowMs = cal.timeInMillis

        // Case 1: relative ("10 minute baad", "2 ghante baad")
        val relMin = Regex("(\\d+)\\s*(min|minute|minutes|मिनट)\\s*(baad|after|बाद)?").find(l)
        val relHr = Regex("(\\d+)\\s*(hr|hour|hours|ghante|ghanta|घंटे|घंटा)\\s*(baad|after|बाद)?").find(l)
        if (relMin != null && (l.contains("baad") || l.contains("after") || l.contains("बाद"))) {
            val mins = relMin.groupValues[1].toIntOrNull() ?: return null
            val target = nowMs + mins.coerceAtLeast(1) * 60_000L
            return target to extractTaskTitle(raw)
        }
        if (relHr != null && (l.contains("baad") || l.contains("after") || l.contains("बाद"))) {
            val hrs = relHr.groupValues[1].toIntOrNull() ?: return null
            val target = nowMs + hrs.coerceAtLeast(1) * 3_600_000L
            return target to extractTaskTitle(raw)
        }

        // Case 2: specific day (weekday or kal/parso/aaj)
        val dayMap = listOf(
            Regex("(monday|somwar|somvaar|सोमवार|मंडे)") to Calendar.MONDAY,
            Regex("(tuesday|mangalwar|mangalvaar|मंगलवार|ट्यूजडे)") to Calendar.TUESDAY,
            Regex("(wednesday|budhwar|budhvaar|बुधवार)") to Calendar.WEDNESDAY,
            Regex("(thursday|guruwar|veerwar|गुरुवार|बृहस्पतिवार)") to Calendar.THURSDAY,
            Regex("(friday|shukrawar|shukravaar|शुक्रवार)") to Calendar.FRIDAY,
            Regex("(saturday|shaniwar|shanivaar|शनिवार)") to Calendar.SATURDAY,
            Regex("(sunday|raviwar|ravivaar|इतवार|रविवार|संडे)") to Calendar.SUNDAY
        )

        var matchedDay = false
        for ((rx, targetDow) in dayMap) {
            if (rx.containsMatchIn(l)) {
                val curDow = cal.get(Calendar.DAY_OF_WEEK)
                var diff = (targetDow - curDow + 7) % 7
                if (diff == 0 && (l.contains("kal") || l.contains("कल") || l.contains("next"))) diff = 7
                cal.add(Calendar.DAY_OF_YEAR, diff)
                matchedDay = true
                break
            }
        }
        if (!matchedDay) {
            when {
                l.contains("parso") || l.contains("परसों") -> {
                    cal.add(Calendar.DAY_OF_YEAR, 2)
                    matchedDay = true
                }
                l.contains("kal") || l.contains("कल") || l.contains("tomorrow") -> {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                    matchedDay = true
                }
            }
        }

        // Parse time (e.g., 2:30, 14:30, 2 baje, 6 pm, 9 am)
        val tm = Regex("(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|baje|बजे)?", RegexOption.IGNORE_CASE).find(l)
        var hour = 9
        var minute = 0
        if (tm != null) {
            hour = (tm.groupValues[1].toIntOrNull() ?: 9).coerceIn(0, 23)
            minute = (tm.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 59)
            val suffix = tm.groupValues[3].lowercase(Locale.ROOT)
            val isPm = suffix.contains("pm") || suffix.contains("p.m") ||
                Regex("(shaam|sham|raat|dopahar|शाम|रात|दोपहर)", RegexOption.IGNORE_CASE).containsMatchIn(l)
            val isAm = suffix.contains("am") || suffix.contains("a.m") ||
                Regex("(subah|savere|सुबह|सवेरे)", RegexOption.IGNORE_CASE).containsMatchIn(l)
            if (isPm && hour < 12) hour += 12
            if (isAm && hour == 12) hour = 0
            // If user said "2:30 baje" with no AM/PM and hour is 1..6, daytime PM is more natural
            if (!isPm && !isAm && hour in 1..6) hour += 12
        } else if (!matchedDay) {
            return null
        }

        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)

        if (cal.timeInMillis <= nowMs) {
            cal.add(Calendar.DAY_OF_YEAR, if (dayMap.any { it.first.containsMatchIn(l) }) 7 else 1)
        }
        return cal.timeInMillis to extractTaskTitle(raw)
    }

    private fun extractTaskTitle(raw: String): String {
        val afterKi = Regex("(?:ki|कि|that|about|ka\\s+reminder|का\\s+रिमाइंडर)\\s+(.+)$", RegexOption.IGNORE_CASE).find(raw)
        val candidate = if (afterKi != null) {
            afterKi.groupValues[1]
        } else {
            raw
                .replace(Regex("(hinata|heena|mere\\s+liye|tum|ek\\s+kaam\\s+karo|reminder|remind|yaad\\s+dila\\s+dena|yaad\\s+dilana|yaad\\s+dila|set\\s+karo|set\\s+kar\\s+do|lagao|laga\\s+do|system\\s+mein|alarm\\s+mein\\s+nahi|kal|parso|aaj|monday|tuesday|wednesday|thursday|friday|saturday|sunday|somwar|mangalwar|budhwar|guruwar|shukrawar|shaniwar|raviwar|kareeb|baje|subah|dopahar|shaam|sham|raat|am|pm|\\d{1,2}[:.]\\d{2}|\\d{1,2}\\s*baje)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरे\\s+लिए|रिमाइंडर|याद\\s+दिला\\s+देना|याद\\s+दिलाना|सेट\\s+करो|लगाओ|कल|परसों|आज|मंडे|सोमवार|मंगलवार|बुधवार|गुरुवार|शुक्रवार|शनिवार|रविवार|करीब|बजे|सुबह|दोपहर|शाम|रात|कि|को|का|की|के)"), " ")
        }
        val clean = candidate
            .replace(Regex("(dene\\s+hai|dena\\s+hai|karna\\s+hai|de\\s+dena|hai|है|दिलाना|याद|चाहे\\s+कोई\\s+भी.+)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim(' ', ',', '.', ':', ';', '-')
        return clean.ifEmpty { "Aapka zaroori kaam / task" }
    }
}
