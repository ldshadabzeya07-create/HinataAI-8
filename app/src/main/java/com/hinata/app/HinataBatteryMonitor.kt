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
}
