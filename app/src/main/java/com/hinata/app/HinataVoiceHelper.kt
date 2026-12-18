package com.hinata.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Base64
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HinataVoiceHelper(
    private val context: Context,
    private val onStatus: ((String) -> Unit)? = null
) : TextToSpeech.OnInitListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionCounter = AtomicInteger(0)
    private var mediaPlayer: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedLiveTtsModels: List<String>? = null

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val cacheDir: File by lazy {
        File(context.cacheDir, "tts_cache").apply { mkdirs() }
    }

    init {
        val googleTts = "com.google.android.tts"
        val hasGoogleTts = try {
            context.packageManager.getPackageInfo(googleTts, 0)
            true
        } catch (_: Exception) {
            false
        }
        tts = if (hasGoogleTts) {
            TextToSpeech(context.applicationContext, this, googleTts)
        } else {
            TextToSpeech(context.applicationContext, this)
        }
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ttsReady = false
            return
        }
        try {
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            val res = tts?.setLanguage(Locale("hi", "IN"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale("en", "IN"))
            }
            selectBestFemaleVoice()
            tts?.setSpeechRate(0.98f)
            tts?.setPitch(1.02f)
            ttsReady = true
        } catch (_: Exception) {
            ttsReady = false
        }
    }

    private fun selectBestFemaleVoice() {
        val voices = try { tts?.voices } catch (_: Exception) { null } ?: return
        val ranked = voices
            .filter { v ->
                val lang = v.locale.language.lowercase(Locale.ROOT)
                lang == "hi" || (lang == "en" && v.locale.country.equals("IN", true))
            }
            .sortedByDescending { v ->
                var score = 0
                val name = v.name.lowercase(Locale.ROOT)
                val lang = v.locale.language.lowercase(Locale.ROOT)
                if (lang == "hi") score += 250
                if (v.locale.country.equals("IN", true)) score += 40
                val isFemale = name.contains("hia") || name.contains("hie") ||
                    name.contains("ena") || name.contains("enc") ||
                    name.contains("female") || name.contains("woman")
                val isMale = name.contains("hib") || name.contains("hic") ||
                    name.contains("hid") || name.contains("enb") || name.contains("male")
                if (isFemale) score += 300
                if (isMale && !isFemale) score -= 500
                if (name.contains("hia") || name.contains("hie")) score += 120
                if (v.quality >= Voice.QUALITY_VERY_HIGH) score += 100
                else if (v.quality >= Voice.QUALITY_HIGH) score += 60
                score
            }
        ranked.firstOrNull()?.let { best ->
            try { tts?.voice = best } catch (_: Exception) {}
        }
    }

    fun getAvailableVoicesJson(): String = "[]"

    fun setCustomVoiceConfig(voiceName: String, pitch: Float, rate: Float) {
        // Locked to best female voice.
    }

    fun setGeminiVoice(voiceName: String) {
        // Locked to Aoede.
    }

    private fun reportStatus(msg: String) {
        mainHandler.post { onStatus?.invoke(msg) }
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
                    playAudioFile(cachedFile, sid, "Speaking...", spokenText)
                }
                return@launch
            }

            // Tier 1: Gemini Aoede Studio Voice (skips instantly on 429/401/403)
            if (geminiKey.isNotEmpty()) {
                reportStatus("Loading Aoede voice...")
                val geminiOk = tryPlayGeminiTts(geminiKey, "Aoede", spokenText, cacheKey, sid)
                if (geminiOk || sessionCounter.get() != sid) return@launch
            }

            // Tier 2: Free Online Google Hindi MP3 (no API key, no Edge 403 DRM)
            reportStatus("Loading Hindi voice...")
            val gOk = tryPlayGoogleFreeTts(spokenText, cacheKey, sid)
            if (gOk || sessionCounter.get() != sid) return@launch

            // Tier 3: Guaranteed On-Device Google Hindi Female Voice (ZERO 403/429, never silent!)
            if (sessionCounter.get() == sid) {
                speakViaAndroidTts(spokenText, sid)
            }
        }
    }

    private fun speakViaAndroidTts(text: String, sid: Int) {
        if (!ttsReady) return
        mainHandler.post {
            if (sessionCounter.get() != sid) return@post
            try {
                mediaPlayer?.stop()
                mediaPlayer?.release()
                mediaPlayer = null
                selectBestFemaleVoice()
                tts?.setSpeechRate(0.98f)
                tts?.setPitch(1.02f)
                tts?.speak(text.take(3500), TextToSpeech.QUEUE_FLUSH, null, "hinata_$sid")
                reportStatus("Speaking...")
            } catch (_: Exception) {}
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
                                put("text", "Speak naturally, warmly, and clearly like a real friendly Indian woman talking in Hindi. Pronounce हिनाता as Hi-naa-taa (never Hinta). Say: $text")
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
                        playAudioFile(outFile, sid, "Speaking (Aoede)...", text)
                    }
                    return true
                } catch (_: Exception) {
                    break
                }
            }
        }
        return false
    }

    private fun tryPlayGoogleFreeTts(text: String, cacheKey: String, sid: Int): Boolean {
        return try {
            val chunks = splitForGoogleTts(text, 170)
            if (chunks.isEmpty()) return false
            val combined = ByteArrayOutputStream()
            for (chunk in chunks) {
                if (sessionCounter.get() != sid) return true
                val encoded = URLEncoder.encode(chunk, "UTF-8")
                val url = "https://translate.googleapis.com/translate_tts?ie=UTF-8&client=tw-ob&tl=hi&q=$encoded"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                    .get()
                    .build()
                val bytes = httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.bytes()
                } ?: return false
                if (bytes.isEmpty()) return false
                combined.write(bytes)
            }
            val mp3Bytes = combined.toByteArray()
            if (mp3Bytes.size < 100) return false
            trimCache()
            val outFile = File(cacheDir, "$cacheKey.mp3").also { f ->
                FileOutputStream(f).use { it.write(mp3Bytes) }
            }
            if (sessionCounter.get() == sid) {
                playAudioFile(outFile, sid, "Speaking...", text)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun splitForGoogleTts(text: String, maxLen: Int): List<String> {
        val out = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.length > maxLen) {
            var cut = remaining.lastIndexOf(' ', maxLen)
            if (cut <= 0) cut = maxLen
            out.add(remaining.substring(0, cut).trim())
            remaining = remaining.substring(cut).trim()
        }
        if (remaining.isNotEmpty()) out.add(remaining)
        return out
    }

    private fun playAudioFile(file: File, sid: Int, label: String, fallbackText: String = "") {
        mainHandler.post {
            if (sessionCounter.get() != sid) return@post
            try {
                tts?.stop()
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
                    setOnErrorListener { mp, _, _ ->
                        try { mp.release() } catch (_: Exception) {}
                        if (mediaPlayer === mp) mediaPlayer = null
                        if (fallbackText.isNotEmpty() && sessionCounter.get() == sid) {
                            speakViaAndroidTts(fallbackText, sid)
                        }
                        true
                    }
                    prepare()
                    start()
                    reportStatus(label)
                }
            } catch (_: Exception) {
                if (fallbackText.isNotEmpty() && sessionCounter.get() == sid) {
                    speakViaAndroidTts(fallbackText, sid)
                }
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
            try { tts?.stop() } catch (_: Exception) {}
            try {
                mediaPlayer?.stop()
                mediaPlayer?.release()
                mediaPlayer = null
            } catch (_: Exception) {}
        }
    }

    fun isSpeaking(): Boolean {
        val mp = try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }
        val tt = try { tts?.isSpeaking == true } catch (_: Exception) { false }
        return mp || tt
    }

    fun shutdown() {
        stop()
        try { tts?.shutdown() } catch (_: Exception) {}
        try { scope.cancel() } catch (_: Exception) {}
    }

    private fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("```products-json[\\s\\S]*?```", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("\\bHinata\\b", RegexOption.IGNORE_CASE), "हिनाता")
            .replace(Regex("\\bLD\\s*Sir\\b", RegexOption.IGNORE_CASE), "एल डी सर")
            .replace(Regex("\\bAI\\b"), "ए आई")
            .replace(Regex("\\bPDF\\b", RegexOption.IGNORE_CASE), "पी डी एफ")
            .replace(Regex("\\bMCQ\\b", RegexOption.IGNORE_CASE), "एम सी क्यू")
            .replace(Regex("\\bYouTube\\b", RegexOption.IGNORE_CASE), "यूट्यूब")
            .replace(Regex("\\bAmazon\\b", RegexOption.IGNORE_CASE), "अमेज़न")
            .replace(Regex("\\bFlipkart\\b", RegexOption.IGNORE_CASE), "फ्लिपकार्ट")
            .replace(Regex("[*_#`~•|<>\\[\\](){}]+"), " ")
            .replace(Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF]+"), " ")
            .replace(Regex("[:;\\n]+"), ". ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
