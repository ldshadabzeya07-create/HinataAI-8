package com.hinata.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.URL
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Private, strictly opt-in Personal Anti-Theft Guardian ("Hinata Find My Phone").
 * - Strictly locked behind LD50K Creator Mode; master toggle defaults to OFF.
 * - Uses hardware-backed AndroidKeyStore AES-GCM encryption when available for stored credentials.
 * - Zero stealth spying (no camera/call recording) and zero SMS permissions (uses NotificationListener).
 * - TLS/HTTPS only for Gmail SMTP (port 465), HTTPS webhooks, and Telegram Bot API backup.
 */
object HinataAntiTheftGuardian {

    private const val PREFS_NAME = "hinata_antitheft_prefs"
    private const val KEYSTORE_ALIAS = "hinata_antitheft_aes_v1"
    private const val KEY_ENABLED = "antitheft_enabled"
    private const val KEY_LOW_BATT_BEACON = "antitheft_low_batt_beacon"
    private const val KEY_SECRET_ENC = "antitheft_secret_enc"
    private const val KEY_EMAIL_ENC = "antitheft_email_enc"
    private const val KEY_SMTP_PASS_ENC = "antitheft_smtp_pass_enc"
    private const val KEY_WEBHOOK_ENC = "antitheft_webhook_enc"
    private const val KEY_TG_TOKEN_ENC = "antitheft_tg_token_enc"
    private const val KEY_TG_CHAT_ENC = "antitheft_tg_chat_enc"

    private const val RING_DURATION_MS = 30_000L
    private const val NOTIF_CHANNEL_ID = "hinata_antitheft_channel"
    private const val NOTIF_RING_ID = 4401

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ringLock = Any()

    @Volatile
    private var isRinging = false
    private var ringPlayer: MediaPlayer? = null
    private var savedAlarmVolume: Int = -1
    private var ringOverlayView: View? = null
    private val ringStopRunnable = Runnable {
        appContextRef?.let { stopRingAlert(it) }
    }
    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var lastCommandTriggerMs: Long = 0L
    @Volatile
    private var lastCommandSignature: String = ""

    @Volatile
    private var beacon10Sent = false
    @Volatile
    private var beacon5Sent = false
    @Volatile
    private var lastBeaconSentAtMs = 0L

    fun isEnabled(context: Context): Boolean {
        if (!HinataMemoryDb.isCreatorUnlocked(context)) return false
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
    }

