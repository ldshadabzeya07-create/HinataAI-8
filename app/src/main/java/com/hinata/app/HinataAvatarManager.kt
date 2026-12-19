package com.hinata.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Manages auto-download of the default lightweight 3D VRM avatar and streaming import of
 * user-selected custom .vrm files up to 50 MB without WebView base64 OOM crashes (v40.0).
 */
object HinataAvatarManager {

    const val DEFAULT_VRM_URL =
        "https://raw.githubusercontent.com/pixiv/three-vrm/dev/packages/three-vrm/examples/models/VRM1_Constraint_Twist_Sample.vrm"
    const val MAX_CUSTOM_VRM_BYTES = 50L * 1024L * 1024L
    const val SERVE_ORIGIN = "https://hinata.local"
    const val SERVE_DEFAULT_PATH = "/avatar.vrm"
    const val SERVE_CUSTOM_PATH = "/custom_avatar.vrm"
    const val LEGACY_SERVE_ORIGIN = "https://appassets.hinata.local"
    const val LEGACY_DEFAULT_PATH = "/avatars/default_hinata.vrm"
    const val LEGACY_CUSTOM_PATH = "/avatars/custom_hinata.vrm"
    const val SERVE_DEFAULT_URL = SERVE_ORIGIN + SERVE_DEFAULT_PATH
    const val SERVE_CUSTOM_URL = SERVE_ORIGIN + SERVE_CUSTOM_PATH

    private const val AVATARS_DIR = "avatars"
    private const val DEFAULT_FILE_NAME = "default_hinata.vrm"
    private const val DEFAULT_PART_NAME = "default_hinata.vrm.part"
    private const val CUSTOM_FILE_NAME = "custom_hinata.vrm"
    private const val CUSTOM_PART_NAME = "custom_hinata.vrm.part"
    private const val PREF_NAME = "hinata_prefs"
    private const val KEY_MODE_ENABLED = "avatar_3d_mode_enabled"
    private const val KEY_CUSTOM_NAME = "avatar_custom_vrm_name"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    @Volatile
    var isDownloading: Boolean = false
        private set

    @Volatile
    var downloadPercent: Int = 0
        private set

    @Volatile
    var lastError: String = ""
        private set

    private val listeners = CopyOnWriteArrayList<(Int, Boolean, String) -> Unit>()

    private fun getAvatarsDir(context: Context): File = File(context.applicationContext.filesDir, AVATARS_DIR)
    fun getDefaultVrmFile(context: Context): File = File(getAvatarsDir(context), DEFAULT_FILE_NAME)
    fun getCustomVrmFile(context: Context): File = File(getAvatarsDir(context), CUSTOM_FILE_NAME)

    fun hasDefaultVrm(context: Context): Boolean {
        val f = getDefaultVrmFile(context)
        return f.exists() && f.length() > 100_000L
    }

    fun hasCustomVrm(context: Context): Boolean {
        val f = getCustomVrmFile(context)
        return f.exists() && f.length() > 1024L
    }

