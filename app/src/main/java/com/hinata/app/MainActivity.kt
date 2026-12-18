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
import org.json.JSONObject
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import androidx.activity.result.contract.ActivityResultContracts
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var isAppInForeground: Boolean = false
    }

    private lateinit var webView: WebView
    private var voiceHelper: HinataVoiceHelper? = null
    private var liveCallHelper: HinataLiveCallHelper? = null
    private var nativeSpeechRecognizer: SpeechRecognizer? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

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
    private val liveUpdateUrl = "https://shadabzeya6-lab.github.io/HinataAI-8/"
    private val localAssetUrl = "file:///android_asset/index.html"

    inner class HinataBridge {
        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = HinataAccessibilityService.instance != null

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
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
            runOnUiThread {
                val intent = Intent(this@MainActivity, BubbleService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            }
        }

        @JavascriptInterface
        fun stopBubbleService() {
            runOnUiThread {
                stopService(Intent(this@MainActivity, BubbleService::class.java))
            }
        }

        @JavascriptInterface
        fun setOwnerMode(enabled: Boolean) {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("owner_mode", enabled)
                .apply()
        }

        @JavascriptInterface
        fun playLocalMusic(query: String, sleepMinutes: Int): String {
            val (_, msg) = HinataMusicPlayer.playLocalMusic(this@MainActivity, query, sleepMinutes)
            return msg
        }

        @JavascriptInterface
        fun stopLocalMusic(): String {
            return HinataMusicPlayer.stopMusic()
        }

        @JavascriptInterface
        fun setWakeWordEnabled(enabled: Boolean) {
            getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("wake_word_enabled", enabled).apply()
            try {
                val i = Intent(this@MainActivity, BubbleService::class.java).apply {
                    action = BubbleService.ACTION_TOGGLE_WAKE_WORD
                    putExtra("enabled", enabled)
                }
                startService(i)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun isWakeWordEnabled(): Boolean {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("wake_word_enabled", true)
        }

        @JavascriptInterface
        fun isOwnerMode(): Boolean {
            return getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                .getBoolean("owner_mode", false)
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
            val req = listOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.RECEIVE_SMS
            )
            return req.all {
                ContextCompat.checkSelfPermission(this@MainActivity, it) == PackageManager.PERMISSION_GRANTED
            }
        }

        @JavascriptInterface
        fun requestCallPermissions() {
            val req = arrayOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.RECEIVE_SMS
            )
            runOnUiThread {
                ActivityCompat.requestPermissions(this@MainActivity, req, 102)
            }
        }

        @JavascriptInterface
        fun saveApiKey(key: String) {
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
                val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "hinata_file.pdf" }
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
                val clean = n.replace(Regex("[^a-z0-9]+"), "")
                val hit = resolved.firstOrNull { ri ->
                    val label = ri.loadLabel(packageManager).toString().lowercase().replace(Regex("[^a-z0-9]+"), "")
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
            return try {
                runOnUiThread {
                    if (pkg != null) {
                        val launch = packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(launch)
                        }
                    }
                }
                pkg != null
            } catch (_: Exception) {
                false
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(HinataBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    if (url.startsWith("https://shadabzeya6-lab.github.io/HinataAI-8")) {
                        return false
                    }
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                return false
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
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "application/pdf", "text/*"))
                    }
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Photo ya PDF chunein"))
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
    }

    override fun onDestroy() {
        super.onDestroy()
        try { liveCallHelper?.stop() } catch (_: Exception) {}
        voiceHelper?.shutdown()
        try { nativeSpeechRecognizer?.destroy() } catch (_: Exception) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTaskNotificationIntent(intent)
    }

    private fun handleTaskNotificationIntent(srcIntent: Intent?) {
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
    }

    override fun onPause() {
        isAppInForeground = false
        super.onPause()
    }

}
