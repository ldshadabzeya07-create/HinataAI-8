package com.hinata.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MorningBriefingReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_USER_PRESENT) return

        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        // Trigger only between 5:00 AM and 11:30 AM
        val totalMins = hour * 60 + minute
        if (totalMins < 5 * 60 || totalMins > 11 * 60 + 30) return

        val todayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val prefs = context.getSharedPreferences("hinata_briefing_prefs", Context.MODE_PRIVATE)
        if (prefs.getString("last_briefing_date", "") == todayKey) return
        prefs.edit().putString("last_briefing_date", todayKey).apply()

        try {
            val svc = Intent(context, BubbleService::class.java).apply {
                action = BubbleService.ACTION_MORNING_BRIEFING
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        } catch (_: Exception) {}
    }
}
