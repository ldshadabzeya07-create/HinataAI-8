package com.hinata.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Battery-friendly Daily Finance Brief Scheduler (defaults to 8:30 AM IST before Indian market open).
 * Uses Doze-friendly AlarmManager.setAndAllowWhileIdle without WorkManager bloat or BOOT_COMPLETED triggers.
 */
object HinataFinanceScheduler {

    private const val PREFS = "hinata_prefs"
    private const val KEY_ENABLED = "finance_brief_enabled"
    private const val KEY_HOUR = "finance_brief_hour"
    private const val KEY_MINUTE = "finance_brief_minute"
    private const val REQ_CODE = 8301
    private val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")

    fun isEnabled(context: Context): Boolean {
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    fun getHour(context: Context): Int {
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_HOUR, 8).coerceIn(0, 23)
    }

    fun getMinute(context: Context): Int {
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_MINUTE, 30).coerceIn(0, 59)
    }

    fun setScheduleConfig(context: Context, enabled: Boolean, hour: Int, minute: Int) {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putInt(KEY_HOUR, h)
            .putInt(KEY_MINUTE, m)
            .apply()
        if (enabled) {
            scheduleNextMorningAlarm(context)
        } else {
            cancelScheduledAlarm(context)
        }
    }

    fun todayIstDateKey(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = IST_TZ
        }.format(Date())
    }

    fun computeNextTriggerMs(hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(IST_TZ).apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 30_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return cal.timeInMillis
    }

    fun scheduleNextMorningAlarm(context: Context) {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) {
            cancelScheduledAlarm(appCtx)
            return
        }
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val nextMs = computeNextTriggerMs(getHour(appCtx), getMinute(appCtx))
        val pi = buildPendingIntent(appCtx)
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextMs, pi)
        } catch (_: Exception) {
            try { am.set(AlarmManager.RTC_WAKEUP, nextMs, pi) } catch (_: Exception) {}
        }
    }

    fun cancelScheduledAlarm(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try { am.cancel(buildPendingIntent(appCtx)) } catch (_: Exception) {}
    }

    fun ensureScheduled(context: Context) {
        if (isEnabled(context)) {
            scheduleNextMorningAlarm(context)
        }
    }

    private fun buildPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, FinanceBriefReceiver::class.java).apply {
            action = FinanceBriefReceiver.ACTION_DAILY_FINANCE_BRIEF
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