    fun isModeEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MODE_ENABLED, false)
    }

    fun setModeEnabled(context: Context, enabled: Boolean): Boolean {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MODE_ENABLED, enabled).apply()
        return enabled
    }

    fun getCustomVrmName(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_NAME, "")?.trim().orEmpty()
    }

    fun getStatusJson(context: Context): JSONObject {
        val hasCustom = hasCustomVrm(context)
        val hasDefault = hasDefaultVrm(context)
        val customName = if (hasCustom) getCustomVrmName(context).ifEmpty { "Custom VRM" } else ""
        val activeUrl = when {
            hasCustom -> SERVE_CUSTOM_URL
            hasDefault -> SERVE_DEFAULT_URL
            else -> ""
        }
        val activeLabel = when {
            hasCustom -> customName
            hasDefault -> "Hinata 3D Avatar"
            else -> ""
        }
        return JSONObject().apply {
            put("modeEnabled", isModeEnabled(context))
            put("hasCustom", hasCustom)
            put("hasDefault", hasDefault)
            put("customName", customName)
            put("downloading", isDownloading)
            put("percent", if (hasDefault) 100 else downloadPercent)
            put("error", lastError)
            put("activeUrl", activeUrl)
            put("activeLabel", activeLabel)
        }
    }

    private fun notifyListeners(percent: Int, ready: Boolean, error: String) {
        mainHandler.post {
            for (cb in listeners) {
                try { cb(percent, ready, error) } catch (_: Exception) {}
            }
            if (ready || error.isNotEmpty()) {
                listeners.clear()
            }
        }
    }

    fun downloadDefaultAvatarAsync(
        context: Context,
        onProgress: ((percent: Int, ready: Boolean, error: String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        if (hasDefaultVrm(appCtx)) {
            downloadPercent = 100
            lastError = ""
            onProgress?.let { mainHandler.post { it(100, true, "") } }
            return
        }
        if (onProgress != null) {
            listeners.add(onProgress)
        }
        synchronized(this) {
            if (isDownloading) {
                onProgress?.let { cb -> mainHandler.post { cb(downloadPercent, false, "") } }
                return
            }
            isDownloading = true
            downloadPercent = 0
            lastError = ""
        }

        scope.launch {
            val dir = getAvatarsDir(appCtx).apply { mkdirs() }
            val partFile = File(dir, DEFAULT_PART_NAME)
            val destFile = File(dir, DEFAULT_FILE_NAME)
            try {
                if (partFile.exists()) partFile.delete()
                val req = Request.Builder().url(DEFAULT_VRM_URL).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Download HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty VRM response")
                    val totalBytes = body.contentLength().coerceAtLeast(10_780_000L)
                    var readTotal = 0L
                    var lastEmittedPct = -1
                    var lastEmitMs = 0L

                    BufferedInputStream(body.byteStream(), 16384).use { bis ->
                        FileOutputStream(partFile).use { fos ->
                            val buf = ByteArray(16384)
                            var n: Int
                            while (bis.read(buf).also { n = it } != -1) {
                                fos.write(buf, 0, n)
                                readTotal += n
                                val pct = ((readTotal * 98L) / totalBytes).toInt().coerceIn(1, 98)
                                val now = System.currentTimeMillis()
                                if (pct != lastEmittedPct && (pct - lastEmittedPct >= 2 || now - lastEmitMs > 160L)) {
                                    lastEmittedPct = pct
                                    lastEmitMs = now
                                    downloadPercent = pct
                                    notifyListeners(pct, false, "")
                                }
                            }
                        }
                    }
                }
                if (!partFile.exists() || partFile.length() < 100_000L) {
                    throw IllegalStateException("Downloaded 3D avatar file incomplete")
                }
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
                downloadPercent = 100
                lastError = ""
                isDownloading = false
                notifyListeners(100, true, "")
            } catch (ex: Exception) {
                try { if (partFile.exists()) partFile.delete() } catch (_: Exception) {}
                val err = ex.message?.trim()?.take(90) ?: "Download failed"
                lastError = err
                isDownloading = false
                notifyListeners(downloadPercent, false, err)
            }
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)?.trim().orEmpty()
                    if (name.isNotEmpty()) return name
                }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/')?.trim()?.ifEmpty { "custom.vrm" } ?: "custom.vrm"
    }

    fun saveCustomVrmFromUriAsync(
        context: Context,
        uri: Uri,
        onComplete: (ok: Boolean, displayName: String, message: String) -> Unit
    ) {
        val appCtx = context.applicationContext
        scope.launch {
            val dir = getAvatarsDir(appCtx).apply { mkdirs() }
            val partFile = File(dir, CUSTOM_PART_NAME)
            val destFile = File(dir, CUSTOM_FILE_NAME)
            val label = resolveDisplayName(appCtx, uri)
            try {
                if (partFile.exists()) partFile.delete()
                var totalRead = 0L
                val header = ByteArray(4)
                var headerRead = 0

                appCtx.contentResolver.openInputStream(uri)?.use { rawIn ->
                    BufferedInputStream(rawIn, 16384).use { bis ->
                        FileOutputStream(partFile).use { fos ->
                            val buf = ByteArray(16384)
                            var n: Int
                            while (bis.read(buf).also { n = it } != -1) {
                                if (headerRead < 4) {
                                    val copyLen = minOf(4 - headerRead, n)
                                    System.arraycopy(buf, 0, header, headerRead, copyLen)
                                    headerRead += copyLen
                                }
                                totalRead += n
                                if (totalRead > MAX_CUSTOM_VRM_BYTES) {
                                    throw IllegalArgumentException("File 50 MB se badi hai — chhoti .vrm chunein")
                                }
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                } ?: throw IllegalStateException("Selected .vrm file read nahi ho saki")

                val magic = if (headerRead == 4) String(header, Charsets.US_ASCII) else ""
                if (totalRead < 1024L || magic != "glTF") {
                    throw IllegalArgumentException("Valid binary .vrm file chunein")
                }

                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
                appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_CUSTOM_NAME, label)
                    .putBoolean(KEY_MODE_ENABLED, true)
                    .apply()
                mainHandler.post { onComplete(true, label, "3D Active: $label") }
            } catch (ex: Exception) {
                try { if (partFile.exists()) partFile.delete() } catch (_: Exception) {}
                val err = ex.message ?: "VRM import failed"
                mainHandler.post { onComplete(false, label, err) }
            }
        }
    }

    fun clearCustomVrm(context: Context): JSONObject {
        val appCtx = context.applicationContext
        try { getCustomVrmFile(appCtx).delete() } catch (_: Exception) {}
        appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_CUSTOM_NAME)
            .apply()
        return getStatusJson(appCtx)
    }

    fun resolveLocalAvatarFile(context: Context, requestUrl: String?): File? {
        if (requestUrl.isNullOrBlank()) return null
        val path = Uri.parse(requestUrl).path ?: return null
        return when (path) {
            SERVE_CUSTOM_PATH, LEGACY_CUSTOM_PATH -> getCustomVrmFile(context).takeIf { it.exists() && it.length() > 1024L }
            SERVE_DEFAULT_PATH, LEGACY_DEFAULT_PATH -> getDefaultVrmFile(context).takeIf { it.exists() && it.length() > 100_000L }
            else -> null
        }
    }
}
