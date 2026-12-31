package com.hinata.app

import android.Manifest
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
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
    @Volatile
    private var torchCallbackRegistered = false
    @Volatile
    private var observedTorchState: Boolean? = null

    private fun ensureTorchCallback(cm: CameraManager) {
        if (torchCallbackRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        torchCallbackRegistered = true
        try {
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    observedTorchState = enabled
                }

                override fun onTorchModeUnavailable(cameraId: String) {
                    observedTorchState = null
                }
            }, mainHandler)
        } catch (_: Exception) {
            torchCallbackRegistered = false
        }
    }

    fun setFlashlight(context: Context, turnOn: Boolean): Pair<Boolean, String> {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return false to "Flashlight hardware available nahi hai."
            ensureTorchCallback(cm)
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
            observedTorchState = null
            cm.setTorchMode(targetId, turnOn)
            // Post-action verification via TorchCallback (with brief check & single retry if needed)
            val snap = observedTorchState
            if (snap != null && snap != turnOn) {
                try { cm.setTorchMode(targetId, turnOn) } catch (_: Exception) {}
                val recheck = observedTorchState
                if (recheck != null && recheck != turnOn) {
                    return false to "Flashlight state confirm nahi hui — camera dusre app mein busy ho sakta hai."
                }
            }
            true to if (turnOn) "Flashlight ON kar di hai." else "Flashlight OFF kar di hai."
        } catch (_: Exception) {
            false to "Flashlight abhi change nahi ho saki (camera busy ya permission block ho sakta hai)."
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
            onResult(ok, if (ok) "Screenshot le liya hai." else "Screenshot nahi ho saka.")
        }, 180L)
    }

    fun adjustVolume(context: Context, mode: String, percent: Int = -1, stream: String = "music"): Pair<Boolean, String> {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return false to "Audio manager nahi mila."
            val isRing = stream.equals("ring", ignoreCase = true) || stream.equals("ringer", ignoreCase = true)
            val streamType = if (isRing) AudioManager.STREAM_RING else AudioManager.STREAM_MUSIC
            val label = if (isRing) "Ring" else "Media"
            val max = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
            val cur = am.getStreamVolume(streamType)
            val target = when {
                mode == "full" -> max
                mode == "mute" -> 0
                mode == "up" -> (cur + (max * 0.2f).roundToInt().coerceAtLeast(1)).coerceAtMost(max)
                mode == "down" -> (cur - (max * 0.2f).roundToInt().coerceAtLeast(1)).coerceAtLeast(0)
                percent in 0..100 -> ((max * percent) / 100f).roundToInt().coerceIn(0, max)
                else -> cur
            }
            am.setStreamVolume(streamType, target, AudioManager.FLAG_SHOW_UI)
            // Post-action verification: confirm AudioManager.getStreamVolume matches target; retry once if needed
            var actual = am.getStreamVolume(streamType)
            if (actual != target) {
                try { am.setStreamVolume(streamType, target, 0) } catch (_: Exception) {}
                actual = am.getStreamVolume(streamType)
            }
            val actualPct = ((actual * 100f) / max).roundToInt()
            if (actual != target && kotlin.math.abs(actual - target) > 1) {
                return false to "$label volume phone ke DND/limit ki wajah se $actualPct% par hi raha."
            }
            val msg = when {
                actual == 0 -> "$label volume mute kar diya."
                actual == max -> "$label volume 100% full kar diya."
                else -> "$label volume $actualPct% par set kar diya."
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
                        if (targetWhatsApp) "Aakhiri screenshot WhatsApp par share ke liye khol diya."
                        else "Aakhiri screenshot share sheet khol di."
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

    data class LiveWeatherReport(
        val ok: Boolean,
        val city: String,
        val tempC: String,
        val condition: String,
        val humidityPct: Int,
        val highC: String,
        val lowC: String,
        val summaryText: String
    )

    private fun wmoWeatherCodeToDesc(code: Int): String {
        return when (code) {
            0 -> "Clear sky"
            1 -> "Mainly clear"
            2 -> "Partly cloudy"
            3 -> "Cloudy"
            45, 48 -> "Fog / mist"
            51, 53, 55 -> "Light drizzle"
            56, 57 -> "Freezing drizzle"
            61, 63 -> "Rain"
            65 -> "Heavy rain"
            66, 67 -> "Freezing rain"
            71, 73, 75, 77 -> "Snow"
            80, 81, 82 -> "Rain showers"
            85, 86 -> "Snow showers"
            95 -> "Thunderstorm"
            96, 99 -> "Thunderstorm with hail"
            else -> "Clear"
        }
    }

    private fun httpGetJsonString(urlStr: String): String {
        var conn: HttpURLConnection? = null
        return try {
            val activeConn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "LucyApp/60.3 (Android)")
                connectTimeout = 5000
                readTimeout = 6000
            }
            conn = activeConn
            if (activeConn.responseCode in 200..299) {
                activeConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun fetchOpenMeteoWeatherBlocking(context: Context): LiveWeatherReport {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val savedCity = prefs.getString("user_city", "Dhaka, Bihar")?.trim().orEmpty().ifEmpty { "Dhaka, Bihar" }

        var lat: Double? = null
        var lon: Double? = null
        var resolvedCity = savedCity

        // 1. Prefer device GPS / Network lastKnownLocation when already permitted
        val hasFine = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            try {
                val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                if (lm != null) {
                    val providers = listOf(
                        LocationManager.GPS_PROVIDER,
                        LocationManager.NETWORK_PROVIDER,
                        LocationManager.PASSIVE_PROVIDER
                    )
                    var bestLoc: Location? = null
                    for (p in providers) {
                        val l = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } ?: continue
                        if (bestLoc == null || l.time > bestLoc.time) {
                            bestLoc = l
                        }
                    }
                    if (bestLoc != null) {
                        lat = bestLoc.latitude
                        lon = bestLoc.longitude
                        try {
                            @Suppress("DEPRECATION")
                            val list = Geocoder(appCtx, Locale.ENGLISH).getFromLocation(lat, lon, 1)
                            val addr = list?.firstOrNull()
                            val locality = addr?.locality?.ifBlank { addr.subAdminArea ?: addr.adminArea } ?: ""
                            if (locality.isNotBlank()) resolvedCity = locality
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }

        // 2. Fallback: Geocode saved city via Open-Meteo Geocoding API (HTTPS)
        if (lat == null || lon == null) {
            val cityQuery = savedCity.substringBefore(',').trim().ifEmpty { "Dhaka" }
            val geoJson = httpGetJsonString(
                "https://geocoding-api.open-meteo.com/v1/search?name=" +
                    URLEncoder.encode(cityQuery, "UTF-8") +
                    "&count=3&language=en&format=json"
            )
            if (geoJson.isNotBlank()) {
                try {
                    val results = JSONObject(geoJson).optJSONArray("results")
                    if (results != null && results.length() > 0) {
                        var chosen = results.getJSONObject(0)
                        for (i in 0 until results.length()) {
                            val r = results.getJSONObject(i)
                            if (r.optString("country_code", "").equals("IN", ignoreCase = true)) {
                                chosen = r
                                break
                            }
                        }
                        lat = chosen.optDouble("latitude", Double.NaN).takeIf { !it.isNaN() }
                        lon = chosen.optDouble("longitude", Double.NaN).takeIf { !it.isNaN() }
                        val name = chosen.optString("name", "").trim()
                        val admin = chosen.optString("admin1", "").trim()
                        if (name.isNotBlank()) {
                            resolvedCity = if (admin.isNotBlank()) "$name, $admin" else name
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // Final safe India coordinate fallback (Dhaka, East Champaran, Bihar)
        val useLat = lat ?: 26.6789
        val useLon = lon ?: 85.1662

        val forecastUrl = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$useLat&longitude=$useLon" +
            "&current=temperature_2m,relative_humidity_2m,weather_code" +
            "&daily=temperature_2m_max,temperature_2m_min" +
            "&timezone=auto"
        val rawForecast = httpGetJsonString(forecastUrl)
        if (rawForecast.isNotBlank()) {
            try {
                val root = JSONObject(rawForecast)
                val cur = root.optJSONObject("current")
                val daily = root.optJSONObject("daily")
                if (cur != null && cur.has("temperature_2m")) {
                    val tempVal = cur.optDouble("temperature_2m").roundToInt().toString()
                    val humVal = cur.optDouble("relative_humidity_2m", 0.0).roundToInt().coerceIn(0, 100)
                    val wmoCode = cur.optInt("weather_code", 0)
                    val cond = wmoWeatherCodeToDesc(wmoCode)
                    val maxArr = daily?.optJSONArray("temperature_2m_max")
                    val minArr = daily?.optJSONArray("temperature_2m_min")
                    val highVal = if (maxArr != null && maxArr.length() > 0) maxArr.optDouble(0).roundToInt().toString() else ""
                    val lowVal = if (minArr != null && minArr.length() > 0) minArr.optDouble(0).roundToInt().toString() else ""
                    val hlPart = if (highVal.isNotEmpty() && lowVal.isNotEmpty()) " High $highVal°C / Low $lowVal°C." else ""
                    val humPart = if (humVal > 0) " Humidity $humVal%." else ""
                    val sum = CommandParser.normalizeDigitsToEnglish("$resolvedCity mein abhi $tempVal°C ($cond) hai.$humPart$hlPart")
                    return LiveWeatherReport(
                        ok = true,
                        city = resolvedCity,
                        tempC = tempVal,
                        condition = cond,
                        humidityPct = humVal,
                        highC = highVal,
                        lowC = lowVal,
                        summaryText = sum
                    )
                }
            } catch (_: Exception) {}
        }

        return LiveWeatherReport(
            ok = false,
            city = resolvedCity,
            tempC = "",
            condition = "",
            humidityPct = 0,
            highC = "",
            lowC = "",
            summaryText = "$resolvedCity ka live mausam abhi fetch nahi ho saka — internet check karke dobara poochhein."
        )
    }

    fun fetchOpenMeteoWeatherAsync(context: Context, onResult: (LiveWeatherReport) -> Unit) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val report = fetchOpenMeteoWeatherBlocking(appCtx)
            mainHandler.post { onResult(report) }
        }
    }
}
