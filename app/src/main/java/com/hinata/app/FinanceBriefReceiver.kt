package com.hinata.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Fires once per scheduled morning window to prepare & post "Hinata Daily Finance Brief".
 * Respects active games (Free Fire Booyah Guard) and self-reschedules for next day cleanly.
 */
class FinanceBriefReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_DAILY_FINANCE_BRIEF = "com.hinata.app.ACTION_DAILY_FINANCE_BRIEF"
        private const val CHANNEL_ID = "hinata_daily_finance_brief"
        private const val NOTIF_ID = 8302
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        if (!HinataFinanceScheduler.isEnabled(appCtx)) return

        // Schedule tomorrow's alarm immediately regardless of execution result
        HinataFinanceScheduler.scheduleNextMorningAlarm(appCtx)

        val todayKey = HinataFinanceScheduler.todayIstDateKey()
        if (HinataFinanceNewsManager.getLastBriefDateKey(appCtx) == todayKey) return

        // Gaming Booyah Guard: do not disturb active gameplay
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (HinataMusicPlayer.isActiveGameInForeground(appCtx) || CommandParser.isGamePackage(fgPkg)) {
            return
        }

        val pendingResult = goAsync()
        HinataFinanceNewsManager.fetchAndSummarizeBriefAsync(appCtx, forceRefresh = true, aiBudgetMs = 6500L) { briefText ->
            try {
                if (!HinataMusicPlayer.isActiveGameInForeground(appCtx)) {
                    HinataFinanceNewsManager.markBriefPostedForDate(appCtx, todayKey)
                    postBriefNotification(appCtx, briefText)
                }
            } finally {
                try { pendingResult.finish() } catch (_: Exception) {}
            }
        }
    }

    private fun postBriefNotification(context: Context, briefText: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Hinata Daily Finance Brief",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Daily morning India & Global finance and markets briefing"
            }
            nm.createNotificationChannel(ch)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(HinataTaskNotifier.EXTRA_OPEN_FINANCE_BRIEF, true)
            putExtra(HinataTaskNotifier.EXTRA_TASK_RESULT, briefText)
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIF_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val previewLine = briefText.lineSequence().firstOrNull { it.isNotBlank() }?.take(120)
            ?: "Tap karke aaj ki top 5 India & Global finance news sunein."

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.hinata_app_icon)
            .setContentTitle("Hinata Daily Finance Brief")
            .setContentText(previewLine)
            .setStyle(NotificationCompat.BigTextStyle().bigText(briefText.take(1200)))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        try { nm.notify(NOTIF_ID, notif) } catch (_: Exception) {}
    }
}
