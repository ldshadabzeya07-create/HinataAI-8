package com.hinata.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HinataVoiceHelper(
    private val context: Context,
    private val onStatus: ((String) -> Unit)? = null
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionCounter = AtomicInteger(0)
    private var mediaPlayer: MediaPlayer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedLiveTtsModels: List<String>? = null

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private val cacheDir: File by lazy {
        File(context.cacheDir, "tts_cache").apply { mkdirs() }
    }

    fun getAvailableVoicesJson(): String = "[]"

    fun setCustomVoiceConfig(voiceName: String, pitch: Float, rate: Float) {
        // Locked to neural soft female voices (Aoede / SwaraNeural).
    }

    fun setGeminiVoice(voiceName: String) {
        // Locked to soft female voice.
    }

    private fun reportStatus(msg: String, toast: Boolean = false) {
        mainHandler.post {
            onStatus?.invoke(msg)
            if (toast) Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun speak(rawText: String) {
        val clean = sanitizeForSpeech(rawText)
        if (clean.isEmpty()) return

        val prefs = context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val geminiKey = prefs.getString("gemini_api_key", "")?.trim() ?: ""
        val sid = sessionCounter.incrementAndGet()
        val spokenText = clean.take(900)

        scope.launch {
            val cacheKey = "hinata_${spokenText.hashCode()}"
            val cachedFile = findCachedAudio(cacheKey)
            if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 100) {
                if (sessionCounter.get() == sid) {
                    playAudioFile(cachedFile, sid, "Speaking...")
                }
                return@launch
            }

            // 1. Try Gemini Aoede first if API key is present
            if (geminiKey.isNotEmpty()) {
                reportStatus("Loading Aoede voice...")
                val geminiOk = tryPlayGeminiTts(geminiKey, "Aoede", spokenText, cacheKey, sid)
                if (geminiOk || sessionCounter.get() != sid) return@launch
            }

            // 2. Automatic 100% Free Unlimited Cloud Neural Female Voice (hi-IN-SwaraNeural)
            reportStatus("Loading Swara Neural voice...")
            val edgeErr = tryPlayEdgeNeuralTts(spokenText, cacheKey, sid)
            if (edgeErr != null && sessionCounter.get() == sid) {
                reportStatus("Voice Error: $edgeErr", toast = true)
            }
        }
    }

    private fun findCachedAudio(cacheKey: String): File? {
        for (ext in listOf("wav", "mp3", "ogg")) {
            val f = File(cacheDir, "$cacheKey.$ext")
            if (f.exists() && f.length() > 100) return f
        }
        return null
    }

    private fun trimCache() {
        try {
            val files = cacheDir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
            if (files.size > 20) {
                files.drop(20).forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    private fun discoverLiveTtsModels(apiKey: String): List<String> {
        cachedLiveTtsModels?.let { if (it.isNotEmpty()) return it }
        return try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
                .get()
                .build()
            val respStr = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body?.string()
            } ?: return emptyList()
            val arr = JSONObject(respStr).optJSONArray("models") ?: return emptyList()
            val found = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val name = m.optString("name", "").removePrefix("models/")
                val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                if (name.contains("tts", ignoreCase = true) && methods.contains("generateContent")) {
                    found.add(name)
                }
            }
            val sorted = found.sortedByDescending {
                when {
                    it.contains("3.8-flash-tts") -> 100
                    it.contains("3.8-flash-lite-tts") -> 90
                    it.contains("3.1-flash-tts") -> 80
                    it.contains("flash") -> 50
                    else -> 10
                }
            }
            if (sorted.isNotEmpty()) cachedLiveTtsModels = sorted
            sorted
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun tryPlayGeminiTts(
        apiKey: String,
        voiceName: String,
        text: String,
        cacheKey: String,
        sid: Int
    ): Boolean {
        val discovered = discoverLiveTtsModels(apiKey)
        val fallbackList = listOf(
            "gemini-3.8-flash-tts",
            "gemini-3.8-flash-lite-tts",
            "gemini-3.1-flash-tts-preview",
            "gemini-2.5-flash-preview-tts"
        )
        val ttsModels = (discovered + fallbackList).distinct()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()

        for (modelId in ttsModels) {
            if (sessionCounter.get() != sid) return true
            for (includeTemp in listOf(true, false)) {
                if (sessionCounter.get() != sid) return true
                try {
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$apiKey"
                    val bodyJson = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().apply {
                                put("text", "Read clearly and steadily in your normal gentle female voice: $text")
                            }))
                        }))
                        put("generationConfig", JSONObject().apply {
                            put("responseModalities", JSONArray().put("AUDIO"))
                            if (includeTemp) put("temperature", 1.0)
                            put("speechConfig", JSONObject().apply {
                                put("voiceConfig", JSONObject().apply {
                                    put("prebuiltVoiceConfig", JSONObject().apply {
                                        put("voiceName", voiceName)
                                    })
                                })
                            })
                        })
                    }.toString()

                    val request = Request.Builder()
                        .url(url)
                        .post(bodyJson.toRequestBody(jsonMedia))
                        .build()

                    var code = 0
                    val respStr = httpClient.newCall(request).execute().use { resp ->
                        code = resp.code
                        if (!resp.isSuccessful) return@use null
                        resp.body?.string()
                    }

                    if (respStr == null) {
                        if (code == 429 || code == 401 || code == 403) return false
                        if (code == 400 && includeTemp) continue
                        break
                    }

                    if (sessionCounter.get() != sid) return true

                    val json = JSONObject(respStr)
                    val candidates = json.optJSONArray("candidates") ?: continue
                    if (candidates.length() == 0) continue
                    val parts = candidates.getJSONObject(0)
                        .optJSONObject("content")
                        ?.optJSONArray("parts") ?: continue

                    var inlineData: JSONObject? = null
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        val idata = p.optJSONObject("inlineData")
                        if (idata != null && idata.optString("data", "").isNotBlank()) {
                            inlineData = idata
                            break
                        }
                    }
                    if (inlineData == null) break

                    val b64 = inlineData.optString("data", "")
                    val mime = inlineData.optString("mimeType", "").lowercase(Locale.ROOT)
                    val rawBytes = Base64.decode(b64, Base64.DEFAULT)
                    if (rawBytes.isEmpty()) break

                    trimCache()

                    val outFile: File = when {
                        mime.contains("mp3") || mime.contains("mpeg") -> {
                            File(cacheDir, "$cacheKey.mp3").also { f ->
                                FileOutputStream(f).use { it.write(rawBytes) }
                            }
                        }
                        mime.contains("ogg") || mime.contains("opus") -> {
                            File(cacheDir, "$cacheKey.ogg").also { f ->
                                FileOutputStream(f).use { it.write(rawBytes) }
                            }
                        }
                        mime.contains("wav") -> {
                            File(cacheDir, "$cacheKey.wav").also { f ->
                                FileOutputStream(f).use { it.write(rawBytes) }
                            }
                        }
                        else -> {
                            val rateMatch = Regex("rate=(\\d+)").find(mime)
                            val sampleRate = rateMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 24000
                            File(cacheDir, "$cacheKey.wav").also { f ->
                                writeWavFile(f, rawBytes, sampleRate = sampleRate, channels = 1, bitsPerSample = 16)
                            }
                        }
                    }

                    if (sessionCounter.get() == sid) {
                        playAudioFile(outFile, sid, "Speaking (Aoede)...")
                    }
                    return true
                } catch (_: Exception) {
                    break
                }
            }
        }
        return false
    }

    private fun generateSecMsGec(): String {
        val unixSeconds = System.currentTimeMillis() / 1000L
        var ticks = unixSeconds + 11644473600L
        ticks -= (ticks % 300L)
        ticks *= 10_000_000L
        val strToHash = "${ticks}6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        val digest = MessageDigest.getInstance("SHA-256").digest(strToHash.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02X".format(it) }
    }

    private fun tryPlayEdgeNeuralTts(text: String, cacheKey: String, sid: Int): String? {
        return try {
            val connId = UUID.randomUUID().toString().replace("-", "")
            val gec = generateSecMsGec()
            val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
                "?TrustedClientToken=6A5AA1D4EAFF4E9FB37E23D68491D6F4" +
                "&Sec-MS-GEC=$gec&Sec-MS-GEC-Version=1-130.0.2849.68&ConnectionId=$connId"

            val request = Request.Builder()
                .url(url)
                .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0")
                .build()

            val audioStream = ByteArrayOutputStream()
            val latch = CountDownLatch(1)
            var wsError: String? = null

            val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val timestamp = sdf.format(Date())
            val escapedText = text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")

            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val configMsg = "X-Timestamp:$timestamp\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n" +
                        """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                    webSocket.send(configMsg)

                    val ssmlMsg = "X-RequestId:$connId\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:$timestamp\r\nPath:ssml\r\n\r\n" +
                        "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='hi-IN'>" +
                        "<voice name='hi-IN-SwaraNeural'><prosody pitch='+2Hz' rate='-4%'>$escapedText</prosody></voice></speak>"
                    webSocket.send(ssmlMsg)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("Path:turn.end")) {
                        webSocket.close(1000, "done")
                        latch.countDown()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val raw = bytes.toByteArray()
                    if (raw.size > 2) {
                        val headerLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                        val offset = 2 + headerLen
                        if (offset < raw.size) {
                            audioStream.write(raw, offset, raw.size - offset)
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    wsError = response?.code?.let { "Edge HTTP $it" } ?: (t.message?.take(35) ?: "Network error")
                    latch.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    latch.countDown()
                }
            }

            val ws = httpClient.newWebSocket(request, listener)
            latch.await(12, TimeUnit.SECONDS)
            try { ws.cancel() } catch (_: Exception) {}

            if (sessionCounter.get() != sid) return null
            val mp3Bytes = audioStream.toByteArray()
            if (mp3Bytes.size < 100) {
                return wsError ?: "Internet check karein"
            }

            trimCache()
            val outFile = File(cacheDir, "$cacheKey.mp3").also { f ->
                FileOutputStream(f).use { it.write(mp3Bytes) }
            }
            playAudioFile(outFile, sid, "Speaking (Swara Neural)...")
            null
        } catch (e: Exception) {
            e.message?.take(35) ?: "Voice error"
        }
    }

    private fun playAudioFile(file: File, sid: Int, label: String) {
        mainHandler.post {
            if (sessionCounter.get() != sid) return@post
            try {
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    setVolume(1.0f, 1.0f)
                    setOnCompletionListener { mp ->
                        try { mp.release() } catch (_: Exception) {}
                        if (mediaPlayer === mp) mediaPlayer = null
                    }
                    setOnErrorListener { mp, what, extra ->
                        reportStatus("Voice Player Error ($what/$extra)", toast = true)
                        try { mp.release() } catch (_: Exception) {}
                        if (mediaPlayer === mp) mediaPlayer = null
                        true
                    }
                    prepare()
                    start()
                    reportStatus(label)
                }
            } catch (e: Exception) {
                reportStatus("Voice Play Error: ${e.message?.take(35)}", toast = true)
            }
        }
    }

    private fun writeWavFile(file: File, pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + pcm.size)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(bitsPerSample.toShort())
            put("data".toByteArray())
            putInt(pcm.size)
        }.array()

        val totalSamples = pcm.size / 2
        val fadeSamples = minOf(288, totalSamples / 4)
        if (fadeSamples > 0) {
            val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until fadeSamples) {
                val factor = i.toFloat() / fadeSamples
                val sStart = (buf.getShort(i * 2) * factor).toInt().toShort()
                buf.putShort(i * 2, sStart)
                val endIdx = totalSamples - 1 - i
                val sEnd = (buf.getShort(endIdx * 2) * factor).toInt().toShort()
                buf.putShort(endIdx * 2, sEnd)
            }
        }

        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(pcm)
        }
    }

    fun stop() {
        sessionCounter.incrementAndGet()
        mainHandler.post {
            try {
                mediaPlayer?.stop()
                mediaPlayer?.release()
                mediaPlayer = null
            } catch (_: Exception) {}
        }
    }

    fun isSpeaking(): Boolean {
        return try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }
    }

    fun shutdown() {
        stop()
        try { scope.cancel() } catch (_: Exception) {}
    }

    private fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("[*_#`~•|<>\\[\\](){}]+"), " ")
            .replace(Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF]+"), " ")
            .replace(Regex("[:;\\n]+"), ". ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
