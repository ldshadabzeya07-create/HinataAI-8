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
import android.provider.Settings
import android.provider.Telephony
import androidx.core.content.ContextCompat

class SmsAlertReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val prefs = context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("scam_guard_enabled", true)) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val sender = messages[0].displayOriginatingAddress?.trim().orEmpty().ifEmpty { "Unknown" }
        val fullBody = messages.joinToString(separator = "") { it.messageBody.orEmpty() }.trim()
        if (fullBody.isEmpty()) return

        val result = ScamDetector.analyzeMessage(fullBody, sender)
        if (!result.isScam) return

        if (Settings.canDrawOverlays(context)) {
            try {
                val svcIntent = Intent(context, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_SCAM_ALERT
                    putExtra("scam_sender", sender)
                    putExtra("scam_reason", result.reason)
                    putExtra("scam_preview", fullBody.take(180))
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
                return
            } catch (_: Exception) {}
        }

        showScamNotification(context, sender, result.reason)
    }

    private fun showScamNotification(context: Context, sender: String, reason: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val channelId = "hinata_scam_alert_channel"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Hinata Scam Guard", NotificationManager.IMPORTANCE_HIGH)
            nm.createNotificationChannel(ch)
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 303, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(context)
        }

        val notif = builder
            .setContentTitle("🚨 SCAM ALERT: $sender")
            .setContentText("Savdhaan! $reason — OTP, PIN ya Bank Detail mat dijiye.")
            .setSmallIcon(R.drawable.hinata_app_icon)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        nm.notify(303, notif)
    }
}
