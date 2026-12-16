package com.hinata.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

class CallAlertReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return

        val prefs = context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("call_assistant_enabled", false)) return

        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val rawNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim().orEmpty()

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                val number = if (rawNumber.isNotEmpty()) rawNumber else prefs.getString("last_ring_number", "").orEmpty()
                val callerName = if (number.isNotEmpty()) resolveContactName(context, number) else ""
                val isSaved = callerName.isNotEmpty()
                val displayName = if (isSaved) callerName else if (number.isNotEmpty()) number else "Unknown Caller"
                val scamGuard = prefs.getBoolean("scam_guard_enabled", true)
                val (isSpam, spamReason) = if (scamGuard) ScamDetector.isSuspectedSpamNumber(context, number, isSaved) else (false to "")

                prefs.edit()
                    .putString("last_ring_number", number)
                    .putString("last_ring_name", displayName)
                    .putBoolean("was_ringing", true)
                    .putBoolean("was_offhook", false)
                    .putBoolean("last_ring_spam", isSpam)
                    .putString("last_ring_spam_reason", spamReason)
                    .apply()

                dispatchCallAlert(context, displayName, number, isMissed = false, autoSmsSent = false, isSpam = isSpam, spamReason = spamReason)
            }

            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (prefs.getBoolean("was_ringing", false)) {
                    prefs.edit().putBoolean("was_offhook", true).apply()
                }
            }

            TelephonyManager.EXTRA_STATE_IDLE -> {
                val wasRinging = prefs.getBoolean("was_ringing", false)
                val wasOffhook = prefs.getBoolean("was_offhook", false)
                val lastNumber = prefs.getString("last_ring_number", "").orEmpty()
                val lastName = prefs.getString("last_ring_name", "Unknown Caller").orEmpty()
                val lastSpam = prefs.getBoolean("last_ring_spam", false)
                val lastSpamReason = prefs.getString("last_ring_spam_reason", "").orEmpty()

                prefs.edit()
                    .putBoolean("was_ringing", false)
                    .putBoolean("was_offhook", false)
                    .apply()

                if (wasRinging && !wasOffhook) {
                    var autoSmsSent = false
                    val autoSmsEnabled = prefs.getBoolean("call_auto_sms_enabled", false)
                    if (autoSmsEnabled && lastNumber.isNotEmpty() &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
                    ) {
                        val isOwner = prefs.getBoolean("owner_mode", false)
                        val defaultTemplate = if (isOwner) {
                            "Namaste! LD Sir abhi busy hain, thodi der mein call karenge. — Hinata AI"
                        } else {
                            "Namaste! Main abhi busy hoon, thodi der mein call karunga."
                        }
                        val replyText = prefs.getString("call_reply_template", defaultTemplate)?.takeIf { it.isNotBlank() } ?: defaultTemplate
                        autoSmsSent = sendSmsDirect(context, lastNumber, replyText)
                    }

                    prefs.edit()
                        .putString("last_missed_name", lastName)
                        .putString("last_missed_number", lastNumber)
                        .putLong("last_missed_time", System.currentTimeMillis())
                        .apply()

                    dispatchCallAlert(context, lastName, lastNumber, isMissed = true, autoSmsSent = autoSmsSent, isSpam = lastSpam, spamReason = lastSpamReason)
                }
            }
        }
    }

    private fun resolveContactName(context: Context, phoneNumber: String): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ""
        }
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.trim().orEmpty() else ""
            } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun sendSmsDirect(context: Context, number: String, message: String): Boolean {
        return try {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val parts = smsManager.divideMessage(message)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(number, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(number, null, message, null, null)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun dispatchCallAlert(
        context: Context,
        callerName: String,
        callerNumber: String,
        isMissed: Boolean,
        autoSmsSent: Boolean,
        isSpam: Boolean = false,
        spamReason: String = ""
    ) {
        if (Settings.canDrawOverlays(context)) {
            try {
                val svcIntent = Intent(context, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_CALL_ALERT
                    putExtra("caller_name", callerName)
                    putExtra("caller_number", callerNumber)
                    putExtra("is_missed", isMissed)
                    putExtra("auto_sms_sent", autoSmsSent)
                    putExtra("is_suspected_spam", isSpam)
                    putExtra("spam_reason", spamReason)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
                return
            } catch (_: Exception) {}
        }
        showCallNotification(context, callerName, callerNumber, isMissed, autoSmsSent)
    }

    private fun showCallNotification(
        context: Context,
        callerName: String,
        callerNumber: String,
        isMissed: Boolean,
        autoSmsSent: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val channelId = "hinata_call_alert_channel"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Hinata Call Assistant", NotificationManager.IMPORTANCE_HIGH)
            nm.createNotificationChannel(ch)
        }

        val title = if (isMissed) "📵 Missed Call: $callerName" else "📞 Incoming Call: $callerName"
        val body = when {
            isMissed && autoSmsSent -> "Hinata ne auto-SMS bhej diya hai ($callerNumber)."
            isMissed -> "Tap karke WhatsApp ya SMS se reply bhejein."
            else -> "Hinata Call Alert active hai."
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 202, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(context)
        }

        val notif = builder
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.hinata_app_icon)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        nm.notify(202, notif)
    }
}
