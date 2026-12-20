package com.hinata.app

import android.app.Notification
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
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
 * Hinata v41.0 Smart Notification Reader & Direct RemoteInput Voice Reply.
 * - Immediately scans status-bar activeNotifications on connection AND before reading/replying.
 * - Caches latest 10 incoming WhatsApp, Telegram, and SMS messages (including MessagingStyle bundles).
 * - Strictly skips ALL payment/banking/UPI packages and sensitive OTP messages.
 */
class HinataNotificationListener : NotificationListenerService() {

    companion object {
        private const val MAX_CACHE = 10
        private val cacheLock = Any()
        private val cachedMessages = ArrayDeque<CachedChatMessage>()

        @Volatile
        private var activeInstance: HinataNotificationListener? = null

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

        fun isListenerConnected(): Boolean = activeInstance != null

        fun requestRebindIfNeeded(context: Context) {
            if (activeInstance != null || !isListenerEnabled(context)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    requestRebind(ComponentName(context.applicationContext, HinataNotificationListener::class.java))
                } catch (_: Exception) {}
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
            requestRebindIfNeeded(context)
            activeInstance?.refreshFromActiveNotifications()
            val snapshot = synchronized(cacheLock) { cachedMessages.toList() }
            if (snapshot.isEmpty()) {
                return true to "Abhi status bar mein koi WhatsApp, Telegram ya SMS message nahi dikh raha."
            }
            val latest = snapshot.first()
            val extra = if (snapshot.size > 1) {
                val second = snapshot[1]
                " Aur ${second.appLabel} par ${second.sender}: ${second.message.take(120)}."
            } else ""
            return true to "${latest.appLabel} par ${latest.sender} ka message: ${latest.message.take(520)}$extra"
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
            requestRebindIfNeeded(context)
            activeInstance?.refreshFromActiveNotifications()
            val target = synchronized(cacheLock) {
                cachedMessages.firstOrNull { it.replyAction != null }
            } ?: return false to "Abhi status bar mein koi reply karne layak chat notification nahi mila."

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

    private var batteryBeaconReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        try {
            val br = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
                    val ctx = context?.applicationContext ?: applicationContext
                    if (!HinataAntiTheftGuardian.isLowBatteryBeaconEnabled(ctx)) return
                    val lvl = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scl = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (lvl < 0 || scl <= 0) return
                    val pct = (lvl * 100) / scl
                    val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                    HinataAntiTheftGuardian.onBatteryLevelObserved(ctx, pct, charging)
                }
            }
            batteryBeaconReceiver = br
            registerReceiver(br, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {}
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
        refreshFromActiveNotifications()
    }

    override fun onListenerDisconnected() {
        HinataBlackBoxLogger.record(applicationContext, "NOTIFICATION", "LISTENER_DISCONNECTED", "Notification listener disconnected")
        if (activeInstance === this) {
            activeInstance = null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isListenerEnabled(applicationContext)) {
            try {
                requestRebind(ComponentName(this, HinataNotificationListener::class.java))
            } catch (_: Exception) {}
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        try { batteryBeaconReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        batteryBeaconReceiver = null
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    fun refreshFromActiveNotifications() {
        val list = try {
            activeNotifications
        } catch (_: Exception) {
            null
        } ?: return

        val extracted = mutableListOf<CachedChatMessage>()
        for (sbn in list) {
            val entry = extractMessageFromSbn(sbn)
            if (entry != null) extracted.add(entry)
        }
        if (extracted.isEmpty()) return

        // Insert oldest first so newest stays at index 0 cleanly
        val chronological = extracted.sortedBy { it.timestampMs }
        synchronized(cacheLock) {
            for (entry in chronological) {
                upsertLocked(entry)
            }
        }
    }

    private fun extractMessageFromSbn(sbn: StatusBarNotification?): CachedChatMessage? {
        if (sbn == null) return null
        val pkg = sbn.packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return null
        if (AppLauncher.isPaymentOrBankingPackage(pkg)) return null

        val notif = sbn.notification ?: return null
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null
        if (!isSupportedMessagingApp(pkg, notif.category)) return null

        val extras = notif.extras ?: return null
        var title = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        val baseFallbackText = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT))?.toString()?.trim().orEmpty()

        val stackedParts = mutableListOf<String>()
        val sendersSeen = linkedSetOf<String>()

        // 1. Read ALL MessagingStyle stacked messages chronologically (e.g., all unread WhatsApp messages)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                @Suppress("DEPRECATION")
                val rawMsgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
                if (!rawMsgs.isNullOrEmpty()) {
                    val items = mutableListOf<Pair<String, String>>()
                    for (rawItem in rawMsgs) {
                        val b = rawItem as? Bundle ?: continue
                        val msgTxt = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                        if (msgTxt.isEmpty() || OTP_SENSITIVE_RX.containsMatchIn(msgTxt)) continue
                        var msgSender = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                        if (msgSender.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            @Suppress("DEPRECATION")
                            val person = b.getParcelable<Person>("sender_person")
                            msgSender = person?.name?.toString()?.trim().orEmpty()
                        }
                        if (msgSender.isNotEmpty() && !OTP_SENSITIVE_RX.containsMatchIn(msgSender)) {
                            sendersSeen.add(msgSender)
                            if (title.isEmpty()) title = msgSender
                        }
                        items.add(msgSender to msgTxt)
                    }
                    val includePerSender = sendersSeen.size > 1
                    var lastTxt = ""
                    for ((snd, txtPart) in items) {
                        val formatted = if (includePerSender && snd.isNotEmpty() && !snd.equals(title, ignoreCase = true)) {
                            "$snd: $txtPart"
                        } else {
                            txtPart
                        }
                        if (formatted != lastTxt) {
                            stackedParts.add(formatted)
                            lastTxt = formatted
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // 2. Fallback to InboxStyle stacked lines (EXTRA_TEXT_LINES) in chronological order if EXTRA_MESSAGES was empty
        if (stackedParts.isEmpty()) {
            try {
                val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                if (!lines.isNullOrEmpty()) {
                    val summaryCountRx = Regex("^\\d+\\s+(?:new\\s+)?messages?$|^\\d+\\s+नए\\s+संदेश$", RegexOption.IGNORE_CASE)
                    var lastLine = ""
                    for (cs in lines) {
                        val lineTxt = cs?.toString()?.trim().orEmpty()
                        if (lineTxt.isEmpty() || OTP_SENSITIVE_RX.containsMatchIn(lineTxt)) continue
                        if (lines.size > 1 && summaryCountRx.matches(lineTxt)) continue
                        if (lineTxt != lastLine) {
                            stackedParts.add(lineTxt)
                            lastLine = lineTxt
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val text = if (stackedParts.isNotEmpty()) {
            stackedParts.joinToString(". ")
        } else {
            baseFallbackText
        }

        if (title.isEmpty()) title = friendlyAppLabel(pkg)
        if (text.isEmpty()) return null
        if (OTP_SENSITIVE_RX.containsMatchIn(text) || OTP_SENSITIVE_RX.containsMatchIn(title)) return null

        val replyAction = notif.actions?.firstOrNull { act ->
            act.remoteInputs != null && act.remoteInputs.isNotEmpty()
        }

        val postTs = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        return CachedChatMessage(
            packageName = pkg,
            appLabel = friendlyAppLabel(pkg),
            sender = title.take(60),
            message = text.take(700),
            timestampMs = postTs,
            replyAction = replyAction
        )
    }

    private fun upsertLocked(entry: CachedChatMessage) {
        cachedMessages.removeAll {
            it.packageName == entry.packageName &&
                it.sender == entry.sender &&
                (it.message == entry.message || entry.timestampMs >= it.timestampMs)
        }
        cachedMessages.addFirst(entry)
        while (cachedMessages.size > MAX_CACHE) {
            cachedMessages.removeLast()
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val entry = extractMessageFromSbn(sbn) ?: return
        synchronized(cacheLock) {
            upsertLocked(entry)
        }
        HinataAntiTheftGuardian.inspectIncomingNotificationText(
            applicationContext,
            entry.appLabel,
            entry.sender,
            entry.message
        )
    }
}
