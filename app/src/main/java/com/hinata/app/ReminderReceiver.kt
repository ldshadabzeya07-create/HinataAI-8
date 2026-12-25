package com.hinata.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator

class ReminderReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_TRIGGER_REMINDER = "com.hinata.app.ACTION_TRIGGER_REMINDER"
        private const val CHANNEL_ID = "hinata_reminder_alerts"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            HinataReminderManager.restoreAllAfterBoot(context)
            HinataExamCoachDb.restoreAllSchedules(context)
            return
        }

        val id = intent?.getIntExtra("reminder_id", 2001) ?: 2001
        val title = intent?.getStringExtra("reminder_title")?.trim().orEmpty().ifEmpty { "Aapka zaroori kaam" }

        // 1. Vibrate gently to grab attention
        try {
            @Suppress("DEPRECATION")
            val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 350, 150, 350), -1))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(600L)
            }
        } catch (_: Exception) {}

        // 2. High-priority heads-up notification with sound
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Hinata Reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Hinata AI built-in reminder alerts"
                enableVibration(true)
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), null)
            }
            nm.createNotificationChannel(ch)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            context,
            id,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val notif = builder
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("⏰ Hinata Reminder — Time ho gaya!")
            .setContentText("Sir, abhi: $title")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .build()
        try { nm.notify(id, notif) } catch (_: Exception) {}

        // 3. Wake up Hinata's floating Bubble + spoken insistent reminder!
        try {
            val svc = Intent(context, BubbleService::class.java).apply {
                action = BubbleService.ACTION_REMINDER_ALERT
                putExtra("reminder_id", id)
                putExtra("reminder_title", title)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        } catch (_: Exception) {}
    }
}
