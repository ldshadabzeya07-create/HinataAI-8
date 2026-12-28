package com.hinata.app

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslError
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.max
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONArray
import org.json.JSONObject
import android.webkit.JavascriptInterface
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import androidx.activity.result.contract.ActivityResultContracts
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.accessibility.AccessibilityManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayInputStream
import java.io.FileInputStream

class MainActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var isAppInForeground: Boolean = false

        @Volatile
        var isMainActivityForeground: Boolean = false

        val isInForeground: Boolean
            get() = isMainActivityForeground

        @Volatile
        var lastInAppAudioSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE

        @Volatile
        var lastHandoffFromMainAtMs: Long = 0L

        @Volatile
        var isBubbleManualCaptureActive: Boolean = false

        @Volatile
        private var activeMainRef: java.lang.ref.WeakReference<MainActivity>? = null

        fun notifyBubbleManualCaptureStarted() {
            isBubbleManualCaptureActive = true
            val act = activeMainRef?.get() ?: return
            act.runOnUiThread {
                act.pauseInAppMicForBubbleTap()
            }
        }

        fun notifyBubbleManualCaptureFinished() {
            isBubbleManualCaptureActive = false
            val act = activeMainRef?.get() ?: return
            act.runOnUiThread {
                act.resumeInAppMicAfterBubbleTap()
            }
        }

        fun canUnifiedSherpaArmInMain(): Boolean {
            val act = activeMainRef?.get() ?: return false
            return isMainActivityForeground &&
                isAppInForeground &&
                isMainWindowFocused &&
                !isWithinColdStartGrace() &&
                !act.isFinishing &&
                !act.isDestroyed &&
                act.hasWindowFocus() &&
                act.canArmUnifiedHomeWakeNow()
        }

        fun isWithinColdStartGrace(): Boolean {
            val act = activeMainRef?.get() ?: return false
            return act.coldStartAtMs > 0L && (SystemClock.elapsedRealtime() - act.coldStartAtMs) < 2500L
        }

        @Volatile
        var isMainWindowFocused: Boolean = false

        fun onUnifiedSherpaWakeDetectedForHome(wakeUsed: String): Boolean {
            val act = activeMainRef?.get() ?: return false
            if (!isMainActivityForeground || !isMainWindowFocused || isWithinColdStartGrace() || act.isFinishing || act.isDestroyed) return false
            if (!act.hasWindowFocus()) return false
            act.runOnUiThread {
                act.handleUnifiedHomeWakeTriggered(wakeUsed)
            }
            return true
        }

        const val EXTRA_OPEN_DOC_READER = "extra_open_doc_reader"
        const val EXTRA_REQUEST_IMAGES_PERM = "extra_request_images_perm"

        private val SAFE_FILENAME_RX = Regex("[^a-zA-Z0-9._-]")
        private val NON_ALNUM_RX = Regex("[^a-z0-9]+")
    }

    private lateinit var webView: WebView
    private var voiceHelper: HinataVoiceHelper? = null
    private var liveCallHelper: HinataLiveCallHelper? = null
    private var memoryDb: HinataMemoryDb? = null
    private var nativeSpeechRecognizer: SpeechRecognizer? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var isResumedForNotifier: Boolean = false

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult
        var uris: Array<Uri>? = null
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data!!
            if (data.clipData != null && data.clipData!!.itemCount > 0) {
                uris = Array(data.clipData!!.itemCount) { i -> data.clipData!!.getItemAt(i).uri }
            } else if (data.data != null) {
                uris = arrayOf(data.data!!)
            }
        }
        cb.onReceiveValue(uris)
    }

    @Volatile
    private var pendingExamSubjectForImport: String = ""
    @Volatile
    private var pendingExamSubjectFromNotif: String = ""

    private val backupExportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        Thread {
            val outObj = JSONObject()
            try {
                val json = BackupManager.buildFullBackupJson(this@MainActivity)
                contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(json.toByteArray(Charsets.UTF_8))
                }
                outObj.put("ok", true)
                outObj.put("message", "Lucy_Backup.json SAF par export ho gaya!")
            } catch (ex: Exception) {
                outObj.put("ok", false)
                outObj.put("error", ex.message ?: "Backup export fail hua.")
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                    val safe = JSONObject.quote(outObj.toString())
                    webView.evaluateJavascript("window.onHinataBackupResult && window.onHinataBackupResult('export', $safe);", null)
                }
            }
        }.apply { name = "Hinata-BackupExport"; isDaemon = true }.start()
    }

    private val backupImportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        Thread {
            val resObj = try {
                val rawJson = contentResolver.openInputStream(uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                }.orEmpty()
                BackupManager.restoreFromBackupJson(this@MainActivity, rawJson)
            } catch (ex: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", ex.message ?: "Backup file read nahi ho saki.")
                }
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                    val safe = JSONObject.quote(resObj.toString())
                    webView.evaluateJavascript("window.onHinataBackupResult && window.onHinataBackupResult('import', $safe);", null)
                    webView.evaluateJavascript("window.onExamCoachUpdated && window.onExamCoachUpdated();", null)
                }
            }
        }.apply { name = "Hinata-BackupImport"; isDaemon = true }.start()
    }

    private val examPdfPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {}
        val subjectName = pendingExamSubjectForImport.trim().ifEmpty { "General" }
        val apiKey = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            .getString("gemini_api_key", "")?.trim().orEmpty()
        val docName = HinataDocReader.queryDisplayName(this@MainActivity, uri)
        runOnUiThread {
            if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                val safeMsg = JSONObject.quote("'$docName' se $subjectName ke Q&As extract kar rahi hoon...")
                webView.evaluateJavascript("window.onExamCoachImportStatus && window.onExamCoachImportStatus(false, $safeMsg);", null)
            }
        }
        Thread {
            val extractRes = HinataPdfTextExtractor.extractPdfToQaBlocking(
                context = this@MainActivity,
                uri = uri,
                apiKey = apiKey,
                docName = docName,
                subjectName = subjectName
            )
            var savedCount = 0
            if (extractRes.ok && extractRes.qaPairs.isNotEmpty()) {
                val db = HinataExamCoachDb(this@MainActivity)
                try {
                    savedCount = db.saveImportedQaItems(subjectName, docName, extractRes.qaPairs)
                } finally {
                    try { db.close() } catch (_: Exception) {}
                }
            }
            val msg = if (extractRes.ok && savedCount > 0) {
                "$docName se $savedCount $subjectName Q&As save ho gaye (${extractRes.method})!"
            } else if (extractRes.ok) {
                "$docName ke questions pehle se $subjectName library mein save hain."
            } else {
                extractRes.error.ifEmpty { "PDF import nahi ho saka." }
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                    val safeMsg = JSONObject.quote(msg)
                    webView.evaluateJavascript("window.onExamCoachImportStatus && window.onExamCoachImportStatus(${extractRes.ok}, $safeMsg);", null)
                    webView.evaluateJavascript("window.onExamCoachUpdated && window.onExamCoachUpdated();", null)
                }
            }
        }.apply {
            name = "Hinata-ExamPdfImport"
            isDaemon = true
        }.start()
    }

    private val docReaderLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {}
        val apiKey = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            .getString("gemini_api_key", "")?.trim().orEmpty()
        HinataDocReader.readDocumentAsync(
            context = this@MainActivity,
            uri = uri,
            apiKey = apiKey,
            onStatus = { status ->
                val t = JSONObject.quote("PDF / Notes Reader")
                val m = JSONObject.quote(status)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, true);", null)
                    }
                }
            },
            onComplete = { ok, docName, text ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val title = if (ok) "Reading: $docName" else "Document Reader"
                        val t = JSONObject.quote(title)
                        val m = JSONObject.quote(text)
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
                        voiceHelper?.speak(text)
                    }
                }
            }
        )
    }

    private val vrmPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        HinataAvatarManager.saveCustomVrmFromUriAsync(this@MainActivity, uri) { ok, displayName, msg ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    val safeName = JSONObject.quote(displayName)
                    val safeMsg = JSONObject.quote(msg)
                    val urlJson = JSONObject.quote(if (ok) HinataAvatarManager.SERVE_CUSTOM_URL else "")
                    webView.evaluateJavascript(
                        "window.onNativeVrmImported && window.onNativeVrmImported($ok, $safeName, $safeMsg, $urlJson);",
                        null
                    )
                }
            }
        }
    }
    private val liveUpdateHost = "ldshadabzeya07-create.github.io"
    private val liveUpdatePathPrefix = "/HinataAI-8"
    private val liveUpdateUrl = "https://ldshadabzeya07-create.github.io/HinataAI-8/"
    private val liveRepoUrl = "https://github.com/ldshadabzeya07-create/HinataAI-8"
    private val localAssetUrl = "file:///android_asset/index.html"
    private val otaHandler = Handler(Looper.getMainLooper())
    private var otaWatchdogRunnable: Runnable? = null
    @Volatile
    private var otaFallbackTriggered: Boolean = false
    @Volatile
    private var isLoadingLiveOta: Boolean = false
    @Volatile
    private var otaSourceMode: String = "local-asset"
    @Volatile
    private var isTrustedWebOrigin: Boolean = true

    private fun isUrlTrustedForBridge(url: String?): Boolean {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return false
        val parsed = try { Uri.parse(u) } catch (_: Exception) { return false }
        val scheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme == "file") {
            return parsed.host.isNullOrEmpty() && parsed.path == "/android_asset/index.html"
        }
        if (scheme == "https") {
            val host = parsed.host.orEmpty()
            val path = parsed.path.orEmpty()
            val pathAllowed = path == liveUpdatePathPrefix || path.startsWith("$liveUpdatePathPrefix/")
            return host.equals(liveUpdateHost, ignoreCase = true) &&
                parsed.port == -1 &&
                parsed.userInfo == null &&
                pathAllowed
        }
        return false
    }

    private fun isOnlineForOta(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && (
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                )
        } catch (_: Exception) {
            false
        }
    }

    private fun cancelOtaWatchdog() {
        otaWatchdogRunnable?.let { otaHandler.removeCallbacks(it) }
        otaWatchdogRunnable = null
    }

    private fun fallbackToLocalAsset(view: WebView?, reason: String) {
        if (isFinishing || isDestroyed) return
        if (otaFallbackTriggered) return
        otaFallbackTriggered = true
        isLoadingLiveOta = false
        otaSourceMode = "local-asset ($reason)"
        cancelOtaWatchdog()
        isTrustedWebOrigin = true
        val targetView = view ?: if (::webView.isInitialized) webView else null
        if (targetView != null) {
            val cur = targetView.url.orEmpty()
            if (!cur.startsWith(localAssetUrl)) {
                try { targetView.stopLoading() } catch (_: Exception) {}
                targetView.loadUrl(localAssetUrl)
            }
        }
    }

    private fun loadHinataUiWithOta() {
        cancelOtaWatchdog()
        otaFallbackTriggered = true
        isLoadingLiveOta = false
        otaSourceMode = "local-asset (instant)"
        isTrustedWebOrigin = true
        webView.loadUrl(localAssetUrl)
    }

    inner class HinataBridge {
        private fun requireTrusted(): Boolean = isTrustedWebOrigin
        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = HinataAccessibilityService.isServiceBound()

        @JavascriptInterface
        fun isAccessibilitySettingsEnabled(): Boolean =
            HinataAccessibilityService.isAccessibilitySettingsEnabled(this@MainActivity)

        @JavascriptInterface
        fun getAccessibilityProblemMessage(): String =
            HinataAccessibilityService.getAccessibilityProblemMessage(this@MainActivity, "Scroll aur screen read")

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun openAppDetailsSettings() {
            runOnUiThread {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun getLastScreenText(): String = HinataAccessibilityService.lastExternalScreenText

        @JavascriptInterface
        fun isAirWaveEnabled(): Boolean =
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("air_wave_wake_enabled", true)

        @JavascriptInterface
        fun setAirWaveEnabled(enabled: Boolean): Boolean {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("air_wave_wake_enabled", enabled).apply()
            if (BubbleService.isServiceRunning) {
                try {
                    startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                        action = BubbleService.ACTION_UPDATE_ACCESSIBILITY_PREFS
                    })
                } catch (_: Exception) {}
            }
            return enabled
        }

        @JavascriptInterface
        fun isYtAutoSkipAdEnabled(): Boolean =
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("yt_auto_skip_ad_enabled", true)

        @JavascriptInterface
        fun setYtAutoSkipAdEnabled(enabled: Boolean): Boolean {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("yt_auto_skip_ad_enabled", enabled).apply()
            return enabled
        }

        @JavascriptInterface
        fun notifyWebSpeechIdle() {
            isHomeVoiceSpeaking = false
            scheduleUnifiedHomeWakeSync(400L)
        }

        @JavascriptInterface
        fun executeAccessibilityCommand(action: String, arg: String): String {
            val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this@MainActivity, "Yeh action")
            return when (action.lowercase(Locale.ROOT)) {
                "open_notifications" -> {
                    if (accErr.isNotEmpty()) accErr
                    else if (HinataAccessibilityService.performOpenNotifications()) "Notification panel khol diya."
                    else "Notification panel nahi khula."
                }
                "open_quick_settings" -> {
                    if (accErr.isNotEmpty()) accErr
                    else if (HinataAccessibilityService.performQuickSettings()) "Quick Settings khol diya."
                    else "Quick Settings nahi khula."
                }
                "auto_scroll_on" -> {
                    if (accErr.isNotEmpty()) accErr
                    else {
                        HinataAccessibilityService.startAutoScrollReels()
                        "Auto-scroll shuru kar diya."
                    }
                }
                "auto_scroll_off" -> {
                    HinataAccessibilityService.stopAutoScrollReels()
                    "Auto-scroll band kar diya."
                }
                "yt_seek_fwd" -> {
                    if (accErr.isNotEmpty()) accErr
                    else if (HinataAccessibilityService.seekYouTubeVideo(true)) "10 second aage badha diya."
                    else "Video seek nahi hua."
                }
                "yt_seek_bwd" -> {
                    if (accErr.isNotEmpty()) accErr
                    else if (HinataAccessibilityService.seekYouTubeVideo(false)) "10 second peeche kar diya."
                    else "Video seek nahi hua."
                }
                "click_text" -> {
                    if (accErr.isNotEmpty()) accErr
                    else if (HinataAccessibilityService.clickNodeByText(arg)) "\"$arg\" par click kar diya."
                    else "\"$arg\" screen par nahi mila."
                }
                else -> "Unknown accessibility action."
            }
        }

        @JavascriptInterface
        fun startNativeMic(): Boolean {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                }
                return false
            }
            runOnUiThread {
                startNativeMicInternal(requireTrusted = false, continuous = false)
            }
            return true
        }

        @JavascriptInterface
        fun startNativeMicContinuous(): Boolean {
            if (!requireTrusted()) return false
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                }
                return false
            }
            runOnUiThread {
                startNativeMicInternal(requireTrusted = false, continuous = true)
            }
            return true
        }

        @JavascriptInterface
        fun stopNativeMic() {
            runOnUiThread {
                cancelPendingNativeMicStart()
                isManualNativeMicActive = false
                val wasLong = isLongSpeechDictationMode
                isLongSpeechDictationMode = false
                if (nativeSpeechRecognizer == null) {
                    nativeMicSessionId++
                    if (wasLong) {
                        val rem = lastInAppPartialText.trim()
                        lastInAppPartialText = ""
                        if (rem.isNotEmpty()) {
                            val q = JSONObject.quote(rem)
                            webView.evaluateJavascript("window.onNativeSpeechSegment && window.onNativeSpeechSegment($q);", null)
                        }
                        webView.evaluateJavascript("window.onNativeSpeechSegmentDone && window.onNativeSpeechSegmentDone();", null)
                    }
                } else if (wasLong) {
                    nativeMicSessionId++
                    val rem = lastInAppPartialText.trim()
                    lastInAppPartialText = ""
                    destroyNativeSpeechRecognizer()
                    if (rem.isNotEmpty()) {
                        val q = JSONObject.quote(rem)
                        webView.evaluateJavascript("window.onNativeSpeechSegment && window.onNativeSpeechSegment($q);", null)
                    }
                    webView.evaluateJavascript("window.onNativeSpeechSegmentDone && window.onNativeSpeechSegmentDone();", null)
                } else {
                    try { nativeSpeechRecognizer?.stopListening() } catch (_: Exception) {}
                }
                scheduleUnifiedHomeWakeSync(420L)
            }
        }

        @JavascriptInterface
        fun startLiveCall(): Boolean {
            val hasMic = ContextCompat.checkSelfPermission(
                this@MainActivity, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        204
                    )
                    webView.evaluateJavascript("window.onLiveCallState && window.onLiveCallState('error', 'Mic permission allow karein')", null)
                }
                return false
            }
            val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            val apiKey = prefs.getString("gemini_api_key", "")?.trim() ?: ""
            val isOwner = prefs.getBoolean("owner_mode", false)
            if (apiKey.isBlank()) {
                runOnUiThread {
                    webView.evaluateJavascript("window.onLiveCallState && window.onLiveCallState('error', 'Settings mein Gemini API Key daalein')", null)
                }
                return false
            }
            runOnUiThread {
                nativeMicSessionId++
                cancelPendingNativeMicStart()
                isManualNativeMicActive = false
                isLongSpeechDictationMode = false
                try { voiceHelper?.stop() } catch (_: Exception) {}
                destroyNativeSpeechRecognizer()
                if (liveCallHelper == null) {
                    liveCallHelper = HinataLiveCallHelper(this@MainActivity) { state, detail ->
                        val s = JSONObject.quote(state)
                        val d = JSONObject.quote(detail)
                        webView.evaluateJavascript("window.onLiveCallState && window.onLiveCallState($s, $d)", null)
                    }
                }
                liveCallHelper?.start(apiKey, isOwner)
            }
            return true
        }

        @JavascriptInterface
        fun stopLiveCall() {
            runOnUiThread {
                try { liveCallHelper?.stop() } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun isLiveCallActive(): Boolean = liveCallHelper?.isActive() == true

        @JavascriptInterface
        fun openExternalUrl(url: String): Boolean {
            val u = url.trim()
            if (!(u.startsWith("http://") || u.startsWith("https://"))) return false
            return try {
                runOnUiThread {
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse(u)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this@MainActivity)

        @JavascriptInterface
        fun openOverlaySettings() {
            runOnUiThread {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        @JavascriptInterface
        fun isBubbleUserEnabled(): Boolean {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("bubble_user_enabled", false)
        }

        @JavascriptInterface
        fun startBubbleService() {
            if (!requireTrusted()) return
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("bubble_user_enabled", true)
                .putBoolean("floating_bubble_enabled", true)
                .apply()
            runOnUiThread {
                val intent = Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_SET_BUBBLE_VISIBLE
                    putExtra("visible", true)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            }
        }

        @JavascriptInterface
        fun stopBubbleService() {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("bubble_user_enabled", false)
                .putBoolean("floating_bubble_enabled", false)
                .putBoolean("wake_word_enabled", false)
                .apply()
            runOnUiThread {
                if (BubbleService.isServiceRunning) {
                    try {
                        startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                            action = BubbleService.ACTION_SET_BUBBLE_VISIBLE
                            putExtra("visible", false)
                        })
                    } catch (_: Exception) {}
                }
                try { stopService(Intent(this@MainActivity, BubbleService::class.java)) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun setOwnerMode(enabled: Boolean) {
            if (!enabled) {
                HinataMemoryDb.lockCreatorMode(this@MainActivity)
            } else if (HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("owner_mode", true)
                    .apply()
            }
        }

        @JavascriptInterface
        fun playLocalMusic(query: String, sleepMinutes: Int): String {
            if (!requireTrusted()) return "Security block: Untrusted origin."
            val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(audioPerm), 103)
                }
                return "Local music chalane ke liye Audio/Storage permission allow karein — permission popup bhej diya hai, Allow karke dobara bolein."
            }
            val (_, msg) = HinataMusicPlayer.playLocalMusic(
                this@MainActivity,
                query,
                sleepMinutes,
                lockScreenOnEnd = false
            ) { stopMsg ->
                HinataTaskNotifier.notifyTaskCompleted(this@MainActivity, "Local Music Timer", stopMsg)
            }
            return msg
        }

        @JavascriptInterface
        fun playLocalMusicWithOptions(query: String, sleepMinutes: Int, lockScreenOnEnd: Boolean): String {
            if (!requireTrusted()) return "Security block: Untrusted origin."
            val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(audioPerm), 103)
                }
                return "Local music chalane ke liye Audio/Storage permission allow karein — permission popup bhej diya hai, Allow karke dobara bolein."
            }
            val (_, msg) = HinataMusicPlayer.playLocalMusic(
                this@MainActivity,
                query,
                sleepMinutes,
                lockScreenOnEnd = lockScreenOnEnd
            ) { stopMsg ->
                HinataTaskNotifier.notifyTaskCompleted(
                    this@MainActivity,
                    if (lockScreenOnEnd) "Local Music Sleep Timer" else "Local Music Timer",
                    stopMsg
                )
            }
            return msg
        }

        @JavascriptInterface
        fun stopLocalMusic(): String {
            return HinataMusicPlayer.stopMusic()
        }

        @JavascriptInterface
        fun nextLocalMusic(): String {
            val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(audioPerm), 103)
                }
                return "Local music chalane ke liye Audio/Storage permission allow karein — permission popup bhej diya hai, Allow karke dobara bolein."
            }
            val (_, msg) = HinataMusicPlayer.nextTrack(this@MainActivity)
            return msg
        }

        @JavascriptInterface
        fun prevLocalMusic(): String {
            val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_AUDIO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(audioPerm), 103)
                }
                return "Local music chalane ke liye Audio/Storage permission allow karein — permission popup bhej diya hai, Allow karke dobara bolein."
            }
            val (_, msg) = HinataMusicPlayer.previousTrack(this@MainActivity)
            return msg
        }

        @JavascriptInterface
        fun isMusicPlaying(): Boolean {
            return HinataMusicPlayer.isPlaying()
        }

        @JavascriptInterface
        fun getGestureSafetyBlockReason(): String {
            return HinataAccessibilityService.getGestureSafetyBlockReason().orEmpty()
        }

        @JavascriptInterface
        fun swipeUpScroll(): Boolean {
            return HinataAccessibilityService.swipeUpScroll()
        }

        @JavascriptInterface
        fun swipeDownScroll(): Boolean {
            return HinataAccessibilityService.swipeDownScroll()
        }

        @JavascriptInterface
        fun performBack(): Boolean {
            return HinataAccessibilityService.performBack()
        }

        @JavascriptInterface
        fun performHome(): Boolean {
            return HinataAccessibilityService.performHome()
        }

        @JavascriptInterface
        fun performRecents(): Boolean {
            return HinataAccessibilityService.performRecents()
        }

        @JavascriptInterface
        fun toggleMediaPlayPause(): Boolean {
            return HinataAccessibilityService.toggleMediaPlayPause(this@MainActivity)
        }

        @JavascriptInterface
        fun openCameraVision(question: String): Boolean {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.CAMERA), 105)
                }
                return false
            }
            return try {
                runOnUiThread {
                    val i = Intent(this@MainActivity, HinataCameraVisionActivity::class.java).apply {
                        if (question.isNotBlank()) {
                            putExtra(HinataCameraVisionActivity.EXTRA_USER_QUESTION, question.trim())
                        }
                    }
                    startActivity(i)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun setUniversalSleepTimer(minutes: Int): String {
            val (_, msg) = HinataSleepTimer.setTimer(this@MainActivity, minutes) { stopMsg ->
                HinataTaskNotifier.notifyTaskCompleted(this@MainActivity, "Universal Sleep Timer", stopMsg)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val t = JSONObject.quote("Universal Sleep Timer")
                        val m = JSONObject.quote(stopMsg)
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
                    }
                }
            }
            return msg
        }

        @JavascriptInterface
        fun cancelUniversalSleepTimer(): String {
            return HinataSleepTimer.cancelTimer().second
        }

        @JavascriptInterface
        fun readNotifications(): String {
            val res = HinataNotificationListener.readLatestMessages(this@MainActivity)
            if (!res.first && !HinataNotificationListener.isListenerEnabled(this@MainActivity)) {
                runOnUiThread { HinataNotificationListener.openNotificationListenerSettings(this@MainActivity) }
            }
            return res.second
        }

        @JavascriptInterface
        fun replyLatestNotification(replyText: String): String {
            val res = HinataNotificationListener.replyToLatest(this@MainActivity, replyText)
            if (!res.first && !HinataNotificationListener.isListenerEnabled(this@MainActivity)) {
                runOnUiThread { HinataNotificationListener.openNotificationListenerSettings(this@MainActivity) }
            }
            return res.second
        }

        @JavascriptInterface
        fun replyToLatestNotification(replyText: String): String = replyLatestNotification(replyText)

        @JavascriptInterface
        fun setFlashlight(enable: Boolean): String {
            return HinataDeviceControls.setFlashlight(this@MainActivity, enable).second
        }

        @JavascriptInterface
        fun takeScreenshot(): String {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                return "Screenshot voice command Android 9+ par chalta hai."
            }
            val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this@MainActivity, "Screenshot lene")
            if (accErr.isNotEmpty()) {
                return accErr
            }
            HinataDeviceControls.takeScreenshot(hideUiBefore = null) { _, msg ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val t = JSONObject.quote("Screenshot")
                        val m = JSONObject.quote(msg)
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
                        voiceHelper?.speak(msg)
                    }
                }
            }
            return "__ASYNC__"
        }

        @JavascriptInterface
        fun adjustVolume(mode: String, percent: Int): String {
            return HinataDeviceControls.adjustVolume(this@MainActivity, mode, percent).second
        }

        @JavascriptInterface
        fun toggleDnd(enable: Boolean): String {
            return HinataDeviceControls.toggleDnd(this@MainActivity, enable).second
        }

        @JavascriptInterface
        fun openWifiPanel(): String {
            return HinataDeviceControls.openWifiPanel(this@MainActivity).second
        }

        @JavascriptInterface
        fun openBluetoothSettings(): String {
            return HinataDeviceControls.openBluetoothSettings(this@MainActivity).second
        }

        @JavascriptInterface
        fun getDeviceStatus(): String {
            HinataBatteryMonitor.getDeviceStatusAsync(this@MainActivity) { status ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val t = JSONObject.quote("Phone Status")
                        val m = JSONObject.quote(status)
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
                        voiceHelper?.speak(status)
                    }
                }
            }
            return "__ASYNC__"
        }

        @JavascriptInterface
        fun translateCurrentScreen(): String {
            val accErr = HinataAccessibilityService.getAccessibilityProblemMessage(this@MainActivity, "Screen translate karne")
            if (accErr.isNotEmpty()) {
                return accErr
            }
            val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
            if (HinataAccessibilityService.isPaymentOrBankingPackage(fgPkg)) {
                return "Safety rule: Payment ya banking screen ko read ya translate nahi karti."
            }
            val screenTxt = HinataAccessibilityService.readCurrentScreenNow().trim()
            if (!HinataAccessibilityService.hasReadableScreenText(screenTxt)) {
                return "Abhi screen par padhne layak koi text nahi dikh raha."
            }
            val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
            val isOwner = prefs.getBoolean("owner_mode", false)
            HinataDocReader.translateOrSummarizeScreenAsync(apiKey, screenTxt, isOwner) { summary ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val t = JSONObject.quote("Screen Summary (Hindi)")
                        val m = JSONObject.quote(summary)
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
                        voiceHelper?.speak(summary)
                    }
                }
            }
            return "__ASYNC__"
        }

        @JavascriptInterface
        fun openDocumentReader(): Boolean {
            runOnUiThread { launchDocumentReaderPicker() }
            return true
        }

        @JavascriptInterface
        fun shareLastScreenshot(targetWhatsApp: Boolean): String {
            if (!HinataDeviceControls.hasMediaImagePermission(this@MainActivity)) {
                val imgPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_IMAGES
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(imgPerm), 104)
                }
                return "Screenshot share karne ke liye Photos/Images permission Allow karein — popup bhej diya hai."
            }
            HinataDeviceControls.shareLastScreenshotAsync(this@MainActivity, targetWhatsApp) { _, msg ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val t = JSONObject.quote("Quick Share")
                        val m = JSONObject.quote(msg)
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
                        voiceHelper?.speak(msg)
                    }
                }
            }
            return "__ASYNC__"
        }

        @JavascriptInterface
        fun openLocationShare(): String {
            return HinataDeviceControls.openLocationShare(this@MainActivity).second
        }

        @JavascriptInterface
        fun runLocalRoutine(rawCommand: String): String {
            val parsed = HinataRoutines.parseRoutineCommand(rawCommand) ?: return ""
            return when (parsed) {
                is ParsedCommand.SetDefaultMorningAlarm -> {
                    HinataRoutines.saveDefaultMorningAlarm(this@MainActivity, parsed.hour, parsed.minute)
                    "Default morning alarm ${HinataRoutines.formatTime12h(parsed.hour, parsed.minute)} save kar diya hai!"
                }
                is ParsedCommand.MorningBriefRoutine -> {
                    HinataRoutines.buildMorningBriefAsync(this@MainActivity) { outcome ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                val t = JSONObject.quote(outcome.title)
                                val p = JSONObject.quote(outcome.popupText)
                                val s = JSONObject.quote(outcome.speakText)
                                webView.evaluateJavascript("window.onHinataRoutineResult && window.onHinataRoutineResult($t, $p, $s);", null)
                            }
                        }
                    }
                    "__ASYNC__"
                }
                is ParsedCommand.FocusModeRoutine -> {
                    val outcome = HinataRoutines.runFocusModeRoutine(
                        context = this@MainActivity,
                        timerSeconds = parsed.timerSeconds,
                        inGame = false
                    )
                    outcome.speakText
                }
                is ParsedCommand.GoodNightRoutine -> {
                    HinataRoutines.runGoodNightRoutineAsync(
                        context = this@MainActivity,
                        memoryDb = memoryDb,
                        alarmHour = parsed.alarmHour,
                        alarmMinute = parsed.alarmMinute,
                        sleepMinutes = parsed.sleepMinutes,
                        inGame = false,
                        rawCommand = parsed.raw,
                        onMusicAutoStopped = { stopMsg ->
                            HinataTaskNotifier.notifyTaskCompleted(this@MainActivity, "Good Night Sleep Timer", stopMsg)
                        }
                    ) { outcome ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                val t = JSONObject.quote(outcome.title)
                                val p = JSONObject.quote(outcome.popupText)
                                val s = JSONObject.quote(outcome.speakText)
                                webView.evaluateJavascript("window.onHinataRoutineResult && window.onHinataRoutineResult($t, $p, $s);", null)
                            }
                        }
                    }
                    "__ASYNC__"
                }
                else -> ""
            }
        }

        @JavascriptInterface
        fun setWakeWordEnabled(enabled: Boolean) {
            val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            prefs.edit().putBoolean("wake_word_enabled", enabled).apply()
            if (enabled) {
                val hasMic = ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasMic) {
                    runOnUiThread {
                        ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                    }
                }
                val bubbleUserOn = prefs.getBoolean("bubble_user_enabled", false)
                if (bubbleUserOn && BubbleService.isServiceRunning) {
                    try {
                        val i = Intent(this@MainActivity, BubbleService::class.java).apply {
                            action = BubbleService.ACTION_TOGGLE_WAKE_WORD
                            putExtra("enabled", true)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(i)
                        } else {
                            startService(i)
                        }
                    } catch (_: Exception) {}
                }
                runOnUiThread { scheduleUnifiedHomeWakeSync(350L) }
            } else if (BubbleService.isServiceRunning) {
                try {
                    val i = Intent(this@MainActivity, BubbleService::class.java).apply {
                        action = BubbleService.ACTION_TOGGLE_WAKE_WORD
                        putExtra("enabled", false)
                    }
                    startService(i)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun isWakeWordEnabled(): Boolean {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("wake_word_enabled", false)
        }

        @JavascriptInterface
        fun setWakeWordName(name: String): String {
            val clean = name.trim().ifEmpty { "Lucy" }.take(28)
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit().putString("wake_word_name", clean).apply()
            if (BubbleService.isServiceRunning) {
                try {
                    val i = Intent(this@MainActivity, BubbleService::class.java).apply {
                        action = BubbleService.ACTION_UPDATE_WAKE_NAME
                        putExtra("wake_name", clean)
                    }
                    startService(i)
                } catch (_: Exception) {}
            }
            runOnUiThread {
                stopInAppWakeListener()
                scheduleUnifiedHomeWakeSync(260L)
            }
            return clean
        }

        @JavascriptInterface
        fun isInAppWakeEnabled(): Boolean {
            val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            return prefs.getBoolean("in_app_wake_enabled", prefs.getBoolean("wake_word_enabled", false))
        }

        @JavascriptInterface
        fun setInAppWakeEnabled(enabled: Boolean): Boolean {
            if (enabled && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                }
                getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    .edit().putBoolean("in_app_wake_enabled", false).apply()
                return false
            }
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("in_app_wake_enabled", enabled).apply()
            runOnUiThread {
                if (enabled) {
                    scheduleUnifiedHomeWakeSync(260L)
                } else {
                    stopInAppWakeListener()
                }
            }
            return enabled
        }

        @JavascriptInterface
        fun setInAppWakePausedByUi(paused: Boolean) {
            isInAppWakePausedByUi = paused
            runOnUiThread {
                if (paused) {
                    stopInAppWakeListener()
                } else {
                    scheduleUnifiedHomeWakeSync(420L)
                }
            }
        }

        @JavascriptInterface
        fun extractWakeMatchJson(rawText: String): String {
            val wake = getWakeWordName()
            val res = if (CommandParser.matchesStrictWakePhrase(rawText, wake)) {
                HinataOfflineWakeEngine.extractWakeMatch(rawText, wake)
            } else {
                HinataOfflineWakeEngine.WakeMatchResult(false)
            }
            return JSONObject().apply {
                put("matched", res.matched)
                put("wakePhrase", res.wakePhrase)
                put("inlineCommand", res.inlineCommand)
            }.toString()
        }

        @JavascriptInterface
        fun stripWakeWordForChat(rawText: String): String {
            return HinataOfflineWakeEngine.stripLeadingWakeWord(rawText, getWakeWordName())
        }

        @JavascriptInterface
        fun getWakeWordName(): String {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getString("wake_word_name", "Lucy")?.trim()?.ifEmpty { "Lucy" } ?: "Lucy"
        }

        @JavascriptInterface
        fun isOwnerMode(): Boolean {
            return HinataMemoryDb.isCreatorUnlocked(this@MainActivity)
        }

        @JavascriptInterface
        fun isCallAssistantEnabled(): Boolean {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("call_assistant_enabled", false)
        }

        @JavascriptInterface
        fun setCallAssistantEnabled(enabled: Boolean) {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("call_assistant_enabled", enabled)
                .apply()
        }

        @JavascriptInterface
        fun isScamGuardEnabled(): Boolean {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("scam_guard_enabled", true)
        }

        @JavascriptInterface
        fun setScamGuardEnabled(enabled: Boolean) {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("scam_guard_enabled", enabled)
                .apply()
        }

        @JavascriptInterface
        fun isAutoSmsEnabled(): Boolean {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("call_auto_sms_enabled", false)
        }

        @JavascriptInterface
        fun setAutoSmsEnabled(enabled: Boolean) {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("call_auto_sms_enabled", enabled)
                .apply()
        }

        @JavascriptInterface
        fun getCallReplyTemplate(): String {
            val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            val isOwner = prefs.getBoolean("owner_mode", false)
            val def = if (isOwner) {
                "Namaste! LD Sir abhi busy hain, thodi der mein call karenge. — Lucy"
            } else {
                "Namaste! Main abhi busy hoon, thodi der mein call karunga."
            }
            return prefs.getString("call_reply_template", def)?.takeIf { it.isNotBlank() } ?: def
        }

        @JavascriptInterface
        fun setCallReplyTemplate(msg: String) {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("call_reply_template", msg.trim())
                .apply()
        }

        @JavascriptInterface
        fun hasCallPermissions(): Boolean {
            return ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun requestCallPermissions() {
            val req = arrayOf(Manifest.permission.READ_CONTACTS)
            runOnUiThread {
                ActivityCompat.requestPermissions(this@MainActivity, req, 102)
            }
        }

        @JavascriptInterface
        fun saveApiKey(key: String) {
            if (!requireTrusted()) return
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("gemini_api_key", key.trim())
                .apply()
        }

        @JavascriptInterface
        fun speakText(text: String) {
            isHomeVoiceSpeaking = true
            pauseUnifiedWakeServiceForAudio()
            try {
                voiceHelper?.speak(CommandParser.normalizeDigitsToEnglish(text))
            } catch (_: Exception) {
                isHomeVoiceSpeaking = false
                scheduleUnifiedHomeWakeSync(420L)
            }
        }

        @JavascriptInterface
        fun stopSpeaking() {
            isHomeVoiceSpeaking = false
            voiceHelper?.stop()
            scheduleUnifiedHomeWakeSync(420L)
        }

        @JavascriptInterface
        fun isSpeaking(): Boolean = voiceHelper?.isSpeaking() == true

        @JavascriptInterface
        fun playOnYouTube(query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return false
            runOnUiThread {
                try {
                    val ytUrl = "https://www.youtube.com/results?search_query=" + Uri.encode(q)
                    val ytIntent = Intent(Intent.ACTION_VIEW, Uri.parse(ytUrl)).apply {
                        setPackage("com.google.android.youtube")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(ytIntent)
                } catch (_: Exception) {
                    try {
                        val webIntent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        startActivity(webIntent)
                    } catch (_: Exception) {}
                }
            }
            return true
        }

        @JavascriptInterface
        fun searchPdfOnline(query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return false
            runOnUiThread {
                try {
                    val url = "https://www.google.com/search?q=" + Uri.encode("filetype:pdf $q")
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: Exception) {}
            }
            return true
        }

        @JavascriptInterface
        fun downloadFile(url: String, fileName: String): Boolean {
            val cleanUrl = url.trim()
            if (!cleanUrl.startsWith("https://")) {
                HinataBlackBoxLogger.record(this@MainActivity, "DIRECT_LINK", "NON_HTTPS_BLOCKED", "Blocked non-HTTPS download URL")
                return false
            }
            return try {
                val extGuess = cleanUrl.substringBefore('?').substringBefore('#').substringAfterLast('.', "pdf")
                    .lowercase(Locale.ROOT).takeIf { it.length in 2..5 && it.all { ch -> ch.isLetterOrDigit() } } ?: "pdf"
                val baseName = fileName.replace(SAFE_FILENAME_RX, "_").trim('_')
                val safeName = when {
                    baseName.isBlank() -> "hinata_file.$extGuess"
                    !baseName.contains('.') -> "$baseName.$extGuess"
                    else -> baseName
                }
                val req = DownloadManager.Request(Uri.parse(cleanUrl)).apply {
                    setTitle(safeName)
                    setDescription("Downloading via Lucy")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName)
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(req)
                true
            } catch (ex: Exception) {
                HinataBlackBoxLogger.record(this@MainActivity, "DIRECT_LINK", "DL_MGR_ERR", ex.message ?: "DownloadManager failed")
                false
            }
        }

        @JavascriptInterface
        fun findVerifiedDirectDownloadLinksAsync(query: String, callbackId: String): Boolean {
            if (!requireTrusted()) return false
            val q = query.trim()
            if (q.isEmpty()) return false
            Thread {
                val resJson = try {
                    HinataDirectLinkFinder.findDirectLinksBlocking(this@MainActivity, q).toString()
                } catch (ex: Exception) {
                    HinataBlackBoxLogger.record(this@MainActivity, "DIRECT_LINK", "FINDER_ERR", ex.message ?: "Finder failed")
                    JSONObject().apply {
                        put("ok", false)
                        put("query", q)
                        put("cleanTopic", q)
                        put("extension", "pdf")
                        put("links", JSONArray())
                        put("fallbackSearchUrl", "https://www.google.com/search?q=" + Uri.encode("filetype:pdf $q"))
                        put("fallbackLabel", "Google Search (filetype:pdf)")
                    }.toString()
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val cb = JSONObject.quote(callbackId)
                        val payload = JSONObject.quote(resJson)
                        webView.evaluateJavascript(
                            "window.onHinataDirectLinksResult && window.onHinataDirectLinksResult($cb, $payload);",
                            null
                        )
                    }
                }
            }.apply {
                name = "Hinata-DirectLinks"
                isDaemon = true
            }.start()
            return true
        }

        @JavascriptInterface
        fun copyTextToClipboard(text: String): Boolean {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                cm.setPrimaryClip(ClipData.newPlainText("Lucy Diagnostic Report", text))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun logDiagnosticEvent(subsystem: String, code: String, detail: String) {
            if (!requireTrusted()) return
            HinataBlackBoxLogger.record(this@MainActivity, subsystem, code, detail)
        }

        @JavascriptInterface
        fun recordClientApiLatency(model: String, latencyMs: Long) {
            if (!requireTrusted()) return
            HinataBlackBoxLogger.recordApiLatency(this@MainActivity, model, latencyMs)
        }

        @JavascriptInterface
        fun sendWhatsAppMessage(message: String): Boolean {
            val msg = message.trim()
            if (msg.isEmpty()) return false
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        setPackage("com.whatsapp")
                        putExtra(Intent.EXTRA_TEXT, msg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        val url = "https://wa.me/?text=" + Uri.encode(msg)
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {}
                }
            }
            return true
        }

        @JavascriptInterface
        fun playOnSpotify(query: String): Boolean {
            val q = query.trim()
            runOnUiThread {
                if (q.isEmpty()) {
                    openAppByName("spotify")
                    return@runOnUiThread
                }
                try {
                    val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                        setPackage("com.spotify.music")
                        putExtra(SearchManager.QUERY, q)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(playIntent)
                } catch (_: Exception) {
                    try {
                        val spIntent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("spotify:search:" + Uri.encode(q))
                        ).apply {
                            setPackage("com.spotify.music")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(spIntent)
                    } catch (_: Exception) {
                        try {
                            val webIntent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://open.spotify.com/search/" + Uri.encode(q))
                            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                            startActivity(webIntent)
                        } catch (_: Exception) {}
                    }
                }
            }
            return true
        }

        @JavascriptInterface
        fun setFullVolume(): Boolean {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getAvailableVoices(): String = voiceHelper?.getAvailableVoicesJson() ?: "[]"

        @JavascriptInterface
        fun setVoiceConfig(voiceName: String, pitch: Float, rate: Float) {
            voiceHelper?.setCustomVoiceConfig(voiceName, pitch, rate)
        }

        @JavascriptInterface
        fun setGeminiVoice(voiceName: String) {
            voiceHelper?.setGeminiVoice(voiceName)
        }

        @JavascriptInterface
        fun openTtsSettings() {
            runOnUiThread {
                try {
                    startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }

        @JavascriptInterface
        fun setAlarm(hour: Int, minute: Int, label: String): Boolean {
            val h = hour.coerceIn(0, 23)
            val m = minute.coerceIn(0, 59)
            val msg = label.trim().ifEmpty { "Hinata Alarm" }
            return try {
                runOnUiThread {
                    try {
                        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                            putExtra(AlarmClock.EXTRA_HOUR, h)
                            putExtra(AlarmClock.EXTRA_MINUTES, m)
                            putExtra(AlarmClock.EXTRA_MESSAGE, msg)
                            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        try {
                            val fallback = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                                putExtra(AlarmClock.EXTRA_HOUR, h)
                                putExtra(AlarmClock.EXTRA_MINUTES, m)
                                putExtra(AlarmClock.EXTRA_MESSAGE, msg)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(fallback)
                        } catch (_: Exception) {
                            try {
                                startActivity(Intent(AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: Exception) {}
                        }
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun setTimer(seconds: Int, label: String): Boolean {
            val sec = seconds.coerceAtLeast(1)
            val msg = label.trim().ifEmpty { "Hinata Timer" }
            return try {
                runOnUiThread {
                    try {
                        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                            putExtra(AlarmClock.EXTRA_LENGTH, sec)
                            putExtra(AlarmClock.EXTRA_MESSAGE, msg)
                            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        try {
                            startActivity(Intent(AlarmClock.ACTION_SHOW_TIMERS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: Exception) {}
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun resolvePackageForName(name: String): String? {
            val n = name.lowercase().trim()
            if (AppLauncher.isPaymentOrBankingPackage(n)) return null
            val mapped = when {
                n.contains("youtube") || n.contains("यूट्यूब") -> "com.google.android.youtube"
                n.contains("spotify") || n.contains("स्पॉटिफाई") -> "com.spotify.music"
                n.contains("whatsapp") || n.contains("व्हाट्सएप") -> "com.whatsapp"
                n.contains("chrome") || n.contains("क्रोम") -> "com.android.chrome"
                n.contains("gemini") || n.contains("जेमिनी") -> "com.google.android.apps.bard"
                n.contains("instagram") || n.contains("इंस्टाग्राम") -> "com.instagram.android"
                n.contains("jiocinema") || n.contains("jio cinema") || n.contains("जियो सिनेमा") -> "com.jio.media.ondemand"
                n.contains("hotstar") || n.contains("jiohotstar") || n.contains("हॉटस्टार") -> "in.startv.hotstar"
                n.contains("netflix") || n.contains("नेटफ्लिक्स") -> "com.netflix.mediaclient"
                n.contains("prime video") || n.contains("amazon prime") -> "com.amazon.avod.thirdpartyclient"
                n.contains("mx player") -> "com.mxtech.videoplayer.ad"
                n.contains("telegram") || n.contains("टेलीग्राम") -> "org.telegram.messenger"
                n.contains("facebook") || n.contains("फेसबुक") -> "com.facebook.katana"
                n.contains("snapchat") || n.contains("स्नैपचैट") -> "com.snapchat.android"
                n.contains("map") || n.contains("मैप") -> "com.google.android.apps.maps"
                n.contains("play store") -> "com.android.vending"
                else -> null
            }
            if (mapped != null && !AppLauncher.isPaymentOrBankingPackage(mapped) && packageManager.getLaunchIntentForPackage(mapped) != null) {
                return mapped
            }
            return AppLauncher.findBestLaunchablePackage(this@MainActivity, name)?.first
        }

        @JavascriptInterface
        fun openAppWithSearch(appName: String, query: String): Boolean {
            val q = query.trim()
            val n = appName.lowercase().trim()
            val pkg = resolvePackageForName(n)
            return try {
                runOnUiThread {
                    if (q.isNotEmpty() && pkg != null) {
                        // Try media/search intent inside target app first
                        val tried = listOf(
                            Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, q),
                            Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, q)
                        )
                        for (it in tried) {
                            try {
                                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivity(it)
                                return@runOnUiThread
                            } catch (_: Exception) {}
                        }
                        // App-specific deep links if installed
                        val deepUrl = when {
                            pkg == "com.jio.media.ondemand" -> "https://www.jiocinema.com/search/" + Uri.encode(q)
                            pkg == "in.startv.hotstar" -> "https://www.hotstar.com/in/explore?search_query=" + Uri.encode(q)
                            pkg == "com.netflix.mediaclient" -> "https://www.netflix.com/search?q=" + Uri.encode(q)
                            else -> null
                        }
                        if (deepUrl != null) {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(deepUrl)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                return@runOnUiThread
                            } catch (_: Exception) {}
                        }
                        // Otherwise just launch the app directly
                        val launch = packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(launch)
                            return@runOnUiThread
                        }
                    }
                    // Web fallback for streaming apps not installed on phone
                    val webUrl = when {
                        n.contains("jiocinema") || n.contains("jio cinema") -> "https://www.jiocinema.com/search/" + Uri.encode(q)
                        n.contains("hotstar") -> "https://www.hotstar.com/in/explore?search_query=" + Uri.encode(q)
                        n.contains("netflix") -> "https://www.netflix.com/search?q=" + Uri.encode(q)
                        else -> null
                    }
                    if (webUrl != null) {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } else if (pkg != null) {
                        val launch = packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(launch)
                        }
                    }
                }
                pkg != null || n.contains("jiocinema") || n.contains("hotstar") || n.contains("netflix")
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getWakeEngineStatus(): String {
            val status = HinataWakeModelManager.getStatusJson(this@MainActivity)
            val vm = HinataVoicePrintEngine.getStatusJson(this@MainActivity)
            status.put("voiceMatchEnabled", vm.optBoolean("enabled", false))
            status.put("voiceEnrolled", vm.optBoolean("enrolled", false))
            status.put("sensitivity", vm.optString("sensitivity", "balanced"))
            status.put("thresholdPct", vm.optInt("thresholdPct", 55))
            status.put("lastHeard", vm.optString("lastHeard", ""))
            status.put("lastScorePct", vm.optInt("lastScorePct", -1))
            status.put("lastVoiceMatchUsed", vm.optBoolean("lastVoiceMatchUsed", false))
            status.put("lastPassed", vm.optBoolean("lastPassed", false))
            status.put("lastTestAtMs", vm.optLong("lastTestAtMs", 0L))
            status.put("hasMicPermission", ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            status.put("speechAvailable", SpeechRecognizer.isRecognitionAvailable(this@MainActivity))
            status.put("accessibilityEnabled", HinataAccessibilityService.isServiceBound())
            status.put("accessibilitySettingsEnabled", HinataAccessibilityService.isAccessibilitySettingsEnabled(this@MainActivity))
            status.put("liveMicLevel", vm.optInt("liveMicLevel", 0))
            status.put("liveHeardText", vm.optString("liveHeardText", vm.optString("lastHeard", "")))
            status.put("wakeEngineState", vm.optString("wakeEngineState", "Idle"))
            status.put("wakeEngineError", vm.optString("wakeEngineError", ""))
            val (kwsActiveNow, kwsFramesNow) = BubbleService.getKwsDiagnosticSnapshot()
            status.put("kwsActive", kwsActiveNow)
            status.put("kwsFrames", kwsFramesNow)
            status.put("wakeEnabled", isWakeWordEnabled())
            status.put("wakeName", getWakeWordName())
            return status.toString()
        }

        @JavascriptInterface
        fun hasMicPermission(): Boolean {
            return ContextCompat.checkSelfPermission(
                this@MainActivity, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun requestMicPermission(): Boolean {
            return try {
                runOnUiThread {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        101
                    )
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun openApp(name: String): Boolean = openAppByName(name)

        @JavascriptInterface
        fun openAppByName(name: String): Boolean {
            val n = name.lowercase().trim()
            if (AppLauncher.isPaymentOrBankingPackage(n)) return false
            if (n.contains("setting") || n.contains("सेटिंग")) {
                return try {
                    runOnUiThread {
                        startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    true
                } catch (_: Exception) { false }
            }
            if (n.contains("alarm") || n.contains("clock") || n.contains("अलार्म")) {
                return try {
                    runOnUiThread {
                        startActivity(Intent(AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    true
                } catch (_: Exception) { false }
            }
            val pkg = resolvePackageForName(name)
            if (pkg == null) {
                return AppLauncher.openDynamicApp(this@MainActivity, name).ok
            }
            if (AppLauncher.isPaymentOrBankingPackage(pkg)) return false
            return try {
                runOnUiThread {
                    val launch = packageManager.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun ensureMemoryDb(): HinataMemoryDb {
            return memoryDb ?: HinataMemoryDb(this@MainActivity).also { memoryDb = it }
        }

        @JavascriptInterface
        fun getLiveClockContext(): String {
            return try {
                val now = Date()
                val weekday = SimpleDateFormat("EEEE", Locale.US).format(now)
                val dateStr = SimpleDateFormat("d MMM yyyy", Locale.US).format(now)
                val time12 = SimpleDateFormat("hh:mm a", Locale.US).format(now)
                val timeShort = SimpleDateFormat("h:mm a", Locale.US).format(now)
                val time24 = SimpleDateFormat("HH:mm", Locale.US).format(now)
                val isoDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
                val mmdd = SimpleDateFormat("MM-dd", Locale.US).format(now)
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val bucket = when (hour) {
                    in 0..4 -> "Late Night"
                    in 5..11 -> "Morning"
                    in 12..16 -> "Afternoon"
                    in 17..20 -> "Evening"
                    else -> "Night"
                }
                val tag = "[LIVE_CLOCK: $weekday, $dateStr | $time12 ($time24) | $bucket]"
                JSONObject().apply {
                    put("tag", tag)
                    put("weekday", weekday)
                    put("date", dateStr)
                    put("isoDate", isoDate)
                    put("mmdd", mmdd)
                    put("time12", time12)
                    put("timeShort", timeShort)
                    put("time24", time24)
                    put("bucket", bucket)
                    put("epochMs", now.time)
                }.toString()
            } catch (_: Exception) {
                "{}"
            }
        }

        @JavascriptInterface
        fun verifyCreatorCode(code: String): Boolean {
            if (!requireTrusted()) return false
            return HinataMemoryDb.verifyAndUnlockCreator(this@MainActivity, code)
        }

        @JavascriptInterface
        fun lockCreatorMode(): Boolean {
            HinataMemoryDb.lockCreatorMode(this@MainActivity)
            return true
        }

        @JavascriptInterface
        fun getMemoryTierStats(): String {
            return try {
                val db = ensureMemoryDb()
                val unlocked = HinataMemoryDb.isCreatorUnlocked(this@MainActivity)
                JSONObject().apply {
                    put("unlocked", unlocked)
                    put("count", db.getTotalMemoryCount(unlocked))
                    put("standardLimit", HinataMemoryDb.STANDARD_LIMIT)
                    put("dbSizeKb", db.getDbSizeKb())
                    put("vibe", getCreatorVibe())
                    put("modelOverride", getCreatorModelOverride())
                    put("lastLatencyMs", getLastApiLatencyMs())
                }.toString()
            } catch (_: Exception) {
                "{}"
            }
        }

        @JavascriptInterface
        fun saveAutoMemory(
            category: String,
            title: String,
            content: String,
            eventDate: String,
            keywords: String,
            importance: Int,
            isPrivate: Boolean
        ): String {
            return try {
                val db = ensureMemoryDb()
                val cleanDate = eventDate.trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                val res = db.saveMemory(
                    category = category,
                    title = title,
                    content = content,
                    eventDate = cleanDate,
                    keywords = keywords,
                    importance = importance,
                    isPrivate = isPrivate
                )
                val unlocked = HinataMemoryDb.isCreatorUnlocked(this@MainActivity)
                JSONObject().apply {
                    put("ok", res.first > 0L)
                    put("id", res.first)
                    put("inserted", res.second)
                    put("count", db.getTotalMemoryCount(unlocked))
                    put("standardLimit", HinataMemoryDb.STANDARD_LIMIT)
                    put("unlocked", unlocked)
                }.toString()
            } catch (ex: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", ex.message ?: "Save failed")
                }.toString()
            }
        }

        @JavascriptInterface
        fun queryMemoriesForSettings(categoryFilter: String, searchQuery: String): String {
            return try {
                val db = ensureMemoryDb()
                val unlocked = HinataMemoryDb.isCreatorUnlocked(this@MainActivity)
                val limit = if (unlocked) 300 else HinataMemoryDb.STANDARD_LIMIT
                val items = db.queryFilteredMemories(categoryFilter, searchQuery, limit)
                val arr = JSONArray()
                for (m in items) {
                    arr.put(JSONObject().apply {
                        put("id", m.id)
                        put("category", m.category)
                        put("title", m.title)
                        put("content", m.content)
                        put("eventDate", m.eventDate ?: "")
                        put("keywords", m.keywords)
                        put("importance", m.importance)
                        put("isPrivate", m.isPrivate)
                        put("createdAt", m.createdAt)
                    })
                }
                JSONObject().apply {
                    put("unlocked", unlocked)
                    put("count", db.getTotalMemoryCount(unlocked))
                    put("standardLimit", HinataMemoryDb.STANDARD_LIMIT)
                    put("dbSizeKb", db.getDbSizeKb())
                    put("lastLatencyMs", getLastApiLatencyMs())
                    put("items", arr)
                }.toString()
            } catch (_: Exception) {
                "{\"unlocked\":false,\"count\":0,\"standardLimit\":50,\"dbSizeKb\":0,\"lastLatencyMs\":0,\"items\":[]}"
            }
        }

        @JavascriptInterface
        fun deleteMemoryById(id: Long): String {
            return try {
                val db = ensureMemoryDb()
                val ok = db.deleteById(id)
                val unlocked = HinataMemoryDb.isCreatorUnlocked(this@MainActivity)
                JSONObject().apply {
                    put("ok", ok)
                    put("count", db.getTotalMemoryCount(unlocked))
                }.toString()
            } catch (_: Exception) {
                "{\"ok\":false,\"count\":0}"
            }
        }

        @JavascriptInterface
        fun buildAiMemoryPromptContext(userQuery: String): String {
            return try {
                ensureMemoryDb().buildAiRecallContext(userQuery)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun exportMemoriesBackupJson(): String {
            if (!HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "Creator access required")
                }.toString()
            }
            return try {
                ensureMemoryDb().exportBackupJson()
            } catch (ex: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", ex.message ?: "Export failed")
                }.toString()
            }
        }

        @JavascriptInterface
        fun importMemoriesBackupJson(rawJson: String): String {
            if (!HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "Creator access required")
                }.toString()
            }
            return try {
                ensureMemoryDb().importBackupJson(rawJson).toString()
            } catch (ex: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", ex.message ?: "Import failed")
                }.toString()
            }
        }

        @JavascriptInterface
        fun setCreatorVibe(vibe: String): String {
            if (!HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) return "bestfriend"
            val clean = when (vibe.trim().lowercase(Locale.US)) {
                "playful", "witty" -> "playful"
                "focused", "pro" -> "focused"
                else -> "bestfriend"
            }
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("creator_vibe_preset", clean)
                .apply()
            return clean
        }

        @JavascriptInterface
        fun getCreatorVibe(): String {
            if (!HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) return "standard"
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getString("creator_vibe_preset", "bestfriend") ?: "bestfriend"
        }

        @JavascriptInterface
        fun setCreatorModelOverride(model: String): String {
            if (!HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) return "auto"
            val allowed = setOf(
                "auto",
                "gemini-3.5-flash-lite",
                "gemini-3.8-flash",
                "gemini-3.1-flash-lite",
                "gemini-2.5-flash-lite",
                "gemini-2.5-flash"
            )
            val clean = model.trim().takeIf { it in allowed } ?: "auto"
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("creator_model_override", clean)
                .apply()
            return clean
        }

        @JavascriptInterface
        fun getCreatorModelOverride(): String {
            if (!HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) return "auto"
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getString("creator_model_override", "auto") ?: "auto"
        }

        @JavascriptInterface
        fun getAntiTheftConfigJson(): String {
            if (!requireTrusted() || !HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return "{\"ok\":false,\"error\":\"Creator access required\"}"
            }
            return HinataAntiTheftGuardian.getConfigJson(this@MainActivity).toString()
        }

        @JavascriptInterface
        fun saveAntiTheftConfigJson(rawJson: String): String {
            if (!requireTrusted() || !HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return "{\"ok\":false,\"error\":\"Creator access required\"}"
            }
            return HinataAntiTheftGuardian.saveConfigJson(this@MainActivity, rawJson).toString()
        }

        @JavascriptInterface
        fun setAntiTheftEnabled(enabled: Boolean): String {
            if (!requireTrusted() || !HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return "{\"ok\":false,\"error\":\"Creator access required\"}"
            }
            if (enabled && !HinataAntiTheftGuardian.hasFineLocationPermission(this@MainActivity) &&
                !HinataAntiTheftGuardian.hasCoarseLocationPermission(this@MainActivity)
            ) {
                requestAntiTheftLocationPermissions(backgroundToo = true)
            }
            HinataAntiTheftGuardian.setEnabled(this@MainActivity, enabled)
            return HinataAntiTheftGuardian.getConfigJson(this@MainActivity).toString()
        }

        @JavascriptInterface
        fun requestAntiTheftLocationPermissions(backgroundToo: Boolean): String {
            if (!requireTrusted() || !HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return "{\"ok\":false}"
            }
            val hasFg = HinataAntiTheftGuardian.hasFineLocationPermission(this@MainActivity) ||
                HinataAntiTheftGuardian.hasCoarseLocationPermission(this@MainActivity)
            val hasBg = HinataAntiTheftGuardian.hasBackgroundLocationPermission(this@MainActivity)
            runOnUiThread {
                if (!hasFg) {
                    pendingBgLocationRequest = backgroundToo
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                        106
                    )
                } else if (backgroundToo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasBg) {
                    pendingBgLocationRequest = false
                    try {
                        ActivityCompat.requestPermissions(
                            this@MainActivity,
                            arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                            107
                        )
                    } catch (_: Exception) {
                        openAppPermissionDetails()
                    }
                }
            }
            return JSONObject().apply {
                put("ok", true)
                put("fineLocationPerm", hasFg)
                put("bgLocationPerm", hasBg)
            }.toString()
        }

        @JavascriptInterface
        fun sendTestAntiTheftAlertAsync(callbackId: String): Boolean {
            if (!requireTrusted() || !HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return false
            }
            Thread {
                val res = HinataAntiTheftGuardian.sendFindMyPhoneAlertBlocking(this@MainActivity, "Manual Test Alert")
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val cb = JSONObject.quote(callbackId)
                        val payload = JSONObject.quote(res.toString())
                        webView.evaluateJavascript(
                            "window.onAntiTheftTestResult && window.onAntiTheftTestResult($cb, $payload);",
                            null
                        )
                    }
                }
            }.apply {
                name = "Hinata-AntiTheftTest"
                isDaemon = true
            }.start()
            return true
        }

        @JavascriptInterface
        fun stopAntiTheftRingAlert(): Boolean {
            if (!requireTrusted() || !HinataMemoryDb.isCreatorUnlocked(this@MainActivity)) {
                return false
            }
            HinataAntiTheftGuardian.stopRingAlert(this@MainActivity)
            return true
        }

        @JavascriptInterface
        fun setLastApiLatencyMs(ms: Long) {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putLong("last_api_latency_ms", ms.coerceAtLeast(0L))
                .apply()
        }

        @JavascriptInterface
        fun getLastApiLatencyMs(): Long {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getLong("last_api_latency_ms", 0L)
        }

        @JavascriptInterface
        fun getAvatar3dStatus(): String {
            return HinataAvatarManager.getStatusJson(this@MainActivity).toString()
        }

        @JavascriptInterface
        fun setAvatar3dEnabled(enabled: Boolean): Boolean {
            return HinataAvatarManager.setModeEnabled(this@MainActivity, enabled)
        }

        @JavascriptInterface
        fun importCustomVrm(): Boolean {
            return try {
                runOnUiThread {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(
                            Intent.EXTRA_MIME_TYPES,
                            arrayOf("model/gltf-binary", "model/gltf+json", "application/octet-stream", "*/*")
                        )
                    }
                    vrmPickerLauncher.launch(Intent.createChooser(intent, "3D VRM Avatar chunein (.vrm, max 50MB)"))
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun clearCustomVrm(): String {
            return HinataAvatarManager.clearCustomVrm(this@MainActivity).toString()
        }

        @JavascriptInterface
        fun setWriteSystemSettings(): Boolean {
            runOnUiThread {
                try {
                    val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                } catch (_: Exception) {}
            }
            return true
        }

        @JavascriptInterface
        fun canWriteSystemSettings(): Boolean {
            return try { Settings.System.canWrite(this@MainActivity) } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun getBossHabitAdaptiveContext(rawQuery: String): String {
            if (!requireTrusted()) return ""
            return try { BossHabitEngine.buildPromptContext(this@MainActivity, rawQuery) } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun runJarvisProtocol(protocol: String): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            return try {
                val res = HinataRoutines.executeJarvisProtocol(this@MainActivity, protocol, inGame = false)
                JSONObject().apply {
                    put("ok", true)
                    put("title", CommandParser.normalizeDigitsToEnglish(res.title))
                    put("popup", CommandParser.normalizeDigitsToEnglish(res.popupText))
                    put("speak", CommandParser.normalizeDigitsToEnglish(res.speakText))
                }.toString()
            } catch (ex: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("popup", ex.message ?: "Protocol failed")
                }.toString()
            }
        }

        @JavascriptInterface
        fun getJarvisTacticalHud(): String {
            if (!requireTrusted()) return "{}"
            return try {
                val (popup, speak) = HinataBatteryMonitor.buildJarvisTacticalHud(this@MainActivity)
                JSONObject().apply {
                    put("ok", true)
                    put("popup", CommandParser.normalizeDigitsToEnglish(popup))
                    put("speak", CommandParser.normalizeDigitsToEnglish(speak))
                }.toString()
            } catch (_: Exception) {
                "{\"ok\":false}"
            }
        }

        @JavascriptInterface
        fun scanExternalScreenWithJarvis(): String {
            if (!requireTrusted()) return "Untrusted origin"
            val apiKey = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getString("gemini_api_key", "")?.trim().orEmpty()
            HinataRoutines.runJarvisScreenScanAsync(this@MainActivity, apiKey) { _, title, text ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                        val safeTitle = CommandParser.normalizeDigitsToEnglish(title)
                        val safeText = CommandParser.normalizeDigitsToEnglish(text)
                        val t = JSONObject.quote(safeTitle)
                        val m = JSONObject.quote(safeText)
                        webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
                        voiceHelper?.speak(safeText)
                    }
                }
            }
            return "__ASYNC__"
        }

        @JavascriptInterface
        fun teleportDeepLink(target: String, arg: String): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val out = AppLauncher.teleportTo(this@MainActivity, target, arg)
            return JSONObject().apply {
                put("ok", out.ok)
                put("popup", out.popupText)
                put("speak", out.speakText)
            }.toString()
        }

        @JavascriptInterface
        fun examCoachGetDashboard(): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try { db.getDashboardJson() } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun examCoachCreateSubject(name: String): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try {
                val created = db.createOrGetSubject(name)
                JSONObject().apply {
                    put("ok", created != null)
                    put("subjectName", created?.name ?: "")
                }.toString()
            } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun examCoachDeleteSubject(subjectId: Long): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try {
                val ok = db.deleteSubject(subjectId)
                JSONObject().put("ok", ok).toString()
            } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun examCoachPickPdfForSubject(subjectName: String): Boolean {
            if (!requireTrusted()) return false
            pendingExamSubjectForImport = subjectName.trim().ifEmpty { "General" }
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf"))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    examPdfPickerLauncher.launch(intent)
                } catch (_: Exception) {}
            }
            return true
        }

        @JavascriptInterface
        fun examCoachSetSchedule(subjectName: String, hour: Int, minute: Int, enabled: Boolean): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try {
                val (ok, msg) = db.setSubjectSchedule(subjectName, hour, minute, enabled)
                JSONObject().apply {
                    put("ok", ok)
                    put("message", msg)
                }.toString()
            } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun examCoachAskNextQuestion(subjectName: String): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try {
                val q = db.getNextQuestionForSubject(subjectName)
                if (q == null) {
                    HinataAutoAuditEngine.logIssue(
                        context = this@MainActivity,
                        category = "EXAM_PDF",
                        source = "AUTO_SYSTEM",
                        userPrompt = subjectName,
                        detail = "In-app Exam Coach empty question (subject='$subjectName')"
                    )
                    JSONObject().apply {
                        put("ok", false)
                        put("message", if (subjectName.isNotBlank()) "$subjectName mein koi pending question nahi hai — PDF import karein ya manual note add karein." else "Abhi koi pending question nahi hai — Exam Coach 2027 mein PDF add karein.")
                    }.toString()
                } else {
                    JSONObject().apply {
                        put("ok", true)
                        put("id", q.id)
                        put("subjectName", q.subjectName)
                        put("sourceDoc", q.sourceDoc)
                        put("question", q.question)
                        put("answer", q.answer)
                        put("reviewCount", q.reviewCount)
                    }.toString()
                }
            } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun examCoachAdvanceNextQuestion(subjectName: String): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try {
                val q = db.getNextQuestionForSubject(subjectName, advanceToNext = true)
                if (q == null) {
                    HinataAutoAuditEngine.logIssue(
                        context = this@MainActivity,
                        category = "EXAM_PDF",
                        source = "AUTO_SYSTEM",
                        userPrompt = subjectName,
                        detail = "In-app Exam Coach advance empty question (subject='$subjectName')"
                    )
                    JSONObject().apply {
                        put("ok", false)
                        put("message", if (subjectName.isNotBlank()) "$subjectName mein koi pending question nahi hai — PDF import karein ya manual note add karein." else "Abhi koi pending question nahi hai — Exam Coach 2027 mein PDF add karein.")
                    }.toString()
                } else {
                    JSONObject().apply {
                        put("ok", true)
                        put("id", q.id)
                        put("subjectName", q.subjectName)
                        put("sourceDoc", q.sourceDoc)
                        put("question", q.question)
                        put("answer", q.answer)
                        put("reviewCount", q.reviewCount)
                    }.toString()
                }
            } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun examCoachClearActiveQuestion(): Boolean {
            if (!requireTrusted()) return false
            HinataExamCoachDb.clearActiveQuestionPrefs(this@MainActivity)
            return true
        }

        @JavascriptInterface
        fun examCoachConfirmMastered(): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try {
                val (ok, subj, nextQ) = db.confirmActiveQuestionMastered()
                JSONObject().apply {
                    put("ok", ok)
                    put("subjectName", subj?.name ?: "")
                    put("masteredCount", subj?.masteredCount ?: 0)
                    put("totalCount", subj?.totalCount ?: 0)
                    put("hasNext", nextQ != null)
                    put("progressText", db.buildProgressSummary(subj?.name ?: ""))
                }.toString()
            } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun examCoachAddQuickQuestion(subjectName: String, question: String, answer: String): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            val db = HinataExamCoachDb(this@MainActivity)
            return try {
                val ok = db.addManualQuestion(subjectName, question, answer)
                JSONObject().put("ok", ok).toString()
            } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun getExamCoachProgressSummary(subjectName: String): String {
            if (!requireTrusted()) return ""
            val db = HinataExamCoachDb(this@MainActivity)
            return try { db.buildProgressSummary(subjectName) } finally { try { db.close() } catch (_: Exception) {} }
        }

        @JavascriptInterface
        fun exportBackupViaSaf(): Boolean {
            if (!requireTrusted()) return false
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "Lucy_Backup.json")
                    }
                    backupExportLauncher.launch(intent)
                } catch (_: Exception) {}
            }
            return true
        }

        @JavascriptInterface
        fun importBackupViaSaf(): Boolean {
            if (!requireTrusted()) return false
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))
                    }
                    backupImportLauncher.launch(intent)
                } catch (_: Exception) {}
            }
            return true
        }

        @JavascriptInterface
        fun isWarmCompanionMode(): Boolean {
            if (!requireTrusted()) return false
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("warm_companion_mode", true)
        }

        @JavascriptInterface
        fun setWarmCompanionMode(enabled: Boolean): Boolean {
            if (!requireTrusted()) return false
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("warm_companion_mode", enabled)
                .putString("hinata_mood", if (enabled) "girlfriend" else "bestfriend")
                .apply()
            return enabled
        }

        @JavascriptInterface
        fun getClipboardVaultJson(): String {
            if (!requireTrusted()) return "[]"
            return try {
                ClipboardVault.getItemsJsonString(this@MainActivity)
            } catch (_: Exception) {
                "[]"
            }
        }

        @JavascriptInterface
        fun clearClipboardVault(): Boolean {
            if (!requireTrusted()) return false
            ClipboardVault.clearVault(this@MainActivity)
            return true
        }

        @JavascriptInterface
        fun copyVaultItemToClipboard(text: String): Boolean {
            if (!requireTrusted()) return false
            val clean = text.trim()
            if (clean.isEmpty()) return false
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Hinata Vault", clean))
                ClipboardVault.recordText(this@MainActivity, clean, packageName)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun evaluateOfflineBrain(query: String): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            return try {
                val res = OfflineBrain.tryEvaluate(this@MainActivity, query)
                if (res == null) {
                    "{\"ok\":false}"
                } else {
                    JSONObject().apply {
                        put("ok", true)
                        put("title", res.title)
                        put("display", res.displayText)
                        put("speak", res.speakText)
                    }.toString()
                }
            } catch (_: Exception) {
                "{\"ok\":false}"
            }
        }

        @JavascriptInterface
        fun getFinanceBriefConfig(): String {
            return try {
                val (lastText, lastAt) = HinataFinanceNewsManager.getLastSavedBrief(this@MainActivity)
                JSONObject().apply {
                    put("enabled", HinataFinanceScheduler.isEnabled(this@MainActivity))
                    put("hour", HinataFinanceScheduler.getHour(this@MainActivity))
                    put("minute", HinataFinanceScheduler.getMinute(this@MainActivity))
                    put("lastBriefText", lastText)
                    put("lastBriefAt", lastAt)
                    put("cachedCount", HinataFinanceNewsManager.getCachedCount(this@MainActivity))
                }.toString()
            } catch (_: Exception) {
                "{}"
            }
        }

        @JavascriptInterface
        fun setFinanceBriefConfig(enabled: Boolean, hour: Int, minute: Int): String {
            if (!requireTrusted()) return "{\"ok\":false}"
            return try {
                HinataFinanceScheduler.setScheduleConfig(this@MainActivity, enabled, hour, minute)
                getFinanceBriefConfig()
            } catch (_: Exception) {
                "{\"ok\":false}"
            }
        }

        @JavascriptInterface
        fun autoAuditLogJs(category: String, userPrompt: String, lucyResponse: String, detail: String) {
            if (!requireTrusted()) return
            try {
                val src = if (category.equals("USER_COMPLAINT", ignoreCase = true) || userPrompt.isNotBlank()) {
                    "AUTO_CONVERSATION"
                } else {
                    "AUTO_SYSTEM"
                }
                HinataAutoAuditEngine.logIssue(
                    context = this@MainActivity,
                    category = category,
                    source = src,
                    userPrompt = userPrompt,
                    lucyResponse = lucyResponse,
                    detail = detail
                )
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun autoAuditLearnRule(ruleText: String) {
            if (!requireTrusted()) return
            try {
                HinataAutoAuditEngine.learnRule(this@MainActivity, ruleText)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun autoAuditGetLearnedRules(): String {
            if (!requireTrusted()) return ""
            return try {
                HinataAutoAuditEngine.getLearnedRulesPromptBlock(this@MainActivity)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun autoAuditGetSummaryJson(): String {
            if (!requireTrusted()) return "{\"totalIssues\":0,\"totalOccurrences\":0,\"totalRules\":0,\"issues\":[],\"rules\":[]}"
            return try {
                HinataAutoAuditEngine.getSummaryJson(this@MainActivity)
            } catch (_: Exception) {
                "{\"totalIssues\":0,\"totalOccurrences\":0,\"totalRules\":0,\"issues\":[],\"rules\":[]}"
            }
        }

        @JavascriptInterface
        fun autoAuditCopyReport(): Boolean {
            if (!requireTrusted()) return false
            return try {
                val report = HinataAutoAuditEngine.buildFullReport(this@MainActivity)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Lucy Auto-Audit Report", report))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun autoAuditDeleteIssue(id: String): Boolean {
            if (!requireTrusted()) return false
            return try {
                HinataAutoAuditEngine.deleteIssue(this@MainActivity, id)
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun autoAuditDeleteRule(id: String): Boolean {
            if (!requireTrusted()) return false
            return try {
                HinataAutoAuditEngine.deleteRule(this@MainActivity, id)
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun autoAuditClearAll(): Boolean {
            if (!requireTrusted()) return false
            return try {
                HinataAutoAuditEngine.clearAll(this@MainActivity)
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun isAppInForeground(): Boolean = isMainActivityForeground && MainActivity.isAppInForeground

        @JavascriptInterface
        fun fetchLiveWeatherAsync(reqId: Int): Boolean {
            if (!requireTrusted()) return false
            HinataDeviceControls.fetchOpenMeteoWeatherAsync(this@MainActivity) { report ->
                val obj = JSONObject().apply {
                    put("ok", report.ok)
                    put("city", report.city)
                    put("tempC", report.tempC)
                    put("condition", report.condition)
                    put("humidityPct", report.humidityPct)
                    put("highC", report.highC)
                    put("lowC", report.lowC)
                    put("summary", CommandParser.normalizeDigitsToEnglish(report.summaryText))
                    put("error", if (report.ok) "" else report.summaryText)
                }
                val safeJson = JSONObject.quote(obj.toString())
                runOnUiThread {
                    if (::webView.isInitialized && !isFinishing && !isDestroyed && isTrustedWebOrigin) {
                        webView.evaluateJavascript(
                            "window.onLucyWeatherReady && window.onLucyWeatherReady($reqId, $safeJson);",
                            null
                        )
                    }
                }
            }
            return true
        }

        @JavascriptInterface
        fun notifyAiReplyReady(preview: String) {
            if (!requireTrusted()) return
            HinataTaskNotifier.notifyQuietReplyReady(this@MainActivity, preview)
        }

        @JavascriptInterface
        fun fetchFinanceNewsBriefNow(): Boolean {
            if (!requireTrusted()) return false
            HinataFinanceNewsManager.fetchAndSummarizeBriefAsync(this@MainActivity, forceRefresh = true) { brief ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val payload = JSONObject.quote(brief)
                        webView.evaluateJavascript(
                            "window.onHinataFinanceBrief && window.onHinataFinanceBrief($payload, true);",
                            null
                        )
                    }
                }
            }
            return true
        }

        @JavascriptInterface
        fun getLiveFinancePromptContext(): String {
            if (!requireTrusted()) return ""
            return try {
                HinataFinanceNewsManager.buildPromptHeadlineContextBlocking(this@MainActivity)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun getLivePublicNewsContext(query: String): String {
            if (!requireTrusted()) return ""
            return try {
                HinataFinanceNewsManager.buildPublicNewsSearchContextBlocking(this@MainActivity, query, maxWallMs = 4000L)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun fetchLivePublicNewsContextAsync(requestId: Int, query: String): Boolean {
            if (!requireTrusted()) return false
            HinataFinanceNewsManager.fetchPublicNewsSearchAsync(this@MainActivity, query) { newsCtx ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val payload = JSONObject.quote(newsCtx)
                        webView.evaluateJavascript(
                            "window.onHinataNewsContextReady && window.onHinataNewsContextReady($requestId, $payload);",
                            null
                        )
                    }
                }
            }
            return true
        }

        @JavascriptInterface
        fun runNativeHealthCheck(): String {
            if (!requireTrusted()) return "{\"ok\":false,\"error\":\"Untrusted origin\"}"
            return try {
                val db = ensureMemoryDb()
                val dbStats = db.getHealthStatsJson()
                val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                val apiKeyPresent = !prefs.getString("gemini_api_key", "")?.trim().isNullOrEmpty()
                val micOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                val camOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_AUDIO
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }
                val musicPermOk = ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) == PackageManager.PERMISSION_GRANTED
                val notifPermOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                val notifAccess = HinataNotificationListener.isListenerEnabled(this@MainActivity)
                if (notifAccess) HinataNotificationListener.requestRebindIfNeeded(this@MainActivity)
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val audioFocusReady = am != null && am.mode != AudioManager.MODE_IN_CALL
                val cachedModels = HinataAiRouter.readCachedDiscoveredModels(this@MainActivity)

                JSONObject().apply {
                    put("ok", dbStats.optBoolean("ok", false))
                    put("db", dbStats)
                    put("apiKeyPresent", apiKeyPresent)
                    put("micPerm", micOk)
                    put("cameraPerm", camOk)
                    put("musicPerm", musicPermOk)
                    put("postNotifPerm", notifPermOk)
                    put("overlayOk", Settings.canDrawOverlays(this@MainActivity))
                    put("accessibilityBound", HinataAccessibilityService.isServiceBound())
                    put("accessibilitySettings", HinataAccessibilityService.isAccessibilitySettingsEnabled(this@MainActivity))
                    put("notifAccess", notifAccess)
                    put("notifConnected", HinataNotificationListener.isListenerConnected())
                    put("audioFocusReady", audioFocusReady)
                    put("bubbleRunning", BubbleService.isServiceRunning)
                    put("musicPlaying", HinataMusicPlayer.isPlaying())
                    put("audioFgsRunning", HinataAudioService.isRunning)
                    put("cachedModelsCount", cachedModels.size)
                    put("trustedOrigin", isTrustedWebOrigin)
                }.toString()
            } catch (ex: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("error", ex.message ?: "Native check failed")
                }.toString()
            }
        }

        /**
         * Strictly Read-Only Full Self-Audit & Black-Box Diagnostic Scanner.
         * Never mutates settings, prefs, caches, or service bindings during scan.
         */
        @JavascriptInterface
        fun runFullSelfAudit(jsDiagJson: String = "{}"): String {
            if (!requireTrusted()) return "{\"ok\":false,\"error\":\"Untrusted origin\"}"
            return try {
                val jsDiag = try { JSONObject(jsDiagJson.ifBlank { "{}" }) } catch (_: Exception) { JSONObject() }
                val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                val db = ensureMemoryDb()
                val dbStats = db.getHealthStatsJson()

                val pkgInfo = try { packageManager.getPackageInfo(packageName, 0) } catch (_: Exception) { null }
                val appVerName = pkgInfo?.versionName ?: "60.0"
                val appVerCode = if (pkgInfo == null) 60L else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()

                val apiKeyPresent = !prefs.getString("gemini_api_key", "")?.trim().isNullOrEmpty()
                val micOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                val camOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_AUDIO
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }
                val musicPermOk = ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) == PackageManager.PERMISSION_GRANTED
                val notifPermOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                val overlayOk = Settings.canDrawOverlays(this@MainActivity)

                val accSettingsOn = HinataAccessibilityService.isAccessibilitySettingsEnabled(this@MainActivity)
                val accBound = HinataAccessibilityService.isServiceBound()
                val notifAccessOn = HinataNotificationListener.isListenerEnabled(this@MainActivity)
                val notifConnected = HinataNotificationListener.isListenerConnected()

                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                val batteryUnrestricted = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm != null) {
                        pm.isIgnoringBatteryOptimizations(packageName)
                    } else true
                } catch (_: Exception) { false }

                val wakeName = prefs.getString("wake_word_name", "Lucy")?.trim()?.ifEmpty { "Lucy" } ?: "Lucy"
                val bubbleEnabled = prefs.getBoolean("bubble_user_enabled", false)
                val bubbleWakeEnabled = prefs.getBoolean("wake_word_enabled", false)
                val inAppWakeEnabled = prefs.getBoolean("in_app_wake_enabled", false)
                val speechAvail = SpeechRecognizer.isRecognitionAvailable(this@MainActivity)

                val nativeModels = HinataAiRouter.readCachedDiscoveredModels(this@MainActivity)
                val cbSnap = HinataAiRouter.getCircuitBreakerSnapshotJson()
                val bbSnap = HinataBlackBoxLogger.getSnapshotReadOnly(this@MainActivity)

                val workingOk = JSONArray()
                val issues = JSONArray()
                val suggestions = JSONArray()

                // SQLite & Memory
                if (dbStats.optBoolean("ok", false)) {
                    workingOk.put("SQLite Memory DB healthy (${dbStats.optInt("memoriesCount", 0)} memories, ${dbStats.optLong("dbSizeKb", 0)} KB, ${if (dbStats.optBoolean("walEnabled", false)) "WAL" else "Journal"})")
                } else {
                    issues.put("SQLite Memory DB check failed")
                    suggestions.put("Export a memory backup from Settings -> Memory & Moments and restart the app.")
                }

                // API & Models
                val jsDiscCount = jsDiag.optInt("discoveredCount", 0)
                val jsModelsArr = jsDiag.optJSONArray("discoveredModels") ?: JSONArray()
                val totalDiscovered = maxOf(nativeModels.size, jsDiscCount)
                val avgLat = bbSnap.optLong("avgLatencyMs", 0L).let { if (it > 0L) it else jsDiag.optLong("lastLatencyMs", 0L) }
                val activeModelLabel = jsDiag.optString("workingModel", "").ifBlank { cbSnap.optString("lastWorkingModel", "") }
                if (apiKeyPresent) {
                    workingOk.put("Gemini API Key configured ($totalDiscovered cached models${if (activeModelLabel.isNotEmpty()) ", winner: $activeModelLabel" else ""}${if (avgLat > 0L) ", avg latency: ${avgLat}ms" else ""})")
                } else {
                    issues.put("Gemini API Key is not saved")
                    suggestions.put("Add your Gemini API Key in Settings -> API Key & AI Engine for live AI, Camera, and Aoede voice.")
                }

                val jsPingErr = jsDiag.optString("livePingError", "").trim()
                val jsPingOk = jsDiag.optBoolean("livePingOk", false)
                val jsPingRtt = jsDiag.optInt("livePingLatencyMs", 0)
                if (jsPingOk) {
                    workingOk.put("Live Gemini API reachable right now (${jsPingRtt}ms)")
                } else if (jsPingErr.isNotEmpty()) {
                    issues.put("Live Gemini ping issue: $jsPingErr")
                }

                // Cooldowns & Free Tier Search flag
                val nativeCooldowns = cbSnap.optJSONArray("cooldowns") ?: JSONArray()
                val jsCooldowns = jsDiag.optJSONArray("cooldowns") ?: JSONArray()
                if (nativeCooldowns.length() == 0 && jsCooldowns.length() == 0) {
                    workingOk.put("AI Circuit Breaker clear (0 models on cooldown)")
                } else {
                    val cdParts = ArrayList<String>()
                    for (i in 0 until nativeCooldowns.length()) {
                        val o = nativeCooldowns.optJSONObject(i) ?: continue
                        cdParts.add("${o.optString("model")}(${o.optInt("remainingSec")}s)")
                    }
                    for (i in 0 until jsCooldowns.length()) {
                        val o = jsCooldowns.optJSONObject(i) ?: continue
                        cdParts.add("${o.optString("model")}(${o.optInt("remainingSec")}s)")
                    }
                    issues.put("Model circuit-breaker active: ${cdParts.distinct().joinToString(", ")}")
                    suggestions.put("Cooldown models recover automatically after 60s; check quota/network if 429/timeout repeats.")
                }
                if (jsDiag.optBoolean("freeTierSearchDisabled", false)) {
                    suggestions.put("Free-Tier google_search grounding cooldown active (safe fallback enabled; RSS + direct-link finder work keyless).")
                }

                // Permissions
                if (micOk && camOk && musicPermOk) {
                    workingOk.put("Core runtime permissions granted (Microphone, Camera, Local Audio)")
                } else {
                    val miss = ArrayList<String>()
                    if (!micOk) miss.add("Microphone")
                    if (!camOk) miss.add("Camera")
                    if (!musicPermOk) miss.add("Audio/Storage")
                    issues.put("Missing runtime permissions: ${miss.joinToString(", ")}")
                    suggestions.put("Grant ${miss.joinToString(", ")} permissions in Android App Settings.")
                }
                if (!notifPermOk) {
                    issues.put("POST_NOTIFICATIONS permission missing (blocks Finance Brief & timer alerts)")
                } else {
                    workingOk.put("Notification posting permission granted")
                }

                // Accessibility & Notification Listener
                when {
                    accBound -> workingOk.put("Accessibility Service connected & bound (scrolling/gestures ready)")
                    accSettingsOn -> {
                        issues.put("Accessibility toggle is ON in Android Settings, but OS is NOT currently bound")
                        suggestions.put("Toggle Accessibility -> Lucy Accessibility OFF then ON (and enable 'Allow restricted settings' in App Info on Realme/Android 13+).")
                    }
                    else -> {
                        issues.put("Accessibility Service is OFF (hands-free screen scrolling & back/home disabled)")
                        suggestions.put("Turn ON Lucy Accessibility in Settings if you want hands-free Reels/page scrolling.")
                    }
                }
                when {
                    notifConnected -> workingOk.put("Notification Listener connected (WhatsApp read & Direct Reply ready)")
                    notifAccessOn -> {
                        issues.put("Notification Listener allowed in Settings, currently disconnected from OS")
                        suggestions.put("Toggle Notification Access for Lucy OFF/ON once to restore WhatsApp message reader.")
                    }
                    else -> suggestions.put("Notification Access is OFF (optional: enable to read/reply to WhatsApp messages by voice).")
                }

                workingOk.put("Web UI Source: $otaSourceMode ($liveRepoUrl)")

                // Overlay & Wake Word
                val kwsAssetsOk = SherpaWakeEngine.areModelAssetsPresent(this@MainActivity)
                val (kwsActiveNow, kwsFramesNow) = BubbleService.getKwsDiagnosticSnapshot()
                if (overlayOk) {
                    workingOk.put("Floating Overlay permission granted (bubble running: ${if (bubbleEnabled && BubbleService.isServiceRunning) "YES" else "NO"})")
                } else {
                    suggestions.put("Display Over Other Apps is OFF (needed only if you use Floating Bubble).")
                }
                workingOk.put("Wake Engine: Sherpa-ONNX KWS (Silent Offline) | KWS Active: ${if (kwsActiveNow) "YES" else "NO"} (frames: $kwsFramesNow) | Assets: ${if (kwsAssetsOk) "Bundled ✓" else "Missing ✗"} | Wake name: \"$wakeName\" (Bubble Wake: ${if (bubbleWakeEnabled) "ON" else "OFF"}, In-App Wake: ${if (inAppWakeEnabled) "ON" else "OFF"})")
                workingOk.put("Air Wave Dual-Sensor: ${BubbleService.getAirWaveDiagnosticSnapshot()}")
                if (!kwsAssetsOk) {
                    issues.put("Sherpa-ONNX KWS model files are not bundled in assets/kws/")
                    suggestions.put("Rebuild APK via GitHub Actions so Sherpa-ONNX KWS model files and AAR are bundled cleanly.")
                }
                if (speechAvail) {
                    workingOk.put("Single-shot Command SpeechRecognizer available")
                } else {
                    issues.put("Android SpeechRecognizer service reported unavailable (needed after wake detection)")
                    suggestions.put("Enable Google App / Speech Recognition & Synthesis on your phone.")
                }
                val wakeErr = HinataVoicePrintEngine.wakeEngineError.trim()
                if (wakeErr.isNotEmpty()) {
                    issues.put("Wake Engine notice: $wakeErr")
                }

                // Battery optimization
                if (batteryUnrestricted) {
                    workingOk.put("Battery optimization disabled (Unrestricted background reliability)")
                } else {
                    issues.put("Battery optimization is still restricting background tasks (Realme/ColorOS may kill Bubble/Brief)")
                    suggestions.put("Set Lucy Battery usage to 'Unrestricted / Allow background activity' in Phone Settings.")
                }

                // Black-box recent events
                val totalRecorded = bbSnap.optInt("totalRecordedErrors", 0)
                val countsObj = bbSnap.optJSONObject("countsBySubsystem") ?: JSONObject()
                val recentArr = bbSnap.optJSONArray("recentEvents") ?: JSONArray()
                if (totalRecorded == 0) {
                    workingOk.put("Black-Box Logger clean (0 runtime errors recorded)")
                } else {
                    val countPairs = ArrayList<String>()
                    val cKeys = countsObj.keys()
                    while (cKeys.hasNext()) {
                        val k = cKeys.next()
                        countPairs.add("$k:${countsObj.optInt(k, 0)}")
                    }
                    issues.put("Black-Box recorded $totalRecorded runtime events (${countPairs.joinToString(", ")})")
                    val http429 = recentArr.toString().contains("HTTP_429")
                    if (http429) {
                        suggestions.put("HTTP 429 quota hits seen in Black-Box log — avoid rapid duplicate queries or verify free-tier quota.")
                    }
                }

                // Build clean shareable plain-text report
                val tsNow = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val sb = StringBuilder()
                sb.append("LUCY SELF-AUDIT REPORT (READ-ONLY)\n")
                sb.append("App: v").append(appVerName).append(" (code ").append(appVerCode).append(") | Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
                sb.append("Scanned: ").append(tsNow).append("\n\n")
                sb.append("== WORKING OK ==\n")
                for (i in 0 until workingOk.length()) sb.append("- ").append(workingOk.getString(i)).append("\n")
                sb.append("\n== BUGS / ISSUES DETECTED ==\n")
                if (issues.length() == 0) {
                    sb.append("- None detected\n")
                } else {
                    for (i in 0 until issues.length()) sb.append("- ").append(issues.getString(i)).append("\n")
                }
                sb.append("\n== UPGRADE SUGGESTIONS ==\n")
                if (suggestions.length() == 0) {
                    sb.append("- Everything looks optimal right now.\n")
                } else {
                    for (i in 0 until suggestions.length()) sb.append("- ").append(suggestions.getString(i)).append("\n")
                }
                if (recentArr.length() > 0) {
                    sb.append("\n== BLACK-BOX LAST ").append(recentArr.length()).append(" EVENTS (SANITIZED) ==\n")
                    for (i in 0 until recentArr.length()) {
                        val ev = recentArr.optJSONObject(i) ?: continue
                        sb.append("[").append(ev.optString("time")).append("] ")
                            .append(ev.optString("subsystem")).append(" / ")
                            .append(ev.optString("code"))
                        val dt = ev.optString("detail", "")
                        if (dt.isNotEmpty()) sb.append(" - ").append(dt)
                        sb.append("\n")
                    }
                }
                if (nativeModels.isNotEmpty() || jsModelsArr.length() > 0) {
                    val mSample = ArrayList<String>()
                    for (m in nativeModels) mSample.add(m)
                    for (i in 0 until jsModelsArr.length()) mSample.add(jsModelsArr.optString(i))
                    sb.append("\nDiscovered Text Models: ").append(mSample.distinct().take(8).joinToString(", ")).append("\n")
                }

                JSONObject().apply {
                    put("ok", true)
                    put("readOnly", true)
                    put("appVersion", "$appVerName ($appVerCode)")
                    put("androidVersion", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    put("workingOk", workingOk)
                    put("issuesDetected", issues)
                    put("upgradeSuggestions", suggestions)
                    put("blackBox", bbSnap)
                    put("circuitBreaker", cbSnap)
                    put("batteryUnrestricted", batteryUnrestricted)
                    put("reportText", sb.toString().trim())
                }.toString()
            } catch (ex: Exception) {
                HinataBlackBoxLogger.record(this@MainActivity, "SELF_AUDIT", "AUDIT_ERR", ex.message ?: "Audit exception")
                JSONObject().apply {
                    put("ok", false)
                    put("error", ex.message ?: "Self-audit failed")
                }.toString()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        coldStartAtMs = SystemClock.elapsedRealtime()
        memoryDb = HinataMemoryDb(this).also { it.runMaintenanceHygiene() }
        voiceHelper = HinataVoiceHelper(
            this,
            onStatus = { statusMsg ->
                val safe = org.json.JSONObject.quote(statusMsg)
                webView.evaluateJavascript("if (window.onHinataVoiceStatus) window.onHinataVoiceStatus($safe);", null)
            },
            onSpeakingFinished = {
                isHomeVoiceSpeaking = false
                inAppWakeCooldownUntilMs = SystemClock.elapsedRealtime() + 2500L
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                        webView.evaluateJavascript("if (window.onHinataVoicePlaybackDone) window.onHinataVoicePlaybackDone();", null)
                    }
                    scheduleUnifiedHomeWakeSync(2600L)
                }
            },
            onWordProgress = { wordIdx, totalWords, wordText, isDone ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                        val w = JSONObject.quote(wordText)
                        webView.evaluateJavascript(
                            "if (window.onHinataWordHighlight) window.onHinataWordHighlight($wordIdx, $totalWords, $w, $isDone);",
                            null
                        )
                    }
                }
            }
        )

        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        }

        handleTaskNotificationIntent(intent)
        if (pendingExamSubjectFromNotif.isEmpty()) {
            HinataExamCoachDb.clearActiveQuestionPrefs(this)
        }
        HinataFinanceScheduler.ensureScheduled(this)
        if (::webView.isInitialized && webView.progress == 100 && isUrlTrustedForBridge(webView.url)) {
            flushPendingUnifiedHistoryToWeb(webView)
        }
        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        webView.addJavascriptInterface(HinataBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                val trusted = isUrlTrustedForBridge(url)
                isTrustedWebOrigin = trusted
                if (!trusted && view != null) {
                    isLoadingLiveOta = false
                    cancelOtaWatchdog()
                    isTrustedWebOrigin = true
                    view.stopLoading()
                    view.loadUrl(localAssetUrl)
                    return
                }
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                val u = url.orEmpty()
                if (isUrlTrustedForBridge(u)) {
                    isTrustedWebOrigin = true
                    if (!u.startsWith(localAssetUrl) && !otaFallbackTriggered) {
                        isLoadingLiveOta = false
                        cancelOtaWatchdog()
                        otaSourceMode = "live-ota"
                    }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (isUrlTrustedForBridge(url)) {
                    isTrustedWebOrigin = true
                    return false
                }
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    } catch (_: Exception) {
                        true
                    }
                }
                return true
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith(HinataAvatarManager.SERVE_ORIGIN) || url.startsWith(HinataAvatarManager.LEGACY_SERVE_ORIGIN)) {
                    val corsHeaders = mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Access-Control-Allow-Methods" to "GET, OPTIONS",
                        "Access-Control-Allow-Headers" to "*",
                        "Cache-Control" to "no-store"
                    )
                    if (request?.method.equals("OPTIONS", ignoreCase = true)) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            204,
                            "No Content",
                            corsHeaders,
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    val file = HinataAvatarManager.resolveLocalAvatarFile(this@MainActivity, url)
                    if (file != null && file.exists()) {
                        return try {
                            WebResourceResponse(
                                "application/octet-stream",
                                null,
                                200,
                                "OK",
                                corsHeaders,
                                FileInputStream(file)
                            )
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val u = url.orEmpty()
                if (!isUrlTrustedForBridge(u)) {
                    fallbackToLocalAsset(view, "untrusted")
                    return
                }
                isTrustedWebOrigin = true
                if (!u.startsWith(localAssetUrl) && !otaFallbackTriggered) {
                    isLoadingLiveOta = false
                    cancelOtaWatchdog()
                    otaSourceMode = "live-ota"
                } else if (u.startsWith(localAssetUrl)) {
                    isLoadingLiveOta = false
                    cancelOtaWatchdog()
                }
                val brief = pendingFinanceBriefForWeb
                if (brief.isNotEmpty() && isUrlTrustedForBridge(url)) {
                    pendingFinanceBriefForWeb = ""
                    val q = JSONObject.quote(brief)
                    view?.evaluateJavascript("window.onHinataFinanceBrief && window.onHinataFinanceBrief($q, false);", null)
                }
                val pendingExam = pendingExamSubjectFromNotif
                if (pendingExam.isNotEmpty() && isUrlTrustedForBridge(url)) {
                    pendingExamSubjectFromNotif = ""
                    val q = JSONObject.quote(pendingExam)
                    view?.evaluateJavascript("window.onHinataOpenExamCoach && window.onHinataOpenExamCoach($q);", null)
                }
                flushPendingUnifiedHistoryToWeb(view)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    fallbackToLocalAsset(view, "net_${error?.errorCode ?: -1}")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                    val code = errorResponse?.statusCode ?: 0
                    HinataBlackBoxLogger.record(this@MainActivity, "OTA_WEBVIEW", "HTTP_$code", "GitHub Pages HTTP $code -> local fallback")
                    fallbackToLocalAsset(view, "http_$code")
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                if (isLoadingLiveOta || isUrlTrustedForBridge(error?.url)) {
                    val errCode = error?.primaryError ?: -1
                    HinataBlackBoxLogger.record(this@MainActivity, "OTA_WEBVIEW", "SSL_$errCode", "SSL error on OTA -> local fallback")
                    fallbackToLocalAsset(view, "ssl_$errCode")
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                runOnUiThread { request?.grant(request.resources) }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val accepts = fileChooserParams?.acceptTypes?.joinToString(",")?.lowercase().orEmpty()
                    val wantsVrm = accepts.contains("vrm") || accepts.contains("gltf") || accepts.contains("octet-stream")
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(
                            Intent.EXTRA_MIME_TYPES,
                            if (wantsVrm) {
                                arrayOf("model/gltf-binary", "model/gltf+json", "application/octet-stream", "*/*")
                            } else {
                                arrayOf("image/*", "application/pdf", "text/*")
                            }
                        )
                    }
                    val title = if (wantsVrm) "3D VRM Avatar chunein (.vrm)" else "Photo ya PDF chunein"
                    fileChooserLauncher.launch(Intent.createChooser(intent, title))
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("(function(){ return typeof window.handleLucyBackPress === 'function' ? window.handleLucyBackPress() : (window.handleAndroidBack ? window.handleAndroidBack() : false); })()") { res ->
                    if (res != "true") {
                        if (webView.canGoBack()) webView.goBack() else finish()
                    }
                }
            }
        })

        loadHinataUiWithOta()
        webView.post { handleSpecialActionIntent(intent) }
    }

    private val inAppWakeHandler = Handler(Looper.getMainLooper())
    @Volatile private var nativeMicSessionId = 0
    @Volatile private var isManualNativeMicActive = false
    @Volatile private var isInAppWakePausedByUi = false
    @Volatile private var isHomeVoiceSpeaking = false
    @Volatile private var lastInAppSrDestroyedAtMs = 0L
    @Volatile private var inAppWakeCooldownUntilMs = 0L
    @Volatile private var coldStartAtMs = 0L
    private var nativeSpeechFocusReq: AudioFocusRequest? = null
    private var pendingNativeMicRunnable: Runnable? = null
    @Volatile private var lastInAppPartialText = ""
    @Volatile private var isLongSpeechDictationMode = false
    @Volatile private var longSpeechStartedAtMs = 0L
    private var consecutiveEmptySegments = 0

    private val inAppWakeResumeRunnable = Runnable {
        syncUnifiedWakeWithBubbleService()
    }

    private fun requestNativeSpeechDuckFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (am.mode == AudioManager.MODE_IN_CALL) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setWillPauseWhenDucked(false)
                    .build()
                nativeSpeechFocusReq = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) {}
    }

    private fun abandonNativeSpeechDuckFocus() {
        val req = nativeSpeechFocusReq ?: return
        nativeSpeechFocusReq = null
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private fun pauseUnifiedWakeServiceForAudio() {
        if (BubbleService.isServiceRunning) {
            try {
                startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_PAUSE_WAKE_FOR_APP
                })
            } catch (_: Exception) {}
        }
    }

    private fun syncUnifiedWakeWithBubbleService() {
        if (isFinishing || isDestroyed || !isMainActivityForeground) return
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val wantInApp = prefs.getBoolean("in_app_wake_enabled", prefs.getBoolean("wake_word_enabled", false))
        if (wantInApp && canArmUnifiedHomeWakeNow()) {
            try {
                val i = Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_SYNC_HOME_WAKE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(i)
                } else {
                    startService(i)
                }
            } catch (_: Exception) {}
        } else {
            pauseUnifiedWakeServiceForAudio()
        }
    }

    private fun destroyNativeSpeechRecognizer() {
        val sr = nativeSpeechRecognizer ?: return
        nativeSpeechRecognizer = null
        try { sr.setRecognitionListener(null) } catch (_: Exception) {}
        try { sr.cancel() } catch (_: Exception) {}
        try { sr.destroy() } catch (_: Exception) {}
        lastInAppSrDestroyedAtMs = SystemClock.elapsedRealtime()
        abandonNativeSpeechDuckFocus()
    }

    private fun cancelPendingNativeMicStart() {
        pendingNativeMicRunnable?.let { inAppWakeHandler.removeCallbacks(it) }
        pendingNativeMicRunnable = null
    }

    private fun startNativeMicInternal(requireTrusted: Boolean = false, continuous: Boolean = false) {
        if (isFinishing || isDestroyed) return
        if (requireTrusted && !isTrustedWebOrigin) return
        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        cancelPendingNativeMicStart()
        val sid = ++nativeMicSessionId
        val sherpaReleasedMs = BubbleService.getLastSherpaReleasedAtMs()

        isManualNativeMicActive = true
        isLongSpeechDictationMode = continuous
        if (continuous) {
            longSpeechStartedAtMs = SystemClock.elapsedRealtime()
            consecutiveEmptySegments = 0
        }
        lastInAppPartialText = ""
        destroyNativeSpeechRecognizer()
        stopInAppWakeListener()
        isHomeVoiceSpeaking = false
        voiceHelper?.stop()

        val now = SystemClock.elapsedRealtime()
        val kwsSettle = if (sherpaReleasedMs > 0L) (440L - (now - sherpaReleasedMs)).coerceAtLeast(0L) else 0L
        val srSettle = (240L - (now - lastInAppSrDestroyedAtMs)).coerceAtLeast(0L)
        val waitMs = max(kwsSettle, srSettle).coerceIn(0L, 480L)

        val startTask = Runnable {
            pendingNativeMicRunnable = null
            launchNativeSpeechAttempt(sid, attempt = 0)
        }
        pendingNativeMicRunnable = startTask
        inAppWakeHandler.postDelayed(startTask, waitMs)
    }

    private fun launchNativeSpeechAttempt(sid: Int, attempt: Int) {
        if (isFinishing || isDestroyed || !isManualNativeMicActive || sid != nativeMicSessionId) return
        try {
            destroyNativeSpeechRecognizer()
            if (!SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) {
                isManualNativeMicActive = false
                isLongSpeechDictationMode = false
                webView.evaluateJavascript("window.onNativeSpeechEnd && window.onNativeSpeechEnd('unavailable')", null)
                scheduleUnifiedHomeWakeSync(900L)
                return
            }
            val sr = SpeechRecognizer.createSpeechRecognizer(this@MainActivity)
            nativeSpeechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (sid != nativeMicSessionId) return
                    webView.evaluateJavascript("window.onNativeSpeechReady && window.onNativeSpeechReady()", null)
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    // Never cancel or discard lastInAppPartialText on end-of-speech
                }
                override fun onError(error: Int) {
                    if (sid != nativeMicSessionId || !isManualNativeMicActive) return
                    val rescuedPartial = lastInAppPartialText.trim()
                    if (isLongSpeechDictationMode) {
                        val elapsed = SystemClock.elapsedRealtime() - longSpeechStartedAtMs
                        if (rescuedPartial.isNotEmpty() && (
                                error == SpeechRecognizer.ERROR_NO_MATCH ||
                                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                                error == SpeechRecognizer.ERROR_CLIENT ||
                                error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                                error == SpeechRecognizer.ERROR_AUDIO
                            )
                        ) {
                            lastInAppPartialText = ""
                            consecutiveEmptySegments = 0
                            destroyNativeSpeechRecognizer()
                            val safe = JSONObject.quote(rescuedPartial)
                            webView.evaluateJavascript("window.onNativeSpeechSegment && window.onNativeSpeechSegment($safe)", null)
                            if (elapsed < 120_000L && error != SpeechRecognizer.ERROR_AUDIO) {
                                val contTask = Runnable {
                                    pendingNativeMicRunnable = null
                                    launchNativeSpeechAttempt(sid, attempt = 0)
                                }
                                pendingNativeMicRunnable = contTask
                                inAppWakeHandler.postDelayed(contTask, 200L)
                                return
                            }
                            isLongSpeechDictationMode = false
                            isManualNativeMicActive = false
                            webView.evaluateJavascript("window.onNativeSpeechSegmentDone && window.onNativeSpeechSegmentDone()", null)
                            scheduleUnifiedHomeWakeSync(950L)
                            return
                        }
                        destroyNativeSpeechRecognizer()
                        if (attempt == 0 && (
                                error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                                error == SpeechRecognizer.ERROR_CLIENT ||
                                error == SpeechRecognizer.ERROR_AUDIO
                            )
                        ) {
                            val retryTask = Runnable {
                                pendingNativeMicRunnable = null
                                launchNativeSpeechAttempt(sid, attempt = 1)
                            }
                            pendingNativeMicRunnable = retryTask
                            inAppWakeHandler.postDelayed(retryTask, 240L)
                            return
                        }
                        isLongSpeechDictationMode = false
                        isManualNativeMicActive = false
                        lastInAppPartialText = ""
                        webView.evaluateJavascript("window.onNativeSpeechSegmentDone && window.onNativeSpeechSegmentDone()", null)
                        scheduleUnifiedHomeWakeSync(500L)
                        return
                    }
                    if (rescuedPartial.isNotEmpty() && (
                            error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_AUDIO
                        )
                    ) {
                        lastInAppPartialText = ""
                        isManualNativeMicActive = false
                        destroyNativeSpeechRecognizer()
                        val safe = JSONObject.quote(rescuedPartial)
                        webView.evaluateJavascript("window.onNativeSpeechResult && window.onNativeSpeechResult($safe)", null)
                        scheduleUnifiedHomeWakeSync(950L)
                        return
                    }
                    destroyNativeSpeechRecognizer()
                    if (attempt == 0 && (
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_AUDIO
                        )
                    ) {
                        val retryTask = Runnable {
                            pendingNativeMicRunnable = null
                            launchNativeSpeechAttempt(sid, attempt = 1)
                        }
                        pendingNativeMicRunnable = retryTask
                        inAppWakeHandler.postDelayed(retryTask, 280L)
                        return
                    }
                    lastInAppPartialText = ""
                    isManualNativeMicActive = false
                    if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        HinataBlackBoxLogger.record(this@MainActivity, "INAPP_SPEECH", "MIC_ERR_$error", "Native Speak button mic error")
                    }
                    webView.evaluateJavascript("window.onNativeSpeechEnd && window.onNativeSpeechEnd('error_' + $error)", null)
                    inAppWakeCooldownUntilMs = SystemClock.elapsedRealtime() + 2500L
                    scheduleUnifiedHomeWakeSync(2600L)
                }
                override fun onResults(results: Bundle?) {
                    if (sid != nativeMicSessionId) return
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val txt = list.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                        .ifEmpty { lastInAppPartialText.trim() }
                    lastInAppPartialText = ""
                    destroyNativeSpeechRecognizer()
                    if (isLongSpeechDictationMode) {
                        val elapsed = SystemClock.elapsedRealtime() - longSpeechStartedAtMs
                        if (txt.isNotEmpty()) {
                            consecutiveEmptySegments = 0
                            val safe = JSONObject.quote(txt)
                            webView.evaluateJavascript("window.onNativeSpeechSegment && window.onNativeSpeechSegment($safe)", null)
                            if (isManualNativeMicActive && elapsed < 120_000L) {
                                val nextTask = Runnable {
                                    pendingNativeMicRunnable = null
                                    launchNativeSpeechAttempt(sid, attempt = 0)
                                }
                                pendingNativeMicRunnable = nextTask
                                inAppWakeHandler.postDelayed(nextTask, 160L)
                                return
                            }
                        } else if (isManualNativeMicActive && consecutiveEmptySegments < 1 && elapsed < 120_000L) {
                            consecutiveEmptySegments++
                            val nextTask = Runnable {
                                pendingNativeMicRunnable = null
                                launchNativeSpeechAttempt(sid, attempt = 0)
                            }
                            pendingNativeMicRunnable = nextTask
                            inAppWakeHandler.postDelayed(nextTask, 180L)
                            return
                        }
                        isLongSpeechDictationMode = false
                        isManualNativeMicActive = false
                        webView.evaluateJavascript("window.onNativeSpeechSegmentDone && window.onNativeSpeechSegmentDone()", null)
                        scheduleUnifiedHomeWakeSync(1100L)
                        return
                    }
                    isManualNativeMicActive = false
                    val safe = JSONObject.quote(txt)
                    webView.evaluateJavascript("window.onNativeSpeechResult && window.onNativeSpeechResult($safe)", null)
                    scheduleUnifiedHomeWakeSync(1100L)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    if (sid != nativeMicSessionId || !isManualNativeMicActive) return
                    val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val txt = list.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        lastInAppPartialText = txt
                        val safe = JSONObject.quote(txt)
                        webView.evaluateJavascript("window.onNativeSpeechPartial && window.onNativeSpeechPartial($safe)", null)
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-IN")
                putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf("hi-IN"))
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 12000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4000L)
            }
            requestNativeSpeechDuckFocus()
            sr.startListening(intent)
        } catch (_: Exception) {
            destroyNativeSpeechRecognizer()
            if (attempt == 0 && isManualNativeMicActive && sid == nativeMicSessionId) {
                val retryTask = Runnable {
                    pendingNativeMicRunnable = null
                    launchNativeSpeechAttempt(sid, attempt = 1)
                }
                pendingNativeMicRunnable = retryTask
                inAppWakeHandler.postDelayed(retryTask, 250L)
                return
            }
            isLongSpeechDictationMode = false
            isManualNativeMicActive = false
            webView.evaluateJavascript("window.onNativeSpeechEnd && window.onNativeSpeechEnd('exception')", null)
            scheduleUnifiedHomeWakeSync(600L)
        }
    }

    fun handleUnifiedHomeWakeTriggered(wakeUsed: String) {
        if (isFinishing || isDestroyed || !isMainActivityForeground || !isMainWindowFocused || !hasWindowFocus()) return
        if ((SystemClock.elapsedRealtime() - coldStartAtMs) < 2500L) return
        if (isManualNativeMicActive || isHomeVoiceSpeaking || isBubbleManualCaptureActive || isInAppWakePausedByUi) return
        if (SystemClock.elapsedRealtime() < inAppWakeCooldownUntilMs || HinataVoiceHelper.isWithinPostTtsCooldown(2500L)) return
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val configuredWake = prefs.getString("wake_word_name", "Lucy")?.trim()?.ifEmpty { "Lucy" } ?: "Lucy"
        if (!CommandParser.matchesStrictWakePhrase(wakeUsed.ifBlank { configuredWake }, configuredWake)) return
        val am = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        if (try { am?.isMusicActive == true } catch (_: Exception) { false }) return
        val safeWake = JSONObject.quote(wakeUsed.ifBlank { "Lucy" })
        if (::webView.isInitialized && (isTrustedWebOrigin || isUrlTrustedForBridge(webView.url))) {
            webView.evaluateJavascript("window.onInAppWakeActivated && window.onInAppWakeActivated($safeWake);", null)
        }
        startNativeMicInternal(requireTrusted = false, continuous = false)
    }

    fun pauseInAppMicForBubbleTap() {
        nativeMicSessionId++
        cancelPendingNativeMicStart()
        stopInAppWakeListener()
        lastInAppPartialText = ""
        isLongSpeechDictationMode = false
        isManualNativeMicActive = false
        isHomeVoiceSpeaking = false
        destroyNativeSpeechRecognizer()
    }

    fun resumeInAppMicAfterBubbleTap() {
        if (isMainActivityForeground && !isFinishing && !isDestroyed) {
            scheduleUnifiedHomeWakeSync(420L)
        }
    }

    fun canArmUnifiedHomeWakeNow(): Boolean {
        if (isFinishing || isDestroyed || !isMainActivityForeground || !isAppInForeground || !isMainWindowFocused || !hasWindowFocus()) return false
        if ((SystemClock.elapsedRealtime() - coldStartAtMs) < 2500L) return false
        if (isBubbleManualCaptureActive || isManualNativeMicActive || isInAppWakePausedByUi || isHomeVoiceSpeaking) return false
        if (SystemClock.elapsedRealtime() < inAppWakeCooldownUntilMs || HinataVoiceHelper.isWithinPostTtsCooldown(2500L)) return false
        if (liveCallHelper?.isActive() == true) return false
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("in_app_wake_enabled", prefs.getBoolean("wake_word_enabled", false))) return false
        val pm = try { getSystemService(Context.POWER_SERVICE) as? PowerManager } catch (_: Exception) { null }
        if (pm?.isInteractive == false) return false
        val am = try { getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        if (try { am?.isMusicActive == true } catch (_: Exception) { false }) return false
        val mode = try { am?.mode ?: AudioManager.MODE_NORMAL } catch (_: Exception) { AudioManager.MODE_NORMAL }
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE) {
            return false
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return SpeechRecognizer.isRecognitionAvailable(this)
    }

    private fun scheduleUnifiedHomeWakeSync(delayMs: Long = 400L) {
        inAppWakeHandler.removeCallbacks(inAppWakeResumeRunnable)
        if (isFinishing || isDestroyed || !isMainActivityForeground) return
        inAppWakeHandler.postDelayed(inAppWakeResumeRunnable, delayMs)
    }

    private fun stopInAppWakeListener() {
        inAppWakeHandler.removeCallbacks(inAppWakeResumeRunnable)
        pauseUnifiedWakeServiceForAudio()
    }

    override fun onDestroy() {
        isAppInForeground = false
        isMainActivityForeground = false
        if (activeMainRef?.get() === this) activeMainRef = null
        lastHandoffFromMainAtMs = SystemClock.elapsedRealtime()
        nativeMicSessionId++
        cancelPendingNativeMicStart()
        stopInAppWakeListener()
        cancelOtaWatchdog()
        inAppWakeHandler.removeCallbacksAndMessages(null)
        isManualNativeMicActive = false
        isLongSpeechDictationMode = false
        isHomeVoiceSpeaking = false
        destroyNativeSpeechRecognizer()
        if (isResumedForNotifier) {
            isResumedForNotifier = false
            HinataTaskNotifier.onActivityPaused("MainActivity")
        } else {
            HinataTaskNotifier.isMainForeground = false
        }
        try {
            HinataVoicePrintEngine.onWakeTestListener = null
            HinataVoicePrintEngine.onLiveMicListener = null
            filePathCallback?.onReceiveValue(null)
        } catch (_: Exception) {}
        filePathCallback = null
        try { liveCallHelper?.stop() } catch (_: Exception) {}
        liveCallHelper = null
        voiceHelper?.shutdown()
        voiceHelper = null
        try {
            nativeSpeechRecognizer?.setRecognitionListener(null)
            nativeSpeechRecognizer?.destroy()
        } catch (_: Exception) {}
        nativeSpeechRecognizer = null
        try { memoryDb?.close() } catch (_: Exception) {}
        memoryDb = null
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface("AndroidBridge")
            webView.webChromeClient = null
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTaskNotificationIntent(intent)
        handleSpecialActionIntent(intent)
    }

    private fun launchDocumentReaderPicker() {
        try {
            val docIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "text/plain"))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            docReaderLauncher.launch(docIntent)
        } catch (_: Exception) {
            runOnUiThread {
                val t = JSONObject.quote("PDF / Notes Reader")
                val m = JSONObject.quote("Document picker nahi khul saka.")
                webView.evaluateJavascript("window.onHinataAsyncReply && window.onHinataAsyncReply($t, $m, false, false);", null)
            }
        }
    }

    private fun handleSpecialActionIntent(srcIntent: Intent?) {
        if (srcIntent == null) return
        val examSubj = srcIntent.getStringExtra(ExamCoachReceiver.EXTRA_START_EXAM_SUBJECT)?.trim().orEmpty()
        if (examSubj.isNotEmpty()) {
            srcIntent.removeExtra(ExamCoachReceiver.EXTRA_START_EXAM_SUBJECT)
            pendingExamSubjectFromNotif = examSubj
            if (::webView.isInitialized && webView.progress == 100 && isTrustedWebOrigin) {
                val q = JSONObject.quote(examSubj)
                pendingExamSubjectFromNotif = ""
                webView.post {
                    webView.evaluateJavascript("window.onHinataOpenExamCoach && window.onHinataOpenExamCoach($q);", null)
                }
            }
        }
        if (srcIntent.getBooleanExtra(EXTRA_OPEN_DOC_READER, false)) {
            srcIntent.removeExtra(EXTRA_OPEN_DOC_READER)
            launchDocumentReaderPicker()
        }
        if (srcIntent.getBooleanExtra(EXTRA_REQUEST_IMAGES_PERM, false)) {
            srcIntent.removeExtra(EXTRA_REQUEST_IMAGES_PERM)
            val imgPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (ContextCompat.checkSelfPermission(this, imgPerm) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(imgPerm), 104)
            }
        }
    }

    @Volatile
    private var pendingFinanceBriefForWeb: String = ""

    private fun handleTaskNotificationIntent(srcIntent: Intent?) {
        if (srcIntent?.getBooleanExtra(HinataTaskNotifier.EXTRA_OPEN_FINANCE_BRIEF, false) == true) {
            val briefText = srcIntent.getStringExtra(HinataTaskNotifier.EXTRA_TASK_RESULT)?.trim().orEmpty()
                .ifEmpty { HinataFinanceNewsManager.getLastSavedBrief(this).first }
            srcIntent.removeExtra(HinataTaskNotifier.EXTRA_OPEN_FINANCE_BRIEF)
            srcIntent.removeExtra(HinataTaskNotifier.EXTRA_TASK_RESULT)
            if (briefText.isNotEmpty()) {
                pendingFinanceBriefForWeb = briefText
            }
            return
        }
        val cmd = srcIntent?.getStringExtra(HinataTaskNotifier.EXTRA_TASK_COMMAND)?.trim().orEmpty()
        val res = srcIntent?.getStringExtra(HinataTaskNotifier.EXTRA_TASK_RESULT)?.trim().orEmpty()
        if (cmd.isEmpty() && res.isEmpty()) return
        srcIntent?.removeExtra(HinataTaskNotifier.EXTRA_TASK_COMMAND)
        srcIntent?.removeExtra(HinataTaskNotifier.EXTRA_TASK_RESULT)
        runOnUiThread {
            try {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("✅ Task ho gaya!")
                    .setMessage("Aapne bola tha:\n$cmd\n\nLucy ne kiya:\n$res")
                    .setPositiveButton("OK", null)
                    .setNeutralButton("🔊 Suno") { _, _ ->
                        voiceHelper?.speak("Aapne bola tha $cmd. Result: $res")
                    }
                    .show()
            } catch (_: Exception) {}
        }
    }


    override fun onResume() {
        super.onResume()
        isMainActivityForeground = true
        isAppInForeground = true
        if (voiceHelper?.isSpeaking() != true) {
            isHomeVoiceSpeaking = false
        }
        activeMainRef = java.lang.ref.WeakReference(this)
        HinataTaskNotifier.clearQuietReplyNotification(this)
        if (!isResumedForNotifier) {
            isResumedForNotifier = true
            HinataTaskNotifier.onActivityResumed("MainActivity")
        } else {
            HinataTaskNotifier.isMainForeground = true
        }
        if (BubbleService.isServiceRunning) {
            try {
                startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_SYNC_HOME_WAKE
                })
            } catch (_: Exception) {}
        } else {
            val prefsResume = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            if (prefsResume.getBoolean("bubble_user_enabled", false) && Settings.canDrawOverlays(this)) {
                try {
                    val bi = Intent(this@MainActivity, BubbleService::class.java).apply {
                        action = BubbleService.ACTION_SYNC_HOME_WAKE
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(bi)
                    } else {
                        startService(bi)
                    }
                } catch (_: Exception) {}
            }
        }
        HinataFinanceScheduler.ensureScheduled(this)
        if (::webView.isInitialized && webView.progress == 100 && isUrlTrustedForBridge(webView.url)) {
            flushPendingUnifiedHistoryToWeb(webView)
        }
        if (pendingFinanceBriefForWeb.isNotEmpty() && ::webView.isInitialized && webView.progress == 100 && isUrlTrustedForBridge(webView.url)) {
            webView.post {
                if (!isFinishing && !isDestroyed && pendingFinanceBriefForWeb.isNotEmpty()) {
                    val toDeliver = pendingFinanceBriefForWeb
                    pendingFinanceBriefForWeb = ""
                    val q = JSONObject.quote(toDeliver)
                    webView.evaluateJavascript(
                        "window.onHinataFinanceBrief && window.onHinataFinanceBrief($q, false);",
                        null
                    )
                }
            }
        }
        HinataVoicePrintEngine.onWakeTestListener = {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    webView.evaluateJavascript("window.onWakeTestUpdate && window.onWakeTestUpdate();", null)
                }
            }
        }
        HinataVoicePrintEngine.onLiveMicListener = {
            val lvl = HinataVoicePrintEngine.liveMicLevel
            val heard = JSONObject.quote(HinataVoicePrintEngine.liveHeardText.ifEmpty { HinataVoicePrintEngine.lastHeardPhrase })
            val state = JSONObject.quote(HinataVoicePrintEngine.wakeEngineState)
            val err = JSONObject.quote(HinataVoicePrintEngine.wakeEngineError)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    webView.evaluateJavascript(
                        "window.onLiveMicUpdate && window.onLiveMicUpdate($lvl, $heard, $state, $err);",
                        null
                    )
                }
            }
        }
        if (::webView.isInitialized && isUrlTrustedForBridge(webView.url) && HinataMemoryDb.isCreatorUnlocked(this)) {
            webView.post {
                if (!isFinishing && !isDestroyed) {
                    webView.evaluateJavascript("window.onAntiTheftPermUpdated && window.onAntiTheftPermUpdated();", null)
                }
            }
        }
        HinataAccessibilityService.onAccessibilityDisconnected = {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (::webView.isInitialized && isTrustedWebOrigin) {
                        webView.evaluateJavascript("window.onHinataAccDisconnected && window.onHinataAccDisconnected();", null)
                    }
                    android.widget.Toast.makeText(
                        this@MainActivity,
                        "Lucy Accessibility disconnect hui — Settings mein OFF karke fir ON karein.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        scheduleUnifiedHomeWakeSync(420L)
        if (::webView.isInitialized && isUrlTrustedForBridge(webView.url)) {
            val expectedComp = ComponentName(this, HinataAccessibilityService::class.java)
            val boundByManager = try {
                val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)?.any { info ->
                    val svc = info.resolveInfo?.serviceInfo
                    svc != null && ComponentName(svc.packageName, svc.name) == expectedComp
                } == true
            } catch (_: Exception) { false }
            val instanceAlive = HinataAccessibilityService.instance != null && HinataAccessibilityService.isServiceBound()
            val settingsEnabled = boundByManager || HinataAccessibilityService.isAccessibilitySettingsEnabled(this)
            val rebindNeeded = settingsEnabled && !instanceAlive
            webView.post {
                if (!isFinishing && !isDestroyed) {
                    if (rebindNeeded) {
                        webView.evaluateJavascript("window.onHinataAccDisconnected && window.onHinataAccDisconnected();", null)
                    } else if (instanceAlive) {
                        webView.evaluateJavascript("window.onHinataAccConnected && window.onHinataAccConnected();", null)
                    }
                }
            }
        }
    }

    @Volatile
    private var pendingBgLocationRequest = false

    private fun flushPendingUnifiedHistoryToWeb(targetView: WebView?) {
        val v = targetView ?: return
        if (isFinishing || isDestroyed || !isTrustedWebOrigin) return
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val rawHist = prefs.getString("pending_unified_history_v1", "")?.trim().orEmpty()
        if (rawHist.isEmpty() || rawHist == "[]") return
        prefs.edit().remove("pending_unified_history_v1").apply()
        val quoted = JSONObject.quote(CommandParser.normalizeDigitsToEnglish(rawHist))
        v.post {
            if (!isFinishing && !isDestroyed && isTrustedWebOrigin) {
                v.evaluateJavascript("window.onHinataUnifiedHistoryBatch && window.onHinataUnifiedHistoryBatch($quoted);", null)
            }
        }
    }

    private fun openAppPermissionDetails() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 106) {
            val fgGranted = HinataAntiTheftGuardian.hasFineLocationPermission(this) ||
                HinataAntiTheftGuardian.hasCoarseLocationPermission(this)
            if (fgGranted && pendingBgLocationRequest && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !HinataAntiTheftGuardian.hasBackgroundLocationPermission(this)
            ) {
                pendingBgLocationRequest = false
                try {
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                        107
                    )
                } catch (_: Exception) {}
            } else {
                pendingBgLocationRequest = false
            }
        }
        if ((requestCode == 106 || requestCode == 107) && ::webView.isInitialized && isUrlTrustedForBridge(webView.url)) {
            webView.post {
                if (!isFinishing && !isDestroyed) {
                    webView.evaluateJavascript("window.onAntiTheftPermUpdated && window.onAntiTheftPermUpdated();", null)
                }
            }
        }
    }

    private fun stopInAppTtsImmediately() {
        val wasSpeaking = voiceHelper?.isSpeaking() == true
        try { voiceHelper?.stop() } catch (_: Exception) {}
        if (wasSpeaking) {
            inAppWakeCooldownUntilMs = SystemClock.elapsedRealtime() + 2500L
        }
        try {
            if (::webView.isInitialized && !isDestroyed && isUrlTrustedForBridge(webView.url)) {
                webView.evaluateJavascript("window.onHinataHostPause && window.onHinataHostPause();", null)
            }
        } catch (_: Exception) {}
    }

    override fun onPause() {
        isMainActivityForeground = false
        isAppInForeground = false
        isMainWindowFocused = false
        isHomeVoiceSpeaking = false
        HinataAccessibilityService.onAccessibilityDisconnected = null
        stopInAppTtsImmediately()
        if (isResumedForNotifier) {
            isResumedForNotifier = false
            HinataTaskNotifier.onActivityPaused("MainActivity")
        } else {
            HinataTaskNotifier.isMainForeground = false
        }
        nativeMicSessionId++
        cancelPendingNativeMicStart()
        inAppWakeHandler.removeCallbacks(inAppWakeResumeRunnable)
        lastInAppPartialText = ""
        isManualNativeMicActive = false
        isHomeVoiceSpeaking = false
        destroyNativeSpeechRecognizer()
        isBubbleManualCaptureActive = false
        lastHandoffFromMainAtMs = SystemClock.elapsedRealtime()
        HinataVoicePrintEngine.onWakeTestListener = null
        HinataVoicePrintEngine.onLiveMicListener = null
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val bubbleUserOn = prefs.getBoolean("bubble_user_enabled", false)
        if (BubbleService.isServiceRunning) {
            try {
                startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = if (bubbleUserOn && prefs.getBoolean("wake_word_enabled", false)) {
                        BubbleService.ACTION_RESUME_WAKE_AFTER_APP
                    } else {
                        BubbleService.ACTION_PAUSE_WAKE_FOR_APP
                    }
                })
            } catch (_: Exception) {}
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        isMainWindowFocused = hasFocus
        if (hasFocus) {
            try {
                ClipboardVault.captureFromSystemClipboard(this, packageName)
            } catch (_: Exception) {}
            scheduleUnifiedHomeWakeSync(420L)
        } else {
            stopInAppWakeListener()
        }
    }

    override fun onStop() {
        isMainActivityForeground = false
        isAppInForeground = false
        isMainWindowFocused = false
        stopInAppTtsImmediately()
        val prefsStop = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val bubbleUserStopOn = prefsStop.getBoolean("bubble_user_enabled", false)
        if (BubbleService.isServiceRunning) {
            try {
                startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = if (bubbleUserStopOn && prefsStop.getBoolean("wake_word_enabled", false)) {
                        BubbleService.ACTION_RESUME_WAKE_AFTER_APP
                    } else {
                        BubbleService.ACTION_PAUSE_WAKE_FOR_APP
                    }
                })
            } catch (_: Exception) {}
        }
        super.onStop()
    }

}
