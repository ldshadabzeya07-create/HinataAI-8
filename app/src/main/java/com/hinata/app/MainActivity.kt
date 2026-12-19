package com.hinata.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.media.AudioManager
import android.os.Bundle
import android.os.Environment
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
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
    private val liveUpdateUrl = "https://shadabzeya6-lab.github.io/HinataAI-8/"
    private val localAssetUrl = "file:///android_asset/index.html"
    @Volatile
    private var isTrustedWebOrigin: Boolean = true

    private fun isUrlTrustedForBridge(url: String?): Boolean {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return false
        return u.startsWith(localAssetUrl) || u.startsWith(liveUpdateUrl)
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
        fun startNativeMic(): Boolean {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                }
                return false
            }
            runOnUiThread {
                try {
                    voiceHelper?.stop()
                    nativeSpeechRecognizer?.destroy()
                    if (!SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) {
                        webView.evaluateJavascript("window.onNativeSpeechEnd && window.onNativeSpeechEnd('unavailable')", null)
                        return@runOnUiThread
                    }
                    nativeSpeechRecognizer = SpeechRecognizer.createSpeechRecognizer(this@MainActivity)
                    nativeSpeechRecognizer?.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            webView.evaluateJavascript("window.onNativeSpeechReady && window.onNativeSpeechReady()", null)
                        }
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onError(error: Int) {
                            webView.evaluateJavascript("window.onNativeSpeechEnd && window.onNativeSpeechEnd('error_' + $error)", null)
                        }
                        override fun onResults(results: Bundle?) {
                            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val txt = list?.firstOrNull()?.trim().orEmpty()
                            val safe = JSONObject.quote(txt)
                            webView.evaluateJavascript("window.onNativeSpeechResult && window.onNativeSpeechResult($safe)", null)
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val txt = list?.firstOrNull()?.trim().orEmpty()
                            if (txt.isNotEmpty()) {
                                val safe = JSONObject.quote(txt)
                                webView.evaluateJavascript("window.onNativeSpeechPartial && window.onNativeSpeechPartial($safe)", null)
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 8000L)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 15000L)
                    }
                    nativeSpeechRecognizer?.startListening(intent)
                } catch (_: Exception) {
                    webView.evaluateJavascript("window.onNativeSpeechEnd && window.onNativeSpeechEnd('exception')", null)
                }
            }
            return true
        }

        @JavascriptInterface
        fun stopNativeMic() {
            runOnUiThread {
                try { nativeSpeechRecognizer?.stopListening() } catch (_: Exception) {}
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
                try { voiceHelper?.stop() } catch (_: Exception) {}
                try { nativeSpeechRecognizer?.stopListening() } catch (_: Exception) {}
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
        fun startBubbleService() {
            if (!requireTrusted()) return
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("floating_bubble_enabled", true).apply()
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
                .edit().putBoolean("floating_bubble_enabled", false).apply()
            runOnUiThread {
                if (BubbleService.isServiceRunning && isWakeWordEnabled()) {
                    try {
                        startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                            action = BubbleService.ACTION_SET_BUBBLE_VISIBLE
                            putExtra("visible", false)
                        })
                    } catch (_: Exception) {}
                } else {
                    stopService(Intent(this@MainActivity, BubbleService::class.java))
                }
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
            if (screenTxt.isEmpty()) {
                return "Screen par padhne layak text nahi mila — pehle koi page ya app kholein."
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
                is ParsedCommand.FocusModeRoutine -> {
                    val outcome = HinataRoutines.runFocusModeRoutine(
                        context = this@MainActivity,
                        timerSeconds = parsed.timerSeconds,
                        inGame = false
                    )
                    outcome.speakText
                }
                is ParsedCommand.GoodNightRoutine -> {
                    val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Manifest.permission.READ_MEDIA_AUDIO
                    } else {
                        Manifest.permission.READ_EXTERNAL_STORAGE
                    }
                    if (ContextCompat.checkSelfPermission(this@MainActivity, audioPerm) != PackageManager.PERMISSION_GRANTED) {
                        runOnUiThread {
                            ActivityCompat.requestPermissions(this@MainActivity, arrayOf(audioPerm), 103)
                        }
                    }
                    HinataRoutines.runGoodNightRoutineAsync(
                        context = this@MainActivity,
                        memoryDb = memoryDb,
                        alarmHour = parsed.alarmHour,
                        alarmMinute = parsed.alarmMinute,
                        sleepMinutes = parsed.sleepMinutes,
                        inGame = false,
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
                if (!prefs.contains("floating_bubble_enabled")) {
                    prefs.edit().putBoolean("floating_bubble_enabled", false).apply()
                }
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
            val clean = name.trim().ifEmpty { "Hinata" }.take(28)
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
            return clean
        }

        @JavascriptInterface
        fun getWakeWordName(): String {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getString("wake_word_name", "Hinata")?.trim()?.ifEmpty { "Hinata" } ?: "Hinata"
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
                "Namaste! LD Sir abhi busy hain, thodi der mein call karenge. — Hinata AI"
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
            voiceHelper?.speak(text)
        }

        @JavascriptInterface
        fun stopSpeaking() {
            voiceHelper?.stop()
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
            return try {
                val safeName = fileName.replace(SAFE_FILENAME_RX, "_").ifBlank { "hinata_file.pdf" }
                val req = DownloadManager.Request(Uri.parse(url)).apply {
                    setTitle(safeName)
                    setDescription("Downloading via Hinata AI")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName)
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(req)
                true
            } catch (_: Exception) {
                false
            }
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
                n.contains("google pay") || n.contains("gpay") || n.contains("गूगल पे") -> "com.google.android.apps.nbu.paisa.user"
                n.contains("phonepe") || n.contains("फोनपे") -> "com.phonepe.app"
                n.contains("paytm") || n.contains("पेटीएम") -> "net.one97.paytm"
                n.contains("play store") -> "com.android.vending"
                else -> null
            }
            if (mapped != null && packageManager.getLaunchIntentForPackage(mapped) != null) {
                return mapped
            }
            // Fallback: scan all installed launchable apps by label or package name
            return try {
                val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = packageManager.queryIntentActivities(mainIntent, 0)
                val clean = n.replace(NON_ALNUM_RX, "")
                val hit = resolved.firstOrNull { ri ->
                    val label = ri.loadLabel(packageManager).toString().lowercase().replace(NON_ALNUM_RX, "")
                    val pkgName = ri.activityInfo.packageName.lowercase()
                    clean.isNotEmpty() && (label.contains(clean) || clean.contains(label) || pkgName.contains(clean))
                }
                hit?.activityInfo?.packageName
            } catch (_: Exception) {
                mapped
            }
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
            val pkg = resolvePackageForName(n)
            if (pkg == null) {
                return AppLauncher.openDynamicApp(this@MainActivity, n).ok
            }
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
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        memoryDb = HinataMemoryDb(this).also { it.runMaintenanceHygiene() }
        voiceHelper = HinataVoiceHelper(this) { statusMsg ->
            val safe = org.json.JSONObject.quote(statusMsg)
            webView.evaluateJavascript("if (window.onHinataVoiceStatus) window.onHinataVoiceStatus($safe);", null)
        }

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
        HinataFinanceScheduler.ensureScheduled(this)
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
                    view.stopLoading()
                    view.loadUrl(localAssetUrl)
                    return
                }
                super.onPageStarted(view, url, favicon)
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
                val brief = pendingFinanceBriefForWeb
                if (brief.isNotEmpty() && isUrlTrustedForBridge(url)) {
                    pendingFinanceBriefForWeb = ""
                    val q = JSONObject.quote(brief)
                    view?.evaluateJavascript("window.onHinataFinanceBrief && window.onHinataFinanceBrief($q, false);", null)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && view?.url != localAssetUrl) {
                    view?.loadUrl(localAssetUrl)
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
                webView.evaluateJavascript("(function(){ return window.handleAndroidBack ? window.handleAndroidBack() : false; })()") { res ->
                    if (res != "true") {
                        if (webView.canGoBack()) webView.goBack() else finish()
                    }
                }
            }
        })

        webView.loadUrl(if (liveUpdateUrl.isNotBlank()) liveUpdateUrl else localAssetUrl)
        webView.post { handleSpecialActionIntent(intent) }
    }

    override fun onDestroy() {
        isAppInForeground = false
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
                    .setTitle("✅ Sir, yeh kaam ho gaya!")
                    .setMessage("Aapne bola tha:\n$cmd\n\nHinata ne kiya:\n$res")
                    .setPositiveButton("OK", null)
                    .setNeutralButton("🔊 Suno") { _, _ ->
                        voiceHelper?.speak("Ji Sir! Aapne bola tha $cmd. Result: $res")
                    }
                    .show()
            } catch (_: Exception) {}
        }
    }


    override fun onResume() {
        super.onResume()
        isAppInForeground = true
        HinataFinanceScheduler.ensureScheduled(this)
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
        if (!isResumedForNotifier) {
            isResumedForNotifier = true
            HinataTaskNotifier.onActivityResumed("MainActivity")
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
        if (BubbleService.isServiceRunning) {
            try {
                startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_PAUSE_WAKE_FOR_APP
                })
            } catch (_: Exception) {}
        }
    }

    override fun onPause() {
        isAppInForeground = false
        HinataVoicePrintEngine.onWakeTestListener = null
        HinataVoicePrintEngine.onLiveMicListener = null
        if (isResumedForNotifier) {
            isResumedForNotifier = false
            HinataTaskNotifier.onActivityPaused("MainActivity")
        }
        if (BubbleService.isServiceRunning &&
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE).getBoolean("wake_word_enabled", false)
        ) {
            try {
                startService(Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_RESUME_WAKE_AFTER_APP
                })
            } catch (_: Exception) {}
        }
        super.onPause()
    }

}
