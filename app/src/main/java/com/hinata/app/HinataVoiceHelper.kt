package com.hinata.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class HinataVoiceHelper(private val context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    @Volatile
    private var ready = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionCounter = AtomicInteger(0)
    private var mediaPlayer: MediaPlayer? = null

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
            ready = false
            return
        }
        try {
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (_: Exception) {}

        val hiLocale = Locale("hi", "IN")
        val res = tts?.setLanguage(hiLocale)
        ready = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
        if (!ready) {
            tts?.setLanguage(Locale("en", "IN"))
            ready = true
        }

        applySavedVoiceSettings()
    }

    private fun applySavedVoiceSettings() {
        selectBestFemaleVoice()
        tts?.setSpeechRate(0.94f)
        tts?.setPitch(1.06f)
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

    fun getAvailableVoicesJson(): String {
        val arr = JSONArray()
        val voices = try { tts?.voices } catch (_: Exception) { null } ?: return "[]"
        voices
            .filter { v ->
                val lang = v.locale.language.lowercase(Locale.ROOT)
                lang == "hi" || (lang == "en" && v.locale.country.equals("IN", true))
            }
            .sortedBy { it.name }
            .forEach { v ->
                val name = v.name
                val lower = name.lowercase(Locale.ROOT)
                val tag = when {
                    lower.contains("hia") -> "Hindi Female 1 (hia)"
                    lower.contains("hie") -> "Hindi Female 2 (hie)"
                    lower.contains("hib") || lower.contains("hic") || lower.contains("hid") -> "Hindi Voice ($name)"
                    lower.contains("ena") || lower.contains("enc") -> "Indian English Female"
                    else -> "${v.locale.displayLanguage} (${name.take(18)})"
                }
                val netLabel = if (v.isNetworkConnectionRequired) "Online" else "Offline"
                arr.put(JSONObject().apply {
                    put("name", name)
                    put("label", "$tag • $netLabel")
                })
            }
        return arr.toString()
    }

    fun setCustomVoiceConfig(voiceName: String, pitch: Float, rate: Float) {
        context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("tts_voice_name", voiceName.trim())
            .putFloat("tts_pitch", pitch.coerceIn(0.75f, 1.45f))
            .putFloat("tts_rate", rate.coerceIn(0.70f, 1.35f))
            .apply()
        mainHandler.post { applySavedVoiceSettings() }
    }

    fun setGeminiVoice(voiceName: String) {
        context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("gemini_tts_voice", voiceName.trim())
            .apply()
    }

    fun speak(rawText: String) {
        val clean = sanitizeForSpeech(rawText)
        if (clean.isEmpty()) return

        val prefs = context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val geminiKey = prefs.getString("gemini_api_key", "")?.trim() ?: ""
        val geminiVoice = prefs.getString("gemini_tts_voice", "Aoede")?.trim().orEmpty().ifEmpty { "Aoede" }

        val sid = sessionCounter.incrementAndGet()
        if (geminiKey.isNotEmpty() && geminiVoice != "OFFLINE_ONLY") {
            thread {
                val ok = tryPlayGeminiTts(geminiKey, geminiVoice, clean.take(900), sid)
                if (!ok && sessionCounter.get() == sid) {
                    speakViaAndroidTts(clean, sid)
                }
            }
            return
        }

        speakViaAndroidTts(clean, sid)
    }

    private fun tryPlayGeminiTts(apiKey: String, voiceName: String, text: String, sid: Int): Boolean {
        val ttsModels = listOf(
            "gemini-3.8-flash-tts",
            "gemini-3.8-flash-lite-tts",
            "gemini-3.1-flash-tts-preview",
            "gemini-2.5-flash-preview-tts",
            "gemini-2.5-flash-tts"
        )
        for (modelId in ttsModels) {
            if (sessionCounter.get() != sid) return true
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 8000
                    readTimeout = 20000
                    doOutput = true
                }
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", "Read smoothly and warmly in one consistent soft Indian female voice: $text")
                        }))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("responseModalities", JSONArray().put("AUDIO"))
                        put("temperature", 1.0)
                        put("speechConfig", JSONObject().apply {
                            put("voiceConfig", JSONObject().apply {
                                put("prebuiltVoiceConfig", JSONObject().apply {
                                    put("voiceName", voiceName)
                                })
                            })
                        })
                    })
                }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                if (conn.responseCode !in 200..299) {
                    try { conn.disconnect() } catch (_: Exception) {}
                    continue
                }

                val resp = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(resp)
                val parts = json.getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                var inlineData: JSONObject? = null
                for (i in 0 until parts.length()) {
                    val p = parts.getJSONObject(i)
                    val idata = p.optJSONObject("inlineData")
                    if (idata != null && idata.optString("data", "").isNotBlank()) {
                        inlineData = idata
                        break
                    }
                }
                if (inlineData == null) continue

                val b64 = inlineData.optString("data", "")
                val mime = inlineData.optString("mimeType", "").lowercase(Locale.ROOT)
                val rawBytes = Base64.decode(b64, Base64.DEFAULT)
                if (rawBytes.isEmpty()) continue

                // Clean up older temp audio files
                try {
                    context.cacheDir.listFiles()?.filter { it.name.startsWith("hinata_tts_") }?.forEach { it.delete() }
                } catch (_: Exception) {}

                val tmp: File = when {
                    mime.contains("mp3") || mime.contains("mpeg") -> {
                        File(context.cacheDir, "hinata_tts_${sid}.mp3").also { f ->
                            FileOutputStream(f).use { it.write(rawBytes) }
                        }
                    }
                    mime.contains("ogg") || mime.contains("opus") -> {
                        File(context.cacheDir, "hinata_tts_${sid}.ogg").also { f ->
                            FileOutputStream(f).use { it.write(rawBytes) }
                        }
                    }
                    mime.contains("wav") -> {
                        File(context.cacheDir, "hinata_tts_${sid}.wav").also { f ->
                            FileOutputStream(f).use { it.write(rawBytes) }
                        }
                    }
                    else -> {
                        val rateMatch = Regex("rate=(\\d+)").find(mime)
                        val sampleRate = rateMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 24000
                        File(context.cacheDir, "hinata_tts_${sid}.wav").also { f ->
                            writeWavFile(f, rawBytes, sampleRate = sampleRate, channels = 1, bitsPerSample = 16)
                        }
                    }
                }

                if (sessionCounter.get() != sid) return true

                mainHandler.post {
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
                            setDataSource(tmp.absolutePath)
                            setVolume(1.0f, 1.0f)
                            setOnCompletionListener { mp ->
                                try { mp.release() } catch (_: Exception) {}
                                if (mediaPlayer === mp) mediaPlayer = null
                            }
                            prepare()
                            start()
                        }
                    } catch (_: Exception) {}
                }
                return true
            } catch (_: Exception) {
                continue
            }
        }
        return false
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
        // Apply 12ms soft fade-in and fade-out to eliminate any click/pop/kich-kich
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

    private fun speakViaAndroidTts(clean: String, sid: Int) {
        if (!ready) return
        val chunks = splitIntoChunks(clean, maxLen = 3500)
        if (chunks.isEmpty()) return

        mainHandler.post {
            try {
                mediaPlayer?.stop()
                mediaPlayer?.release()
                mediaPlayer = null
                applySavedVoiceSettings()
                chunks.forEachIndexed { idx, chunk ->
                    val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                    tts?.speak(chunk, mode, null, "hinata_${sid}_$idx")
                }
            } catch (_: Exception) {}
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
        try { tts?.stop() } catch (_: Exception) {}
    }

    fun isSpeaking(): Boolean {
        val mpPlaying = try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }
        val ttsPlaying = try { tts?.isSpeaking == true } catch (_: Exception) { false }
        return mpPlaying || ttsPlaying
    }

    fun shutdown() {
        stop()
        try { tts?.shutdown() } catch (_: Exception) {}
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

    private fun splitIntoChunks(text: String, maxLen: Int): List<String> {
        val sentences = text.split(Regex("(?<=[।.!?])\\s+"))
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (s in sentences) {
            val trimmed = s.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.length > maxLen) {
                if (cur.isNotEmpty()) {
                    out.add(cur.toString().trim())
                    cur.clear()
                }
                var start = 0
                while (start < trimmed.length) {
                    val end = minOf(start + maxLen, trimmed.length)
                    out.add(trimmed.substring(start, end).trim())
                    start = end
                }
            } else if (cur.length + trimmed.length + 1 > maxLen) {
                if (cur.isNotEmpty()) {
                    out.add(cur.toString().trim())
                    cur.clear()
                }
                cur.append(trimmed)
            } else {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(trimmed)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString().trim())
        return out
    }
}
