package com.hinata.app

import android.Manifest
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Hinata v31.0 Quick Hardware, System & Share Controls.
 * Supports Flashlight, Screenshot, Volume, DND/Silent, WiFi/Bluetooth panels,
 * Last Screenshot Share, and Location Share shortcut.
 */
object HinataDeviceControls {

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun setFlashlight(context: Context, turnOn: Boolean): Pair<Boolean, String> {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return false to "Flashlight hardware available nahi hai."
            var backFlashId: String? = null
            var anyFlashId: String? = null
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (!hasFlash) continue
                if (anyFlashId == null) anyFlashId = id
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    backFlashId = id
                    break
                }
            }
            val targetId = backFlashId ?: anyFlashId
                ?: return false to "Is phone mein flashlight nahi mili."
            cm.setTorchMode(targetId, turnOn)
            true to if (turnOn) "Flashlight ON kar di Sir." else "Flashlight OFF kar di Sir."
        } catch (_: Exception) {
            false to "Flashlight abhi change nahi ho saki (camera busy ho sakta hai)."
        }
    }

    fun takeScreenshot(
        hideUiBefore: (() -> Unit)? = null,
        context: Context? = null,
        onResult: (Boolean, String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            onResult(false, "Screenshot voice command Android 9+ par chalta hai.")
            return
        }
        if (HinataAccessibilityService.instance == null) {
            val msg = if (context != null) {
                HinataAccessibilityService.getAccessibilityProblemMessage(context, "Screenshot lene")
            } else {
                "Screenshot lene ke liye Settings mein Accessibility ON karein."
            }
            onResult(false, msg)
            return
        }
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (HinataAccessibilityService.isPaymentOrBankingPackage(fgPkg)) {
            onResult(false, "Safety rule: Payment/banking screen par screenshot automate nahi karti.")
            return
        }
        hideUiBefore?.invoke()
        mainHandler.postDelayed({
            val ok = HinataAccessibilityService.performScreenshot()
            onResult(ok, if (ok) "Screenshot le liya Sir!" else "Screenshot nahi ho saka.")
        }, 180L)
    }

    fun adjustVolume(context: Context, mode: String, percent: Int = -1): Pair<Boolean, String> {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return false to "Audio manager nahi mila."
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val target = when {
                mode == "full" -> max
                mode == "mute" -> 0
                mode == "up" -> (cur + (max * 0.2f).roundToInt().coerceAtLeast(1)).coerceAtMost(max)
                mode == "down" -> (cur - (max * 0.2f).roundToInt().coerceAtLeast(1)).coerceAtLeast(0)
                percent in 0..100 -> ((max * percent) / 100f).roundToInt().coerceIn(0, max)
                else -> cur
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            val outPct = ((target * 100f) / max).roundToInt()
            val msg = when {
                target == 0 -> "Media volume mute kar diya Sir."
                target == max -> "Media volume 100% full kar diya Sir."
                else -> "Media volume $outPct% par set kar diya Sir."
            }
            true to msg
        } catch (_: Exception) {
            false to "Volume change nahi ho saka."
        }
    }

    fun toggleDnd(context: Context, enable: Boolean): Pair<Boolean, String> {
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false to "Notification manager nahi mila."
            if (!nm.isNotificationPolicyAccessGranted) {
                val i = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                return false to "DND / Silent mode ke liye Do Not Disturb access allow karein."
            }
            nm.setInterruptionFilter(
                if (enable) NotificationManager.INTERRUPTION_FILTER_ALARMS
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.ringerMode = if (enable) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
            } catch (_: Exception) {}
            true to if (enable) "Silent / DND mode ON kar diya Sir." else "Silent / DND mode OFF kar diya — normal mode chalu."
        } catch (_: Exception) {
            false to "DND mode change nahi ho saka."
        }
    }

    fun openWifiPanel(context: Context): Pair<Boolean, String> {
        return try {
            val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            } else {
                Settings.ACTION_WIFI_SETTINGS
            }
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true to "Wi-Fi aur Internet panel khol diya Sir."
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true to "Wi-Fi settings khol di Sir."
            } catch (_: Exception) {
                false to "Wi-Fi panel nahi khul saka."
            }
        }
    }

    fun openBluetoothSettings(context: Context): Pair<Boolean, String> {
        return try {
            context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true to "Bluetooth settings khol di Sir."
        } catch (_: Exception) {
            false to "Bluetooth settings nahi khul sakin."
        }
    }

    fun hasMediaImagePermission(context: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun shareLastScreenshotAsync(
        context: Context,
        targetWhatsApp: Boolean,
        onResult: (Boolean, String) -> Unit
    ) {
        val appCtx = context.applicationContext
        if (!hasMediaImagePermission(appCtx)) {
            mainHandler.post {
                onResult(false, "Screenshot share karne ke liye Photos/Images permission allow karein.")
            }
            return
        }
        bgExecutor.execute {
            val shotUri = queryLatestScreenshotUri(appCtx)
            mainHandler.post {
                if (shotUri == null) {
                    onResult(false, "Phone mein koi recent screenshot nahi mila.")
                    return@post
                }
                try {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_STREAM, shotUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (targetWhatsApp) {
                            setPackage("com.whatsapp")
                        }
                    }
                    val launchIntent = if (targetWhatsApp) {
                        shareIntent
                    } else {
                        Intent.createChooser(shareIntent, "Share Screenshot").apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }
                    appCtx.startActivity(launchIntent)
                    onResult(
                        true,
                        if (targetWhatsApp) "Aakhiri screenshot WhatsApp par share ke liye khol diya Sir!"
                        else "Aakhiri screenshot share sheet khol di Sir!"
                    )
                } catch (_: Exception) {
                    if (targetWhatsApp) {
                        try {
                            val fallback = Intent(Intent.ACTION_SEND).apply {
                                type = "image/*"
                                putExtra(Intent.EXTRA_STREAM, shotUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            appCtx.startActivity(Intent.createChooser(fallback, "Share Screenshot").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            onResult(true, "Share sheet khol di Sir — WhatsApp chunein.")
                        } catch (_: Exception) {
                            onResult(false, "Screenshot share nahi ho saka.")
                        }
                    } else {
                        onResult(false, "Screenshot share nahi ho saka.")
                    }
                }
            }
        }
    }

    private fun queryLatestScreenshotUri(context: Context): Uri? {
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val proj = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED
        )
        val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        try {
            val selection = "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ? OR ${MediaStore.Images.Media.BUCKET_DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%Screenshot%", "%Screenshot%")
            context.contentResolver.query(uri, proj, selection, args, sort)?.use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                    return ContentUris.withAppendedId(uri, id)
                }
            }
        } catch (_: Exception) {}
        return try {
            context.contentResolver.query(uri, proj, null, null, sort)?.use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                    ContentUris.withAppendedId(uri, id)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun openLocationShare(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        try {
            val mapIntent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=my+location")).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(mapIntent)
            return true to "Google Maps khol diya Sir — neeche Share Location par tap karein."
        } catch (_: Exception) {}
        return try {
            val webMap = Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=my+location")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(webMap)
            true to "Maps khol diya Sir — yahan se apni location share kar sakte hain."
        } catch (_: Exception) {
            false to "Location share app nahi khul saka."
        }
    }

    /**
     * Safely adjusts screen brightness ONLY when Android's Settings.System.canWrite(context) is granted.
     */
    fun setComfortableBrightness(context: Context, levelPercent: Int): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val pct = levelPercent.coerceIn(5, 100)
        return try {
            if (!android.provider.Settings.System.canWrite(appCtx)) {
                false to "brightness system permission pending"
            } else {
                val val255 = ((pct * 255) / 100).coerceIn(12, 255)
                android.provider.Settings.System.putInt(
                    appCtx.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                android.provider.Settings.System.putInt(
                    appCtx.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                    val255
                )
                true to "brightness $pct%"
            }
        } catch (_: Exception) {
            false to "brightness unchanged"
        }
    }
}
