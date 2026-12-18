package com.hinata.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * One-time on-device downloader & unzip manager for the lightweight offline Vosk wake model.
 * Keeps the GitHub repository compact while enabling 100% offline wake-word listening in filesDir.
 */
object HinataWakeModelManager {

    const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
    private const val MODEL_DIR_NAME = "vosk-wake-model"
    private const val STAGING_DIR_NAME = "vosk-wake-model-staging"
    private const val ZIP_PART_NAME = "vosk-wake-model.zip.part"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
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

    fun getModelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun isModelReady(context: Context): Boolean {
        val dir = getModelDir(context)
        return File(dir, "am/final.mdl").exists() && File(dir, "conf/mfcc.conf").exists()
    }

    fun getStatusJson(context: Context): JSONObject {
        val ready = isModelReady(context)
        return JSONObject().apply {
            put("ready", ready)
            put("downloading", isDownloading)
            put("percent", if (ready) 100 else downloadPercent)
            put("error", lastError)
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

    fun ensureModelDownloadedAsync(
        context: Context,
        onProgress: ((percent: Int, ready: Boolean, error: String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        if (isModelReady(appCtx)) {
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
            val zipFile = File(appCtx.filesDir, ZIP_PART_NAME)
            val stagingDir = File(appCtx.filesDir, STAGING_DIR_NAME)
            val finalDir = getModelDir(appCtx)
            try {
                if (zipFile.exists()) zipFile.delete()
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                val req = Request.Builder().url(MODEL_URL).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Download HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty download body")
                    val totalBytes = body.contentLength().coerceAtLeast(36_000_000L)
                    var readTotal = 0L
                    var lastEmittedPct = -1
                    var lastEmitMs = 0L

                    BufferedInputStream(body.byteStream(), 16384).use { bis ->
                        FileOutputStream(zipFile).use { fos ->
                            val buf = ByteArray(16384)
                            var n: Int
                            while (bis.read(buf).also { n = it } != -1) {
                                fos.write(buf, 0, n)
                                readTotal += n
                                val pct = ((readTotal * 90L) / totalBytes).toInt().coerceIn(1, 90)
                                val now = System.currentTimeMillis()
                                if (pct != lastEmittedPct && (pct - lastEmittedPct >= 2 || now - lastEmitMs > 180L)) {
                                    lastEmittedPct = pct
                                    lastEmitMs = now
                                    downloadPercent = pct
                                    notifyListeners(pct, false, "")
                                }
                            }
                        }
                    }
                }

                downloadPercent = 92
                notifyListeners(92, false, "")
                unzipStripRootSafely(zipFile, stagingDir)

                if (!File(stagingDir, "am/final.mdl").exists() || !File(stagingDir, "conf/mfcc.conf").exists()) {
                    throw IllegalStateException("Downloaded archive missing model files")
                }

                if (finalDir.exists()) finalDir.deleteRecursively()
                if (!stagingDir.renameTo(finalDir)) {
                    stagingDir.copyRecursively(finalDir, overwrite = true)
                    stagingDir.deleteRecursively()
                }
                if (zipFile.exists()) zipFile.delete()

                downloadPercent = 100
                lastError = ""
                isDownloading = false
                notifyListeners(100, true, "")
            } catch (ex: Exception) {
                try { if (zipFile.exists()) zipFile.delete() } catch (_: Exception) {}
                try { if (stagingDir.exists()) stagingDir.deleteRecursively() } catch (_: Exception) {}
                val err = ex.message?.trim()?.take(90) ?: "Download failed"
                lastError = err
                isDownloading = false
                notifyListeners(downloadPercent, false, err)
            }
        }
    }

    private fun unzipStripRootSafely(zipFile: File, destDir: File) {
        val destCanonical = destDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 16384)).use { zis ->
            var entry = zis.nextEntry
            val buf = ByteArray(16384)
            while (entry != null) {
                val rawName = entry.name.replace('\\', '/').trimStart('/')
                // vosk-model-small-en-in-0.4.zip packs entries under a single root folder
                val stripped = if (rawName.contains('/')) {
                    val first = rawName.substringBefore('/')
                    if (first.startsWith("vosk-model")) rawName.substringAfter('/') else rawName
                } else {
                    rawName
                }
                if (stripped.isNotBlank()) {
                    val outFile = File(destDir, stripped)
                    val outCanonical = outFile.canonicalPath
                    if (!outCanonical.startsWith(destCanonical) && outCanonical != destDir.canonicalPath) {
                        throw SecurityException("Blocked invalid zip path: $rawName")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var len: Int
                            while (zis.read(buf).also { len = it } > 0) {
                                fos.write(buf, 0, len)
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }
}
