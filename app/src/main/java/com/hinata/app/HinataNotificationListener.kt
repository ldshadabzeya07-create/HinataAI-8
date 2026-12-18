package com.hinata.app

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat

data class CachedChatMessage(
    val packageName: String,
    val appLabel: String,
    val sender: String,
    val message: String,
    val timestampMs: Long,
    val replyAction: Notification.Action?
)

/**
 * Hinata v31.0 Smart Notification Reader & Quick Voice Reply.
 * Caches latest 10 incoming WhatsApp, Telegram, and SMS messages.
 * Strictly skips ALL payment/banking/UPI packages and sensitive OTP messages.
 */
class HinataNotificationListener : NotificationListenerService() {

    companion object {
        private const val MAX_CACHE = 10
        private val cacheLock = Any()
        private val cachedMessages = ArrayDeque<CachedChatMessage>()
        private val OTP_SENSITIVE_RX = Regex(
            "(\\b(otp|one\\s*time\\s*password|upi\\s*pin|mpin|cvv|atm\\s*pin|verification\\s*code)\\b|ओटीपी|यूपीआई\\s*पिन)",
            RegexOption.IGNORE_CASE
        )

        fun isListenerEnabled(context: Context): Boolean {
            return try {
                NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
            } catch (_: Exception) {
                false
            }
        }

        fun openNotificationListenerSettings(context: Context) {
            try {
                val i = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
            } catch (_: Exception) {}
        }

        fun readLatestMessages(context: Context): Pair<Boolean, String> {
            if (!isListenerEnabled(context)) {
                openNotificationListenerSettings(context)
                return false to "Notification Access ON nahi hai — Settings mein Hinata AI ko allow karein."
            }
            val snapshot = synchronized(cacheLock) { cachedMessages.toList() }
            if (snapshot.isEmpty()) {
                return true to "Abhi koi naya WhatsApp, Telegram ya SMS message nahi aaya."
            }
            val latest = snapshot.first()
            val extra = if (snapshot.size > 1) {
                val second = snapshot[1]
                " Aur ${second.appLabel} par ${second.sender}: ${second.message.take(70)}."
            } else ""
            return true to "${latest.appLabel} par ${latest.sender} ka message: ${latest.message.take(140)}$extra"
        }

        fun replyToLatest(context: Context, replyText: String): Pair<Boolean, String> {
            if (!isListenerEnabled(context)) {
                openNotificationListenerSettings(context)
                return false to "Reply bhejne ke liye Notification Access Settings mein Hinata AI ON karein."
            }
            val cleanReply = replyText.trim()
            if (cleanReply.isEmpty()) {
                return false to "Reply text khali hai — message bhi bolein, jaise: reply karo main aa raha hoon."
            }
            val target = synchronized(cacheLock) {
                cachedMessages.firstOrNull { it.replyAction != null }
            } ?: return false to "Abhi koi reply karne layak naya chat notification nahi mila."

            val action = target.replyAction ?: return false to "Is message par direct reply option nahi mila."
            val remoteInputs = action.remoteInputs
            if (remoteInputs.isNullOrEmpty()) {
                return false to "Is app ke notification mein direct reply support nahi hai."
            }

            return try {
                val intent = Intent()
                val bundle = Bundle()
                for (ri in remoteInputs) {
                    bundle.putCharSequence(ri.resultKey, cleanReply)
                }
                RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
                action.actionIntent.send(context, 0, intent)
                true to "${target.sender} ko ${target.appLabel} par reply bhej diya: $cleanReply"
            } catch (_: Exception) {
                false to "${target.sender} ko reply nahi bhej saka — app kholkar bhejein."
            }
        }

        private fun isSupportedMessagingApp(pkg: String, category: String?): Boolean {
            val p = pkg.lowercase()
            if (AppLauncher.isPaymentOrBankingPackage(p)) return false
            if (p.contains("whatsapp") || p.contains("telegram")) return true
            if (p.contains("messaging") || p.contains("mms") || p.contains("sms")) return true
            return category == Notification.CATEGORY_MESSAGE &&
                !p.contains("systemui") && !p.contains("android.dialer")
        }

        private fun friendlyAppLabel(pkg: String): String {
            val p = pkg.lowercase()
            return when {
                p.contains("whatsapp") -> "WhatsApp"
                p.contains("telegram") -> "Telegram"
                p.contains("messaging") || p.contains("mms") || p.contains("sms") -> "SMS"
                else -> "Message"
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return
        if (AppLauncher.isPaymentOrBankingPackage(pkg)) return

        val notif = sbn.notification ?: return
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (!isSupportedMessagingApp(pkg, notif.category)) return

        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()

        if (title.isEmpty() || text.isEmpty()) return
        if (OTP_SENSITIVE_RX.containsMatchIn(text) || OTP_SENSITIVE_RX.containsMatchIn(title)) return

        val replyAction = notif.actions?.firstOrNull { act ->
            act.remoteInputs != null && act.remoteInputs.isNotEmpty()
        }

        val entry = CachedChatMessage(
            packageName = pkg,
            appLabel = friendlyAppLabel(pkg),
            sender = title.take(60),
            message = text.take(260),
            timestampMs = System.currentTimeMillis(),
            replyAction = replyAction
        )

        synchronized(cacheLock) {
            cachedMessages.removeAll { it.sender == entry.sender && it.packageName == entry.packageName && it.message == entry.message }
            cachedMessages.addFirst(entry)
            while (cachedMessages.size > MAX_CACHE) {
                cachedMessages.removeLast()
            }
        }
    }
}
