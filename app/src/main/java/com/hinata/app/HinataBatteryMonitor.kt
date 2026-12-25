package com.hinata.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Hinata v31.0 Smart Battery & Device Status Monitor.
 * Reports battery %, charging state, available storage, and network status off the UI thread.
 * Includes a lightweight cooldown-guarded BroadcastReceiver for 100% full & <=15% low alerts.
 */
object HinataBatteryMonitor {

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun getDeviceStatusAsync(context: Context, onResult: (String) -> Unit) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val statusText = queryStatusBlocking(appCtx)
            mainHandler.post { onResult(statusText) }
        }
    }

    fun getBatteryCompactText(context: Context): String {
        val batteryStatus = try {
            context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        } ?: return "Battery unknown"
        val level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pctText = if (level >= 0 && scale > 0) "${(level * 100) / scale}%" else "unknown"
        val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return when (status) {
            BatteryManager.BATTERY_STATUS_FULL -> "$pctText (Full)"
            BatteryManager.BATTERY_STATUS_CHARGING -> "$pctText (Charging)"
            else -> pctText
        }
    }

    private fun queryStatusBlocking(context: Context): String {
        val batteryStatus = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }
        var pctText = "unknown"
        var chargeText = "Not charging"
        if (batteryStatus != null) {
            val level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                val pct = (level * 100) / scale
                pctText = "$pct%"
            }
            val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            chargeText = when (status) {
                BatteryManager.BATTERY_STATUS_FULL -> "Full (100%)"
                BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
                else -> if (isCharging) "Charging" else "Battery par"
            }
        }

        val storageText = try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val availGb = stat.availableBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            String.format(Locale.US, "%.1f GB free", availGb)
        } catch (_: Exception) {
            "Storage check nahi hua"
        }

        val netText = try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            when {
                caps == null -> "Offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi Connected"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data Connected"
                else -> "Internet Connected"
            }
        } catch (_: Exception) {
            "Network unknown"
        }

        return "Battery: $pctText ($chargeText) • Storage: $storageText • Network: $netText."
    }

    fun createBatteryAlertReceiver(onAlert: (String) -> Unit): BroadcastReceiver {
        return object : BroadcastReceiver() {
            private var notifiedFull = false
            private var notifiedLow = false
            private var lastLowAlertMs = 0L

            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level < 0 || scale <= 0) return
                val pct = (level * 100) / scale
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL

                context?.let { HinataAntiTheftGuardian.onBatteryLevelObserved(it, pct, isCharging) }

                if (isCharging) {
                    notifiedLow = false
                    if (pct >= 100 && !notifiedFull) {
                        notifiedFull = true
                        onAlert("Sir, battery 100% full ho gayi hai, charger nikal lein.")
                    } else if (pct < 95) {
                        notifiedFull = false
                    }
                } else {
                    notifiedFull = false
                    if (pct > 20) {
                        notifiedLow = false
                    } else if (pct in 1..15) {
                        val now = System.currentTimeMillis()
                        if (!notifiedLow && now - lastLowAlertMs > 30 * 60_000L) {
                            notifiedLow = true
                            lastLowAlertMs = now
                            onAlert("Sir, battery sirf $pct% bachi hai, charger laga lein.")
                        }
                    }
                }
            }
        }
    }

    /**
     * Builds a crisp Tony Stark Jarvis-style Tactical HUD summary covering Battery, Temp,
     * Network, Storage, Accessibility + Sherpa "Lucy" wake status, Reminders & Exam Coach.
     */
    fun buildJarvisTacticalHud(context: Context): Pair<String, String> {
        val appCtx = context.applicationContext
        var pct = -1
        var charging = false
        var tempC = 0f
        try {
            val bInt = appCtx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            if (bInt != null) {
                val lvl = bInt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scl = bInt.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (lvl >= 0 && scl > 0) pct = (lvl * 100) / scl
                val st = bInt.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                val tTenths = bInt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                if (tTenths > 0) tempC = tTenths / 10f
            }
        } catch (_: Exception) {}

        var netLabel = "Offline"
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val net = cm?.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            netLabel = when {
                caps == null -> "Offline"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "5G/Mobile"
                else -> "Online"
            }
        } catch (_: Exception) {}

        val freeGb = try {
            val stat = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            String.format(java.util.Locale.US, "%.1f GB", stat.availableBytes / (1024.0 * 1024.0 * 1024.0))
        } catch (_: Exception) {
            "N/A"
        }

        val accBound = HinataAccessibilityService.isServiceBound()
        val prefs = appCtx.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val wakeOn = prefs.getBoolean("wake_word_enabled", false)
        val wakeName = prefs.getString("wake_word_name", "Hinata")?.trim().orEmpty().ifEmpty { "Hinata" }
        val remindersCount = try { HinataReminderManager.getTodayReminders(appCtx).size } catch (_: Exception) { 0 }
        val examDb = HinataExamCoachDb(appCtx)
        val (todayMastered, totalMast, totalQ) = try {
            val tm = examDb.getTodayMasteredCount()
            val (t, m, _) = examDb.getOverallCounts()
            Triple(tm, m, t)
        } finally {
            try { examDb.close() } catch (_: Exception) {}
        }

        val batTxt = if (pct >= 0) {
            "$pct%${if (charging) " Charging" else ""}${if (tempC > 0f) " (${String.format(java.util.Locale.US, "%.1f", tempC)}°C)" else ""}"
        } else "N/A"

        val hudPopup = buildString {
            append("⚡ JARVIS HUD\n")
            append("• Battery: $batTxt | Net: $netLabel | Free: $freeGb\n")
            append("• Systems: Acc ${if (accBound) "ON" else "OFF"} | Wake '$wakeName' ${if (wakeOn) "ARMED" else "TAP"}\n")
            append("• Alerts: $remindersCount today | Exam Coach: $todayMastered today ($totalMast/$totalQ)")
        }
        val hudSpeak = buildString {
            append("Tactical report ready Boss! ")
            append("Battery $pct percent${if (charging) " charging" else ""}${if (tempC > 0f) ", temp ${tempC.toInt()} degree" else ""}. ")
            append("Network $netLabel, storage $freeGb free. ")
            append("Accessibility ${if (accBound) "active" else "off"}, wake engine ${if (wakeOn) "armed" else "standby"}. ")
            if (remindersCount > 0) append("$remindersCount reminders pending. ")
            if (totalQ > 0) append("Exam Coach: aaj $todayMastered mastered, total $totalMast out of $totalQ complete.")
        }.trim()
        return hudPopup to hudSpeak
    }
}