    fun isLowBatteryBeaconEnabled(context: Context): Boolean {
        if (!isEnabled(context)) return false
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOW_BATT_BEACON, false)
    }

    fun isRingingNow(): Boolean = isRinging

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        if (!HinataMemoryDb.isCreatorUnlocked(context)) return false
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) stopRingAlert(context)
        return enabled
    }

    fun hasFineLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    fun hasCoarseLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    fun hasBackgroundLocationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return hasFineLocationPermission(context)
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    // ---- AndroidKeyStore AES-GCM Encryption Helpers ----

    private fun getOrCreateAesKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            gen.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    private fun encryptField(plain: String): String {
        val clean = plain.trim()
        if (clean.isEmpty()) return ""
        return try {
            val key = getOrCreateAesKey() ?: return "P:" + Base64.encodeToString(clean.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val enc = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val encB64 = Base64.encodeToString(enc, Base64.NO_WRAP)
            "K1:$ivB64:$encB64"
        } catch (_: Exception) {
            "P:" + Base64.encodeToString(clean.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    private fun decryptField(stored: String): String {
        val s = stored.trim()
        if (s.isEmpty()) return ""
        return try {
            when {
                s.startsWith("K1:") -> {
                    val parts = s.split(":")
                    if (parts.size != 3) return ""
                    val iv = Base64.decode(parts[1], Base64.NO_WRAP)
                    val enc = Base64.decode(parts[2], Base64.NO_WRAP)
                    val key = getOrCreateAesKey() ?: return ""
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                    String(cipher.doFinal(enc), Charsets.UTF_8)
                }
                s.startsWith("P:") -> {
                    String(Base64.decode(s.removePrefix("P:"), Base64.NO_WRAP), Charsets.UTF_8)
                }
                else -> s
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun readSecret(context: Context, key: String): String {
        val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty()
        return decryptField(raw)
    }

    fun getConfigJson(context: Context): JSONObject {
        if (!HinataMemoryDb.isCreatorUnlocked(context)) {
            return JSONObject().put("ok", false).put("error", "Creator access required")
        }
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val secret = readSecret(appCtx, KEY_SECRET_ENC)
        val email = readSecret(appCtx, KEY_EMAIL_ENC)
        val smtpPass = readSecret(appCtx, KEY_SMTP_PASS_ENC)
        val webhook = readSecret(appCtx, KEY_WEBHOOK_ENC)
        val tgToken = readSecret(appCtx, KEY_TG_TOKEN_ENC)
        val tgChat = readSecret(appCtx, KEY_TG_CHAT_ENC)

        return JSONObject().apply {
            put("ok", true)
            put("enabled", prefs.getBoolean(KEY_ENABLED, false))
            put("lowBatteryBeacon", prefs.getBoolean(KEY_LOW_BATT_BEACON, false))
            put("email", email)
            put("hasSmtpPass", smtpPass.isNotEmpty())
            put("hasSecret", secret.isNotEmpty())
            put("secretMask", if (secret.length >= 4) secret.take(2) + "***" + secret.takeLast(2) else if (secret.isNotEmpty()) "***" else "")
            put("webhookUrl", webhook)
            put("hasTgToken", tgToken.isNotEmpty())
            put("tgChatId", tgChat)
            put("fineLocationPerm", hasFineLocationPermission(appCtx) || hasCoarseLocationPermission(appCtx))
            put("bgLocationPerm", hasBackgroundLocationPermission(appCtx))
            put("notifAccess", HinataNotificationListener.isListenerEnabled(appCtx))
            put("notifConnected", HinataNotificationListener.isListenerConnected())
            put("ringing", isRinging)
        }
    }

    fun saveConfigJson(context: Context, rawJson: String): JSONObject {
        if (!HinataMemoryDb.isCreatorUnlocked(context)) {
            return JSONObject().put("ok", false).put("error", "Creator access required")
        }
        return try {
            val appCtx = context.applicationContext
            val obj = JSONObject(rawJson)
            val ed = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()

            if (obj.has("enabled")) ed.putBoolean(KEY_ENABLED, obj.optBoolean("enabled", false))
            if (obj.has("lowBatteryBeacon")) ed.putBoolean(KEY_LOW_BATT_BEACON, obj.optBoolean("lowBatteryBeacon", false))

            if (obj.has("secret")) {
                val sec = obj.optString("secret", "").trim()
                if (sec.isNotEmpty()) {
                    if (sec.length < 4) {
                        return JSONObject().put("ok", false).put("error", "Secret trigger phrase kam se kam 4 characters ka rakhein.")
                    }
                    ed.putString(KEY_SECRET_ENC, encryptField(sec))
                }
            }
            if (obj.has("email")) {
                ed.putString(KEY_EMAIL_ENC, encryptField(obj.optString("email", "").trim()))
            }
            if (obj.has("smtpPass")) {
                val sp = obj.optString("smtpPass", "").replace(" ", "").trim()
                if (sp.isNotEmpty()) {
                    ed.putString(KEY_SMTP_PASS_ENC, encryptField(sp))
                } else if (obj.optBoolean("clearSmtpPass", false)) {
                    ed.remove(KEY_SMTP_PASS_ENC)
                }
            }
            if (obj.has("webhookUrl")) {
                val wh = obj.optString("webhookUrl", "").trim()
                if (wh.isNotEmpty() && !wh.startsWith("https://")) {
                    return JSONObject().put("ok", false).put("error", "Webhook URL sirf https:// hona chahiye.")
                }
                ed.putString(KEY_WEBHOOK_ENC, encryptField(wh))
            }
            if (obj.has("tgToken")) {
                val tk = obj.optString("tgToken", "").trim()
                if (tk.isNotEmpty()) {
                    ed.putString(KEY_TG_TOKEN_ENC, encryptField(tk))
                } else if (obj.optBoolean("clearTgToken", false)) {
                    ed.remove(KEY_TG_TOKEN_ENC)
                }
            }
            if (obj.has("tgChatId")) {
                ed.putString(KEY_TG_CHAT_ENC, encryptField(obj.optString("tgChatId", "").trim()))
            }
            ed.apply()
            getConfigJson(appCtx).put("saved", true)
        } catch (ex: Exception) {
            JSONObject().put("ok", false).put("error", ex.message ?: "Save error")
        }
    }

    // ---- Incoming Notification Command Matcher ----

    fun inspectIncomingNotificationText(context: Context, appLabel: String, sender: String, text: String) {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) return
        val secret = readSecret(appCtx, KEY_SECRET_ENC).trim()
        if (secret.length < 4 || text.isBlank()) return

        val esc = Regex.escape(secret)
        val cmdRx = Regex(
            "(?:^|[\\s,:;.!?])$esc\\s+(LOCATE|RING|SOS)(?:$|[\\s,:;.!?])",
            RegexOption.IGNORE_CASE
        )
        val match = cmdRx.find(text) ?: return
        val cmdType = match.groupValues[1].uppercase(Locale.ROOT)
        val now = SystemClock.elapsedRealtime()
        val sig = "$cmdType:${sender.take(24)}"
        if (sig == lastCommandSignature && (now - lastCommandTriggerMs) < 12_000L) {
            return
        }
        lastCommandSignature = sig
        lastCommandTriggerMs = now

        Thread {
            when (cmdType) {
                "RING" -> {
                    triggerRingAlert(appCtx)
                    sendFindMyPhoneAlertBlocking(appCtx, reason = "Remote RING Trigger ($appLabel: $sender)")
                }
                "SOS" -> {
                    triggerRingAlert(appCtx)
                    sendFindMyPhoneAlertBlocking(appCtx, reason = "Remote SOS Trigger ($appLabel: $sender)")
                }
                else -> {
                    sendFindMyPhoneAlertBlocking(appCtx, reason = "Remote LOCATE Trigger ($appLabel: $sender)")
                }
            }
        }.apply {
            name = "Hinata-AntiTheftTrigger"
            isDaemon = true
        }.start()
    }

    // ---- Low-Battery Auto-Beacon Hook ----

    fun onBatteryLevelObserved(context: Context, pct: Int, isCharging: Boolean) {
        val appCtx = context.applicationContext
        if (!isLowBatteryBeaconEnabled(appCtx)) return

        if (isCharging || pct >= 18) {
            beacon10Sent = false
            beacon5Sent = false
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (pct in 6..10 && !beacon10Sent && (now - lastBeaconSentAtMs) > 20 * 60_000L) {
            beacon10Sent = true
            lastBeaconSentAtMs = now
            Thread {
                sendFindMyPhoneAlertBlocking(appCtx, reason = "Auto Low-Battery Beacon ($pct%)")
            }.apply { name = "Hinata-BattBeacon10"; isDaemon = true }.start()
        } else if (pct in 1..5 && !beacon5Sent && (now - lastBeaconSentAtMs) > 10 * 60_000L) {
            beacon5Sent = true
            lastBeaconSentAtMs = now
            Thread {
                sendFindMyPhoneAlertBlocking(appCtx, reason = "CRITICAL Battery Last-Location Beacon ($pct%)")
            }.apply { name = "Hinata-BattBeacon5"; isDaemon = true }.start()
        }
    }

    // ---- Location + Battery + Network Capture & Delivery ----

    data class DeviceTelemetry(
        val lat: Double?,
        val lng: Double?,
        val accuracyM: Float?,
        val providerLabel: String,
        val batteryPct: Int,
        val charging: Boolean,
        val networkType: String,
        val istTimestamp: String
    ) {
        val mapsUrl: String
            get() = if (lat != null && lng != null) {
                String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", lat, lng)
            } else {
                ""
            }
    }

    fun sendFindMyPhoneAlertBlocking(context: Context, reason: String): JSONObject {
        val appCtx = context.applicationContext
        val telemetry = collectTelemetryBlocking(appCtx)

        val subject = "Hinata Find My Phone — $reason (${telemetry.batteryPct}% Battery)"
        val body = buildString {
            append("HINATA FIND MY PHONE ALERT\n")
            append("Reason: ").append(reason).append("\n")
            append("Time (IST): ").append(telemetry.istTimestamp).append("\n")
            append("Battery: ").append(telemetry.batteryPct).append("%")
            if (telemetry.charging) append(" (Charging)")
            append("\n")
            append("Network: ").append(telemetry.networkType).append("\n")
            if (telemetry.lat != null && telemetry.lng != null) {
                append(String.format(Locale.US, "Coordinates: %.6f, %.6f", telemetry.lat, telemetry.lng)).append("\n")
                if (telemetry.accuracyM != null) {
                    append(String.format(Locale.US, "Accuracy: ~%.0fm (%s)\n", telemetry.accuracyM, telemetry.providerLabel))
                } else {
                    append("Source: ").append(telemetry.providerLabel).append("\n")
                }
                append("Google Maps: ").append(telemetry.mapsUrl).append("\n")
            } else {
                append("GPS Location: Unavailable (Location permission off or GPS disabled on phone)\n")
            }
        }

        val email = readSecret(appCtx, KEY_EMAIL_ENC)
        val smtpPass = readSecret(appCtx, KEY_SMTP_PASS_ENC)
        val webhook = readSecret(appCtx, KEY_WEBHOOK_ENC)
        val tgToken = readSecret(appCtx, KEY_TG_TOKEN_ENC)
        val tgChat = readSecret(appCtx, KEY_TG_CHAT_ENC)

        val channels = JSONArray()
        var anyDelivered = false

        if (email.isNotEmpty() && smtpPass.isNotEmpty()) {
            val smtpRes = sendGmailTlsSmtp(email, smtpPass, email, subject, body)
            if (smtpRes.first) anyDelivered = true
            channels.put("Gmail TLS: ${smtpRes.second}")
            if (!smtpRes.first) {
                HinataBlackBoxLogger.record(appCtx, "ANTI_THEFT", "SMTP_FAIL", smtpRes.second)
            }
        } else if (email.isNotEmpty() && webhook.isEmpty()) {
            channels.put("Gmail TLS: Skipped (App Password missing)")
        }

        if (webhook.startsWith("https://")) {
            val whRes = sendHttpsWebhook(webhook, subject, body, email, telemetry)
            if (whRes.first) anyDelivered = true
            channels.put("HTTPS Webhook: ${whRes.second}")
            if (!whRes.first) {
                HinataBlackBoxLogger.record(appCtx, "ANTI_THEFT", "WEBHOOK_FAIL", whRes.second)
            }
        }

        if (tgToken.isNotEmpty() && tgChat.isNotEmpty()) {
            val tgRes = sendTelegramAlert(tgToken, tgChat, body)
            if (tgRes.first) anyDelivered = true
            channels.put("Telegram: ${tgRes.second}")
            if (!tgRes.first) {
                HinataBlackBoxLogger.record(appCtx, "ANTI_THEFT", "TG_FAIL", tgRes.second)
            }
        }

        if (channels.length() == 0) {
            channels.put("No recovery channel configured (enter Gmail App Password, HTTPS Webhook, or Telegram Bot)")
        } else if (anyDelivered) {
            HinataBlackBoxLogger.record(appCtx, "ANTI_THEFT", "ALERT_SENT", reason)
        }

        return JSONObject().apply {
            put("ok", anyDelivered)
            put("reason", reason)
            put("mapsUrl", telemetry.mapsUrl)
            put("batteryPct", telemetry.batteryPct)
            put("istTimestamp", telemetry.istTimestamp)
            put("networkType", telemetry.networkType)
            put("providerLabel", telemetry.providerLabel)
            put("channels", channels)
        }
    }

    @SuppressLint("MissingPermission")
    private fun collectTelemetryBlocking(context: Context): DeviceTelemetry {
        var battPct = -1
        var charging = false
        try {
            val bs = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (bs != null) {
                val lvl = bs.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scl = bs.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (lvl >= 0 && scl > 0) battPct = (lvl * 100) / scl
                val st = bs.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            }
        } catch (_: Exception) {}

        val netType = try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            when {
                caps == null -> "Offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
                else -> "Online"
            }
        } catch (_: Exception) { "Unknown" }

        val istFmt = SimpleDateFormat("dd MMM yyyy, hh:mm:ss a 'IST'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
        val istTime = istFmt.format(Date())

        val hasLocPerm = hasFineLocationPermission(context) || hasCoarseLocationPermission(context)
        if (!hasLocPerm) {
            return DeviceTelemetry(null, null, null, "No Location Permission", battPct, charging, netType, istTime)
        }

        val freshLoc = fetchFreshOrLastLocation(context)
        return if (freshLoc != null) {
            DeviceTelemetry(
                lat = freshLoc.latitude,
                lng = freshLoc.longitude,
                accuracyM = if (freshLoc.hasAccuracy()) freshLoc.accuracy else null,
                providerLabel = freshLoc.provider ?: "location",
                batteryPct = battPct,
                charging = charging,
                networkType = netType,
                istTimestamp = istTime
            )
        } else {
            DeviceTelemetry(null, null, null, "Location Unavailable", battPct, charging, netType, istTime)
        }
    }

    @SuppressLint("MissingPermission")
    private fun fetchFreshOrLastLocation(context: Context): Location? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }

        val bestRef = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        val cancelSignals = ArrayList<CancellationSignal>()
        var ht: HandlerThread? = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                for (p in providers) {
                    val enabled = try { lm.isProviderEnabled(p) } catch (_: Exception) { false }
                    if (!enabled) continue
                    val cs = CancellationSignal()
                    cancelSignals.add(cs)
                    try {
                        lm.getCurrentLocation(p, cs, context.mainExecutor) { loc ->
                            if (loc != null) {
                                val prev = bestRef.get()
                                if (prev == null || loc.accuracy < prev.accuracy) {
                                    bestRef.set(loc)
                                }
                                latch.countDown()
                            }
                        }
                    } catch (_: Exception) {}
                }
                latch.await(9500L, TimeUnit.MILLISECONDS)
            } else {
                val thread = HandlerThread("Hinata-LocFix").apply { start() }
                ht = thread
                val looper = thread.looper
                val listener = object : LocationListener {
                    override fun onLocationChanged(loc: Location) {
                        val prev = bestRef.get()
                        if (prev == null || loc.accuracy < prev.accuracy) bestRef.set(loc)
                        latch.countDown()
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                    val enabled = try { lm.isProviderEnabled(p) } catch (_: Exception) { false }
                    if (!enabled) continue
                    try {
                        @Suppress("DEPRECATION")
                        lm.requestSingleUpdate(p, listener, looper)
                    } catch (_: Exception) {}
                }
                latch.await(9500L, TimeUnit.MILLISECONDS)
                try { lm.removeUpdates(listener) } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        } finally {
            for (cs in cancelSignals) {
                try { cs.cancel() } catch (_: Exception) {}
            }
            try { ht?.quitSafely() } catch (_: Exception) {}
        }

        bestRef.get()?.let { return it }

        // Fallback to best last-known location across providers
        var bestLast: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            val l = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } ?: continue
            if (bestLast == null || l.time > bestLast.time) {
                bestLast = l
            }
        }
        return bestLast
    }

    // ---- Direct Gmail TLS SMTP (Port 465, Zero External Dependencies) ----

    private fun sendGmailTlsSmtp(
        senderEmail: String,
        appPassword: String,
        toEmail: String,
        subject: String,
        body: String
    ): Pair<Boolean, String> {
        var socket: SSLSocket? = null
        return try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val s = factory.createSocket("smtp.gmail.com", 465) as SSLSocket
            socket = s
            s.soTimeout = 9000
            s.startHandshake()

            val reader = BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8))
            val writer = OutputStreamWriter(s.outputStream, Charsets.UTF_8)

            fun readResp(): String {
                val sb = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    sb.append(line).append("\n")
                    if (line.length < 4 || line[3] != '-') break
                }
                return sb.toString().trim()
            }

            fun cmd(line: String, expectedPrefix: String): Boolean {
                writer.write(line)
                writer.write("\r\n")
                writer.flush()
                val r = readResp()
                return r.startsWith(expectedPrefix)
            }

            val greet = readResp()
            if (!greet.startsWith("220")) return false to "SMTP greeting failed"
            if (!cmd("EHLO localhost", "250")) return false to "SMTP EHLO failed"
            if (!cmd("AUTH LOGIN", "334")) return false to "SMTP AUTH failed"
            val userB64 = Base64.encodeToString(senderEmail.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            if (!cmd(userB64, "334")) return false to "SMTP email rejected"
            val passB64 = Base64.encodeToString(appPassword.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            if (!cmd(passB64, "235")) return false to "Gmail App Password rejected (2FA App Password check karein)"
            if (!cmd("MAIL FROM:<$senderEmail>", "250")) return false to "MAIL FROM rejected"
            if (!cmd("RCPT TO:<$toEmail>", "250")) return false to "RCPT TO rejected"
            if (!cmd("DATA", "354")) return false to "SMTP DATA rejected"

            val safeBody = body.replace("\r\n.", "\r\n..").replace("\n.", "\n..")
            val mime = buildString {
                append("From: Hinata Find My Phone <").append(senderEmail).append(">\r\n")
                append("To: <").append(toEmail).append(">\r\n")
                append("Subject: ").append(subject).append("\r\n")
                append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
                append(safeBody.replace("\n", "\r\n")).append("\r\n.")
            }
            if (!cmd(mime, "250")) return false to "Message body rejected"
            try { cmd("QUIT", "221") } catch (_: Exception) {}
            true to "Sent OK"
        } catch (ex: Exception) {
            false to (ex.message?.take(60) ?: "SMTP TLS error")
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun sendHttpsWebhook(
        webhookUrl: String,
        subject: String,
        body: String,
        email: String,
        telemetry: DeviceTelemetry
    ): Pair<Boolean, String> {
        var conn: HttpsURLConnection? = null
        return try {
            val active = (URL(webhookUrl).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "HinataAI/44.0")
            }
            conn = active
            val payload = JSONObject().apply {
                put("event", "hinata_find_my_phone")
                put("title", subject)
                put("subject", subject)
                put("text", body)
                put("message", body)
                put("email", email)
                put("batteryPct", telemetry.batteryPct)
                put("charging", telemetry.charging)
                put("network", telemetry.networkType)
                put("istTime", telemetry.istTimestamp)
                put("mapsUrl", telemetry.mapsUrl)
                if (telemetry.lat != null) put("latitude", telemetry.lat)
                if (telemetry.lng != null) put("longitude", telemetry.lng)
            }.toString()
            OutputStreamWriter(active.outputStream, Charsets.UTF_8).use { it.write(payload) }
            val code = active.responseCode
            if (code in 200..299) true to "Sent OK (HTTP $code)" else false to "HTTP $code"
        } catch (ex: Exception) {
            false to (ex.message?.take(60) ?: "Webhook error")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun sendTelegramAlert(botToken: String, chatId: String, text: String): Pair<Boolean, String> {
        var conn: HttpsURLConnection? = null
        return try {
            val url = "https://api.telegram.org/bot${Uri.encode(botToken)}/sendMessage"
            val active = (URL(url).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4500
                readTimeout = 5500
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn = active
            val body = JSONObject().apply {
                put("chat_id", chatId)
                put("text", text)
                put("disable_web_page_preview", false)
            }.toString()
            OutputStreamWriter(active.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = active.responseCode
            if (code in 200..299) true to "Sent OK" else false to "HTTP $code"
        } catch (ex: Exception) {
            false to (ex.message?.take(60) ?: "Telegram error")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    // ---- 30-Second Loud Ring Siren & Stop Controls ----

    fun triggerRingAlert(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        mainHandler.post {
            synchronized(ringLock) {
                stopRingInternalLocked(appCtx)
                isRinging = true
                try {
                    val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    if (am != null) {
                        savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
                        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                        am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
                    }
                    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    val mp = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        setDataSource(appCtx, uri)
                        isLooping = true
                        setVolume(1.0f, 1.0f)
                        prepare()
                        start()
                    }
                    ringPlayer = mp
                    postRingStopNotification(appCtx)
                    showStopRingOverlayIfAllowed(appCtx)
                    mainHandler.removeCallbacks(ringStopRunnable)
                    mainHandler.postDelayed(ringStopRunnable, RING_DURATION_MS)
                } catch (ex: Exception) {
                    HinataBlackBoxLogger.record(appCtx, "ANTI_THEFT", "RING_ERR", ex.message ?: "Ring failed")
                    stopRingInternalLocked(appCtx)
                }
            }
        }
    }

    fun stopRingAlert(context: Context) {
        val appCtx = context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            synchronized(ringLock) { stopRingInternalLocked(appCtx) }
        } else {
            mainHandler.post {
                synchronized(ringLock) { stopRingInternalLocked(appCtx) }
            }
        }
    }

    private fun stopRingInternalLocked(appCtx: Context) {
        mainHandler.removeCallbacks(ringStopRunnable)
        isRinging = false
        try {
            ringPlayer?.stop()
            ringPlayer?.release()
        } catch (_: Exception) {}
        ringPlayer = null

        if (savedAlarmVolume >= 0) {
            try {
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0)
            } catch (_: Exception) {}
            savedAlarmVolume = -1
        }
        try {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_RING_ID)
        } catch (_: Exception) {}
        removeStopOverlay(appCtx)
    }

    private fun postRingStopNotification(appCtx: Context) {
        try {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "Hinata Find My Phone",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Active Find My Phone ring alert"
                }
                nm.createNotificationChannel(ch)
            }
            val stopIntent = Intent(appCtx, AntiTheftStopReceiver::class.java).apply {
                action = AntiTheftStopReceiver.ACTION_STOP_RING
            }
            val stopFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val stopPi = PendingIntent.getBroadcast(appCtx, 4401, stopIntent, stopFlags)
            val openPi = PendingIntent.getActivity(
                appCtx,
                4402,
                Intent(appCtx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                stopFlags
            )

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(appCtx, NOTIF_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(appCtx)
            }
            val notif = builder
                .setContentTitle("Hinata Find My Phone Alarm")
                .setContentText("Ringing loud for 30s — tap Stop Alarm to silence")
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Alarm", stopPi)
                .build()
            nm.notify(NOTIF_RING_ID, notif)
        } catch (_: Exception) {}
    }

    private fun showStopRingOverlayIfAllowed(appCtx: Context) {
        if (!Settings.canDrawOverlays(appCtx) || ringOverlayView != null) return
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            val btn = Button(appCtx).apply {
                text = "🔔 Find My Phone Ringing • TAP TO STOP"
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(40, 28, 40, 28)
                background = GradientDrawable().apply {
                    cornerRadius = 48f
                    setColor(Color.parseColor("#DC2626"))
                    setStroke(3, Color.parseColor("#FCA5A5"))
                }
                setOnClickListener { stopRingAlert(appCtx) }
            }
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = 140
            }
            wm.addView(btn, params)
            ringOverlayView = btn
        } catch (_: Exception) {}
    }

    private fun removeStopOverlay(appCtx: Context) {
        val v = ringOverlayView ?: return
        ringOverlayView = null
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.removeView(v)
        } catch (_: Exception) {}
    }
}
