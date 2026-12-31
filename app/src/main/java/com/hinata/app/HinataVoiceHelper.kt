package com.hinata.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hinata v24.0 Continuous Studio Voice Engine.
 * Supports long 8-10 minute spoken responses (up to 6,500 chars) via sentence-boundary chunking
 * + background pre-fetching so Google Aoede (or optional ElevenLabs) plays smoothly without cutting off.
 */
class HinataVoiceHelper(
    private val context: Context,
    private val onStatus: ((String) -> Unit)? = null,
    private val onSpeakingFinished: (() -> Unit)? = null,
    private val onWordProgress: ((wordIndex: Int, totalWords: Int, wordText: String, isDone: Boolean) -> Unit)? = null
) : TextToSpeech.OnInitListener {

    companion object {
        private const val PREFS_NAME = "hinata_prefs"
        private const val KEY_VOICE_MODE = "voice_mode"
        private const val KEY_TTS_PITCH = "tts_pitch"
        private const val KEY_TTS_RATE = "tts_rate"
        private const val DEFAULT_PITCH = 1.05f
        private const val DEFAULT_RATE = 1.00f
        private val ALLOWED_FEMALE_GEMINI_VOICES = setOf("Aoede", "Kore")
        private val MALE_VOICE_WORD_RX = Regex("(^|[^a-z])(male|man)($|[^a-z])")

        private fun isMaleVoiceName(rawName: String): Boolean {
            val low = rawName.trim().lowercase(Locale.ROOT)
            if (low.isEmpty()) return false
            return low.contains("hid") ||
                low.contains("hic") ||
                low.contains("hib") ||
                low.contains("end") ||
                low.contains("ene") ||
                low.contains("enb") ||
                low.contains("cfd") ||
                MALE_VOICE_WORD_RX.containsMatchIn(low)
        }
        private const val MODEL_429_COOLDOWN_MS = 15_000L
        private const val TTS_DISCOVERY_CACHE_MS = 24L * 3600L * 1000L
        private val ROMAN_HINGLISH_RX = Regex(
            "\\b(kya|hai|hain|karo|kar|batao|waise|paani|pi|theek|thik|acha|achha|nahi|haan|hoon|ho|mera|meri|mere|aaj|abhi|aur|bahut|thoda|kaam|bhai|yaar|samjho|chalo|sunao|padho|rupaye|baje|kaisa|kaise|raha|rahi|rahe|tum|aap|main|mein|bilkul|zaroor|phir|fir|wala|wali|wale|samne|saamne|mausam|garmi|thandi|barish)\\b",
            RegexOption.IGNORE_CASE
        )
        private val unavailableTtsModels = ConcurrentHashMap.newKeySet<String>()
        private val model429CooldownUntil = ConcurrentHashMap<String, Long>()
        private val GEMINI_TTS_PRIMARY_MODELS = listOf(
            "gemini-3.8-flash-lite-tts",
            "gemini-2.5-flash-preview-tts"
        )
        private val ttsTurnToggle = AtomicInteger(0)
        @Volatile
        private var sharedLiveTtsModels: List<String>? = null
        private fun isModel429CoolingDown(modelId: String): Boolean {
            val until = model429CooldownUntil[modelId] ?: return false
            return System.currentTimeMillis() < until
        }

        private fun markModel429Cooldown(context: Context, modelId: String, httpCode: Int) {
            val until = System.currentTimeMillis() + MODEL_429_COOLDOWN_MS
            model429CooldownUntil[modelId] = until
            HinataBlackBoxLogger.record(
                context,
                "TTS_VOICE",
                "HTTP_$httpCode",
                "$modelId TTS rate-limited; 15s per-model cooldown (failing over)"
            )
            HinataAutoAuditEngine.logIssue(
                context = context,
                category = "VOICE",
                source = "AUTO_SYSTEM",
                detail = "HTTP_$httpCode on $modelId TTS (per-model 15s cooldown)"
            )
        }

        @Volatile
        private var sharedTtsDiscoveryAttemptedAtMs: Long = 0L
        @Volatile
        private var globalLastTtsEndAtMs: Long = 0L
        @Volatile
        private var globalLastTtsCancelledAtMs: Long = 0L

        fun markTtsEndedNow() {
            globalLastTtsEndAtMs = SystemClock.elapsedRealtime()
        }

        fun markTtsCancelledNow() {
            val now = SystemClock.elapsedRealtime()
            globalLastTtsEndAtMs = now
            globalLastTtsCancelledAtMs = now
        }

        fun isWithinPostTtsCooldown(cooldownMs: Long = 350L): Boolean {
            val now = SystemClock.elapsedRealtime()
            return (now - globalLastTtsEndAtMs) in 0L until cooldownMs ||
                (now - globalLastTtsCancelledAtMs) in 0L until cooldownMs
        }

        fun isStrictLucyWakeCandidate(rawTranscript: String, wakeName: String = "Lucy"): Boolean {
            val cleaned = rawTranscript.trim()
            if (cleaned.isEmpty()) return false
            val targetCore = wakeName.trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("^(?:hey|hi|ok|okay|hello|सुनो|हे|ओके)\\s+"), "")
                .trim()
                .ifEmpty { "lucy" }
            val isDefaultLucy = targetCore == "lucy" || targetCore == "लूसी"
            val rx = if (isDefaultLucy) {
                Regex("(?:^|[\\s,.:!?'\"\\-])(?:lucy|लूसी)(?:$|[\\s,.:!?'\"\\-])", RegexOption.IGNORE_CASE)
            } else {
                val escaped = Regex.escape(targetCore)
                Regex("(?:^|[\\s,.:!?'\"\\-])(?:$escaped)(?:$|[\\s,.:!?'\"\\-])", RegexOption.IGNORE_CASE)
            }
            return rx.containsMatchIn(cleaned)
        }

        private val SENTENCE_SPLIT_RX = Regex("(?<=[।.?!])\\s+")
        private val SAMPLE_RATE_RX = Regex("rate=(\\d+)")
        private val SANITIZE_PRODUCTS_RX = Regex("```products-json[\\s\\S]*?```", RegexOption.IGNORE_CASE)
        private val SANITIZE_MEM_TAG_RX = Regex("\\[\\[MEM:[\\s\\S]*?\\]\\]", RegexOption.IGNORE_CASE)
        private val SANITIZE_MD_LINK_RX = Regex("\\[([^\\]]+)\\]\\((https?://[^)]+)\\)")
        private val SANITIZE_SOURCE_TAG_RX = Regex("\\((?:source|src)\\s*:\\s*([^)\\n]+)\\)", RegexOption.IGNORE_CASE)
        private val SANITIZE_NEWS_META_RX = Regex("\\((?:India|Global)\\s*•\\s*([^•)\\n]+)(?:•[^)]*)?\\)", RegexOption.IGNORE_CASE)
        private val SANITIZE_PERCENT_RX = Regex("(\\d+(?:\\.\\d+)?)%")
        private val SANITIZE_RUPEE_RX = Regex("₹\\s*(\\d[\\d,]*(?:\\.\\d+)?)")
        private val SANITIZE_URL_RX = Regex("https?://\\S+")
        private val SANITIZE_HINATA_RX = Regex("\\bHinata\\b", RegexOption.IGNORE_CASE)
        private val SANITIZE_LD_RX = Regex("\\bLD\\s*Sir\\b", RegexOption.IGNORE_CASE)
        private val SANITIZE_AI_RX = Regex("\\bAI\\b")
        private val SANITIZE_PDF_RX = Regex("\\bPDF\\b", RegexOption.IGNORE_CASE)
        private val SANITIZE_MCQ_RX = Regex("\\bMCQ\\b", RegexOption.IGNORE_CASE)
        private val SANITIZE_YT_RX = Regex("\\bYouTube\\b", RegexOption.IGNORE_CASE)
        private val SANITIZE_AMZ_RX = Regex("\\bAmazon\\b", RegexOption.IGNORE_CASE)
        private val SANITIZE_FK_RX = Regex("\\bFlipkart\\b", RegexOption.IGNORE_CASE)
        private val SANITIZE_AMP_RX = Regex("\\s*&\\s*")
        private val SANITIZE_SYM_RX = Regex("[*_#`~•|<>\\[\\](){}]+")
        private val SANITIZE_EMOJI_RX = Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF]+")
        private val SANITIZE_COLON_RX = Regex("[:;\\n]+")
        private val SANITIZE_SPACE_RX = Regex("\\s+")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionCounter = AtomicInteger(0)
    private val activePlaybackSid = AtomicInteger(0)
    private var mediaPlayer: MediaPlayer? = null
    private var speechFocusReq: AudioFocusRequest? = null
    private var tts: TextToSpeech? = null
    private var cachedHindiFemaleVoice: Voice? = null
    private var cachedEnInFemaleVoice: Voice? = null
    @Volatile
    private var ttsReady = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ttsRequestMutex = Mutex()

    @Volatile
    private var currentAndroidTtsText: String = ""
    @Volatile
    private var currentAndroidTtsSid: Int = 0
    @Volatile
    private var currentAndroidTtsRangeSeenSid: Int = 0
    @Volatile
    private var currentAndroidTtsBaseWordOffset: Int = 0
    @Volatile
    private var currentAndroidTtsTotalWords: Int = 0
    @Volatile
    private var currentAndroidTtsWordStarts: List<Int> = emptyList()
    @Volatile
    private var currentAndroidTtsWordTokens: List<String> = emptyList()
    private val activeWordRunnables = mutableListOf<Runnable>()
    private var activeMediaSyncRunnable: Runnable? = null

    private fun cancelWordGlowTimers() {
        activeMediaSyncRunnable?.let { mainHandler.removeCallbacks(it) }
        activeMediaSyncRunnable = null
        for (r in activeWordRunnables) {
            mainHandler.removeCallbacks(r)
        }
        activeWordRunnables.clear()
    }

    private fun emitWordProgress(wordIndex: Int, totalWords: Int, wordText: String, isDone: Boolean) {
        val cb = onWordProgress ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cb.invoke(wordIndex, totalWords, wordText, isDone)
        } else {
            mainHandler.post { cb.invoke(wordIndex, totalWords, wordText, isDone) }
        }
    }

    private fun extractWordSpans(src: String): List<Triple<Int, Int, String>> {
        val list = mutableListOf<Triple<Int, Int, String>>()
        val rx = Regex("\\S+")
        for (m in rx.findAll(src)) {
            list.add(Triple(m.range.first, m.range.last + 1, m.value))
        }
        return list
    }

    private fun notifyPlaybackFinishedIfCurrent(sid: Int) {
        if (sid <= 0) return
        if (activePlaybackSid.compareAndSet(sid, 0)) {
            markTtsEndedNow()
            cancelWordGlowTimers()
            emitWordProgress(-1, 0, "", true)
            val cb = onSpeakingFinished ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cb.invoke()
            } else {
                mainHandler.post { cb.invoke() }
            }
        }
    }

    private fun containsDevanagari(text: String): Boolean = text.any { it in '\u0900'..'\u097F' }

    private fun shouldUseHindiTtsVoice(text: String): Boolean {
        return containsDevanagari(text) || ROMAN_HINGLISH_RX.containsMatchIn(text)
    }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(22, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun isDeviceOnline(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val nw = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(nw) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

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
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    val uid = utteranceId?.removePrefix("hinata_")?.toIntOrNull() ?: 0
                    if (uid <= 0 || uid != activePlaybackSid.get() || uid != currentAndroidTtsSid) return
                    val tokens = currentAndroidTtsWordTokens
                    val total = currentAndroidTtsTotalWords.coerceAtLeast(tokens.size)
                    if (tokens.isNotEmpty()) {
                        emitWordProgress(currentAndroidTtsBaseWordOffset, total, tokens[0], false)
                    }
                    // Fallback word progression ONLY if this device TTS engine omits onRangeStart after 550ms
                    val fallbackStarter = Runnable {
                        if (activePlaybackSid.get() == uid && currentAndroidTtsSid == uid && currentAndroidTtsRangeSeenSid != uid) {
                            val estDurMs = (tokens.sumOf { it.length.coerceAtLeast(3) } * 85L + tokens.size * 155L).coerceAtLeast(900L)
                            scheduleChunkWordTimers(currentAndroidTtsText, currentAndroidTtsBaseWordOffset, total, estDurMs, uid)
                        }
                    }
                    activeWordRunnables.add(fallbackStarter)
                    mainHandler.postDelayed(fallbackStarter, 550L)
                }
                override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                    val uid = utteranceId?.removePrefix("hinata_")?.toIntOrNull() ?: 0
                    if (uid <= 0 || uid != activePlaybackSid.get() || uid != currentAndroidTtsSid) return
                    currentAndroidTtsRangeSeenSid = uid
                    cancelWordGlowTimers()
                    val starts = currentAndroidTtsWordStarts
                    val tokens = currentAndroidTtsWordTokens
                    if (starts.isEmpty() || tokens.isEmpty()) return
                    var idx = starts.binarySearch(start)
                    if (idx < 0) idx = (-idx - 2).coerceIn(0, tokens.lastIndex)
                    val tok = tokens[idx]
                    val globalIdx = currentAndroidTtsBaseWordOffset + idx
                    val total = currentAndroidTtsTotalWords.coerceAtLeast(tokens.size)
                    emitWordProgress(globalIdx, total, tok, false)
                }
                override fun onDone(utteranceId: String?) {
                    val uid = utteranceId?.removePrefix("hinata_")?.toIntOrNull() ?: 0
                    mainHandler.post {
                        abandonSpeechAudioFocus()
                        notifyPlaybackFinishedIfCurrent(uid)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val uid = utteranceId?.removePrefix("hinata_")?.toIntOrNull() ?: 0
                    mainHandler.post {
                        abandonSpeechAudioFocus()
                        notifyPlaybackFinishedIfCurrent(uid)
                    }
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    val uid = utteranceId?.removePrefix("hinata_")?.toIntOrNull() ?: 0
                    mainHandler.post {
                        abandonSpeechAudioFocus()
                        notifyPlaybackFinishedIfCurrent(uid)
                    }
                }
                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    val uid = utteranceId?.removePrefix("hinata_")?.toIntOrNull() ?: 0
                    mainHandler.post {
                        abandonSpeechAudioFocus()
                        if (!interrupted) notifyPlaybackFinishedIfCurrent(uid)
                    }
                }
            })
            val res = tts?.setLanguage(Locale("hi", "IN"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale("en", "IN"))
            }
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedPitch = prefs.getFloat(KEY_TTS_PITCH, DEFAULT_PITCH).coerceIn(1.00f, 1.12f)
            val savedRate = prefs.getFloat(KEY_TTS_RATE, DEFAULT_RATE).coerceIn(0.95f, 1.05f)
            selectBestFemaleVoice()
            tts?.setSpeechRate(savedRate)
            tts?.setPitch(savedPitch)
            ttsReady = true
        } catch (_: Exception) {
            ttsReady = false
        }
    }

    private fun selectBestFemaleVoice(preferEnglishIndia: Boolean = false) {
        val targetLang = if (preferEnglishIndia) Locale("en", "IN") else Locale("hi", "IN")
        try {
            val langRes = tts?.setLanguage(targetLang)
            if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(if (preferEnglishIndia) Locale("hi", "IN") else Locale("en", "IN"))
            }
        } catch (_: Exception) {}

        val cached = if (preferEnglishIndia) cachedEnInFemaleVoice else cachedHindiFemaleVoice
        cached?.let { locked ->
            if (!isMaleVoiceName(locked.name)) {
                try { tts?.voice = locked } catch (_: Exception) {}
                return
            }
            if (preferEnglishIndia) cachedEnInFemaleVoice = null else cachedHindiFemaleVoice = null
        }
        val voices = try { tts?.voices } catch (_: Exception) { null } ?: return
        val nonMale = voices.filterNot { isMaleVoiceName(it.name) }
        val indianFemalePool = nonMale.filter { v ->
            val lang = v.locale.language.lowercase(Locale.ROOT)
            lang == "hi" || (lang == "en" && v.locale.country.equals("IN", true))
        }
        val searchPool = if (indianFemalePool.isNotEmpty()) {
            indianFemalePool
        } else {
            nonMale.filter { v ->
                val name = v.name.lowercase(Locale.ROOT)
                val lang = v.locale.language.lowercase(Locale.ROOT)
                (lang == "hi" || lang == "en") &&
                    (name.contains("female") || name.contains("woman") ||
                        name.contains("hia") || name.contains("hie") || name.contains("cfn") ||
                        name.contains("ena") || name.contains("enc") || name.contains("ahp"))
            }
        }
        val ranked = searchPool.sortedByDescending { v ->
            var score = 0
            val name = v.name.lowercase(Locale.ROOT)
            val lang = v.locale.language.lowercase(Locale.ROOT)
            if (preferEnglishIndia) {
                if (lang == "en" && v.locale.country.equals("IN", true)) score += 320
                else if (lang == "en") score += 160
                else if (lang == "hi") score += 120
                when {
                    name.contains("en-in-x-ena") || name.contains("ena") -> score += 600
                    name.contains("en-in-x-enc") || name.contains("enc") -> score += 560
                    name.contains("en-in-x-ahp") || name.contains("ahp") -> score += 520
                    name.contains("hi-in-x-hia") || name.contains("hia") -> score += 440
                    name.contains("hi-in-x-hie") || name.contains("hie") -> score += 410
                    name.contains("hi-in-x-cfn") || name.contains("cfn") -> score += 380
                }
            } else {
                if (lang == "hi") score += 280
                if (v.locale.country.equals("IN", true)) score += 70
                when {
                    name.contains("hi-in-x-hia") || name.contains("hia") -> score += 600
                    name.contains("hi-in-x-hie") || name.contains("hie") -> score += 560
                    name.contains("hi-in-x-cfn") || name.contains("cfn") -> score += 520
                    name.contains("en-in-x-ena") || name.contains("ena") -> score += 460
                    name.contains("en-in-x-enc") || name.contains("enc") -> score += 430
                    name.contains("en-in-x-ahp") || name.contains("ahp") -> score += 400
                }
            }
            val hasFemaleCue = name.contains("female") || name.contains("woman") ||
                name.contains("swara") || name.contains("heera") ||
                name.contains("sangeeta") || name.contains("neerja") || name.contains("lekha")
            if (hasFemaleCue) score += 350
            if (v.isNetworkConnectionRequired || name.contains("network") || name.contains("neural") || name.contains("wavenet")) score += 140
            if (v.quality >= Voice.QUALITY_VERY_HIGH) score += 100
            else if (v.quality >= Voice.QUALITY_HIGH) score += 60
            score
        }
        ranked.firstOrNull()?.let { best ->
            if (preferEnglishIndia) cachedEnInFemaleVoice = best else cachedHindiFemaleVoice = best
            try { tts?.voice = best } catch (_: Exception) {}
        }
    }

    fun getAvailableVoicesJson(): String = "[]"

    private fun resolveLockedCloudVoice(rawMode: String): String {
        val m = rawMode.trim().lowercase(Locale.ROOT)
        return when {
            m == "kore" -> "Kore"
            else -> "Aoede"
        }
    }

    fun setCustomVoiceConfig(voiceName: String, pitch: Float, rate: Float) {
        val cleanMode = when (voiceName.trim().lowercase(Locale.ROOT)) {
            "device" -> "device"
            "kore" -> "kore"
            else -> "aoede"
        }
        val safePitch = pitch.coerceIn(1.00f, 1.12f)
        val safeRate = rate.coerceIn(0.95f, 1.05f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VOICE_MODE, cleanMode)
            .putFloat(KEY_TTS_PITCH, safePitch)
            .putFloat(KEY_TTS_RATE, safeRate)
            .apply()
        mainHandler.post {
            try {
                selectBestFemaleVoice()
                tts?.setSpeechRate(safeRate)
                tts?.setPitch(safePitch)
            } catch (_: Exception) {}
        }
    }

    fun setGeminiVoice(voiceName: String) {
        val cleanMode = when (voiceName.trim().lowercase(Locale.ROOT)) {
            "device" -> "device"
            "kore" -> "kore"
            else -> "aoede"
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VOICE_MODE, cleanMode)
            .apply()
    }

    private fun reportStatus(msg: String) {
        mainHandler.post { onStatus?.invoke(msg) }
    }

    fun speak(rawText: String) {
        val clean = sanitizeForSpeech(CommandParser.normalizeDigitsToEnglish(rawText))
        if (clean.isEmpty()) {
            mainHandler.post { onSpeakingFinished?.invoke() }
            return
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val voiceMode = prefs.getString(KEY_VOICE_MODE, "aoede")?.trim()?.lowercase().orEmpty()
        val geminiKey = prefs.getString("gemini_api_key", "")?.replace(Regex("[\\s'\"]+"), "")?.trim() ?: ""
        val elevenKey = prefs.getString("elevenlabs_api_key", "")?.trim() ?: ""
        val elevenVoiceId = prefs.getString("elevenlabs_voice_id", "21m00Tcm4TlvDq8ikWAM")?.trim()
            .orEmpty().ifEmpty { "21m00Tcm4TlvDq8ikWAM" }

        val sid = sessionCounter.incrementAndGet()
        activePlaybackSid.set(sid)
        mainHandler.post { cancelWordGlowTimers() }
        // Supports long 8-10 minute explanations without cutting off!
        val fullText = clean.take(6500)
        val totalAllWords = extractWordSpans(fullText).size.coerceAtLeast(1)
        if (voiceMode == "device" || (geminiKey.isEmpty() && elevenKey.isEmpty()) || !isDeviceOnline()) {
            speakViaAndroidTts(fullText, sid, 0, totalAllWords)
            return
        }
        val chunks = splitIntoFastStartSpeechChunks(fullText)
        if (chunks.isEmpty()) {
            notifyPlaybackFinishedIfCurrent(sid)
            return
        }
        val chunkWordOffsets = IntArray(chunks.size)
        var runningWords = 0
        for (i in chunks.indices) {
            chunkWordOffsets[i] = runningWords
            runningWords += extractWordSpans(chunks[i]).size
        }
        val computedTotalWords = runningWords.coerceAtLeast(totalAllWords)

        val deferredChunks = ConcurrentHashMap<Int, CompletableDeferred<File?>>()
        for (i in chunks.indices) {
            deferredChunks[i] = CompletableDeferred()
        }

        // Round-robin starting TTS model (gemini-3.8-flash-lite-tts <-> gemini-2.5-flash-preview-tts)
        // across consecutive turns, and pre-fetch Chunk 2 in parallel on the alternate model.
        val turnIdx = ttsTurnToggle.getAndIncrement() and 1
        val modelA = GEMINI_TTS_PRIMARY_MODELS[turnIdx]
        val modelB = GEMINI_TTS_PRIMARY_MODELS[1 - turnIdx]
        val chunk1Failed = AtomicBoolean(false)

        if (chunks.size > 1 && geminiKey.isNotEmpty() && elevenKey.isEmpty()) {
            scope.launch {
                for (idx in 1 until chunks.size) {
                    if (sessionCounter.get() != sid || chunk1Failed.get()) {
                        deferredChunks[idx]?.complete(null)
                        continue
                    }
                    val prefModel = if (idx % 2 == 1) modelB else modelA
                    val f = synthesizeChunkToFile(
                        chunkText = chunks[idx],
                        geminiKey = geminiKey,
                        elevenKey = elevenKey,
                        elevenVoiceId = elevenVoiceId,
                        sid = sid,
                        preferredFirstModel = prefModel
                    )
                    deferredChunks[idx]?.complete(
                        if (sessionCounter.get() == sid && !chunk1Failed.get()) f else null
                    )
                }
            }
        }

        scope.launch {
            reportStatus(if (elevenKey.isNotEmpty()) "Loading Studio voice..." else "Loading Aoede voice...")
            val firstFile = synthesizeChunkToFile(
                chunkText = chunks[0],
                geminiKey = geminiKey,
                elevenKey = elevenKey,
                elevenVoiceId = elevenVoiceId,
                sid = sid,
                preferredFirstModel = modelA
            )
            deferredChunks[0]?.complete(firstFile)
            if (sessionCounter.get() != sid) {
                for (i in 1 until chunks.size) deferredChunks[i]?.complete(null)
                return@launch
            }

            if (firstFile != null) {
                if (chunks.size > 1 && (elevenKey.isNotEmpty() || geminiKey.isEmpty())) {
                    scope.launch {
                        for (idx in 1 until chunks.size) {
                            if (sessionCounter.get() != sid) {
                                deferredChunks[idx]?.complete(null)
                                continue
                            }
                            val f = ttsRequestMutex.withLock {
                                synthesizeChunkToFile(
                                    chunkText = chunks[idx],
                                    geminiKey = geminiKey,
                                    elevenKey = elevenKey,
                                    elevenVoiceId = elevenVoiceId,
                                    sid = sid,
                                    preferredFirstModel = modelB
                                )
                            }
                            deferredChunks[idx]?.complete(if (sessionCounter.get() == sid) f else null)
                        }
                    }
                }
                playChunkAt(
                    index = 0,
                    chunks = chunks,
                    chunkWordOffsets = chunkWordOffsets,
                    totalWords = computedTotalWords,
                    prefetched = deferredChunks,
                    geminiKey = geminiKey,
                    elevenKey = elevenKey,
                    elevenVoiceId = elevenVoiceId,
                    sid = sid
                )
            } else {
                chunk1Failed.set(true)
                for (i in 1 until chunks.size) deferredChunks[i]?.complete(null)
                // Guaranteed on-device script-aware female fallback so Lucy is never silent
                speakViaAndroidTts(fullText, sid, 0, computedTotalWords)
            }
        }
    }

    private fun playChunkAt(
        index: Int,
        chunks: List<String>,
        chunkWordOffsets: IntArray,
        totalWords: Int,
        prefetched: ConcurrentHashMap<Int, CompletableDeferred<File?>>,
        geminiKey: String,
        elevenKey: String,
        elevenVoiceId: String,
        sid: Int
    ) {
        if (sessionCounter.get() != sid || index >= chunks.size) {
            if (sessionCounter.get() == sid && index >= chunks.size) {
                notifyPlaybackFinishedIfCurrent(sid)
            }
            return
        }
        val def = prefetched[index]
        val ready = if (def != null && def.isCompleted) {
            try { def.getCompleted() } catch (_: Exception) { null }
        } else null
        val curOffset = if (index in chunkWordOffsets.indices) chunkWordOffsets[index] else 0
        val hasMoreChunks = (index + 1) < chunks.size
        if (ready != null && ready.exists() && ready.length() > 100) {
            val label = if (chunks.size > 1) "Speaking (${index + 1}/${chunks.size})..." else "Speaking (Aoede)..."
            playAudioFile(
                file = ready,
                sid = sid,
                label = label,
                fallbackText = chunks[index],
                wordOffset = curOffset,
                totalWords = totalWords,
                keepAudioFocusOnComplete = hasMoreChunks,
                onFinished = {
                    if (sessionCounter.get() == sid) {
                        if (hasMoreChunks) {
                            playChunkAt(index + 1, chunks, chunkWordOffsets, totalWords, prefetched, geminiKey, elevenKey, elevenVoiceId, sid)
                        } else {
                            notifyPlaybackFinishedIfCurrent(sid)
                        }
                    }
                }
            )
        } else {
            // Await parallel prefetch cleanly on IO coroutine, with local synthesis safety net
            scope.launch {
                val waitedFile = if (def != null) {
                    withTimeoutOrNull(18000L) { def.await() }
                } else null
                if (sessionCounter.get() != sid) return@launch
                val defAlreadyDone = def?.isCompleted == true
                val f = when {
                    waitedFile != null -> waitedFile
                    defAlreadyDone -> null
                    else -> ttsRequestMutex.withLock {
                        synthesizeChunkToFile(
                            chunkText = chunks[index],
                            geminiKey = geminiKey,
                            elevenKey = elevenKey,
                            elevenVoiceId = elevenVoiceId,
                            sid = sid
                        )
                    }
                }
                if (sessionCounter.get() != sid) return@launch
                if (f != null && f.exists() && f.length() > 100) {
                    prefetched[index]?.complete(f)
                    val label = if (chunks.size > 1) "Speaking (${index + 1}/${chunks.size})..." else "Speaking (Aoede)..."
                    playAudioFile(
                        file = f,
                        sid = sid,
                        label = label,
                        fallbackText = chunks[index],
                        wordOffset = curOffset,
                        totalWords = totalWords,
                        keepAudioFocusOnComplete = hasMoreChunks,
                        onFinished = {
                            if (sessionCounter.get() == sid) {
                                if (hasMoreChunks) {
                                    playChunkAt(index + 1, chunks, chunkWordOffsets, totalWords, prefetched, geminiKey, elevenKey, elevenVoiceId, sid)
                                } else {
                                    notifyPlaybackFinishedIfCurrent(sid)
                                }
                            }
                        }
                    )
                } else {
                    speakViaAndroidTts(chunks.subList(index, chunks.size).joinToString(" "), sid, curOffset, totalWords)
                }
            }
        }
    }

    private suspend fun synthesizeChunkToFile(
        chunkText: String,
        geminiKey: String,
        elevenKey: String,
        elevenVoiceId: String,
        sid: Int,
        preferredFirstModel: String? = null
    ): File? {
        if (sessionCounter.get() != sid) return null
        val cacheKey = "hinata_v24_${chunkText.length}_${chunkText.hashCode()}"
        findCachedAudio(cacheKey)?.let { return it }

        // Optional Tier 0: ElevenLabs Multilingual v2 (only if user adds an ElevenLabs key)
        if (elevenKey.isNotEmpty()) {
            val elFile = fetchElevenLabsTtsFile(elevenKey, elevenVoiceId, chunkText, cacheKey, sid)
            if (elFile != null) return elFile
            if (sessionCounter.get() != sid) return null
        }

        // Tier 1: Strictly locked Gemini Female Studio Voice (Aoede only, per-model 15s 429 failover)
        if (geminiKey.isNotEmpty() && isDeviceOnline()) {
            val voiceModePref = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_VOICE_MODE, "aoede").orEmpty()
            val gFile = fetchGeminiTtsFile(
                apiKey = geminiKey,
                voiceName = resolveLockedCloudVoice(voiceModePref),
                text = chunkText,
                cacheKey = cacheKey,
                sid = sid,
                preferredFirstModel = preferredFirstModel
            )
            if (gFile != null) return gFile
            return null
        }
        if (!isDeviceOnline()) return null

        // Tier 2: Free Online Google Hindi MP3 (when Gemini key is absent)
        return fetchGoogleFreeTtsFile(chunkText, cacheKey, sid)
    }

    private fun splitIntoFastStartSpeechChunks(text: String): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= 200) return listOf(clean)

        val sentences = clean.split(SENTENCE_SPLIT_RX).map { it.trim() }.filter { it.isNotEmpty() }
        val firstBuilder = StringBuilder()
        var consumedCount = 0

        for (s in sentences) {
            if (consumedCount == 0) {
                if (s.length <= 170) {
                    firstBuilder.append(s)
                    consumedCount = 1
                    if (s.length >= 25) break
                } else {
                    break
                }
            } else if (consumedCount == 1 && firstBuilder.length + 1 + s.length <= 170) {
                firstBuilder.append(' ').append(s)
                consumedCount = 2
                break
            } else {
                break
            }
        }

        val firstChunk: String
        val remainingText: String
        if (firstBuilder.isNotEmpty() && consumedCount < sentences.size) {
            firstChunk = firstBuilder.toString().trim()
            remainingText = sentences.subList(consumedCount, sentences.size).joinToString(" ").trim()
        } else if (firstBuilder.isNotEmpty() && consumedCount == sentences.size) {
            return listOf(firstBuilder.toString().trim())
        } else {
            val searchEnd = minOf(170, clean.length - 1)
            var cut = -1
            for (i in searchEnd downTo 95) {
                val ch = clean[i]
                if (ch == ',' || ch == ';' || ch == '।' || ch == '.' || ch == '?' || ch == '!') {
                    cut = i + 1
                    break
                }
            }
            if (cut <= 0) {
                cut = clean.lastIndexOf(' ', searchEnd)
            }
            if (cut < 60) {
                cut = minOf(170, clean.length)
            }
            firstChunk = clean.substring(0, cut).trim()
            remainingText = clean.substring(cut).trim()
        }

        val out = mutableListOf<String>()
        if (firstChunk.isNotEmpty()) out.add(firstChunk)
        if (remainingText.isNotEmpty()) {
            out.addAll(splitIntoSpeechChunks(remainingText, 750))
        }
        return out
    }

    private fun splitIntoSpeechChunks(text: String, maxChars: Int): List<String> {
        val out = mutableListOf<String>()
        val sentences = text.split(SENTENCE_SPLIT_RX)
        val cur = StringBuilder()
        for (s in sentences) {
            val part = s.trim()
            if (part.isEmpty()) continue
            if (cur.isNotEmpty() && cur.length + 1 + part.length > maxChars) {
                out.add(cur.toString().trim())
                cur.setLength(0)
            }
            if (part.length > maxChars) {
                var rem = part
                while (rem.length > maxChars) {
                    var cut = rem.lastIndexOf(' ', maxChars)
                    if (cut <= 0) cut = maxChars
                    out.add(rem.substring(0, cut).trim())
                    rem = rem.substring(cut).trim()
                }
                if (rem.isNotEmpty()) {
                    if (cur.isNotEmpty()) cur.append(' ')
                    cur.append(rem)
                }
            } else {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(part)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString().trim())
        return out
    }

    private fun fetchElevenLabsTtsFile(
        apiKey: String,
        voiceId: String,
        text: String,
        cacheKey: String,
        sid: Int
    ): File? {
        return try {
            if (sessionCounter.get() != sid) return null
            val jsonMedia = "application/json; charset=utf-8".toMediaType()
            val payload = JSONObject().apply {
                put("text", text)
                put("model_id", "eleven_multilingual_v2")
                put("voice_settings", JSONObject().apply {
                    put("stability", 0.5)
                    put("similarity_boost", 0.78)
                })
            }.toString()
            val req = Request.Builder()
                .url("https://api.elevenlabs.io/v1/text-to-speech/$voiceId")
                .header("xi-api-key", apiKey)
                .header("Accept", "audio/mpeg")
                .post(payload.toRequestBody(jsonMedia))
                .build()
            val bytes = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.bytes()
            } ?: return null
            if (bytes.size < 100) return null
            trimCache()
            File(cacheDir, "$cacheKey.mp3").also { f ->
                FileOutputStream(f).use { it.write(bytes) }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun speakViaAndroidTts(text: String, sid: Int, baseWordOffset: Int = 0, totalWordsHint: Int = 0) {
        if (!ttsReady) {
            notifyPlaybackFinishedIfCurrent(sid)
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val curVoiceMode = prefs.getString(KEY_VOICE_MODE, "aoede")?.trim()?.lowercase().orEmpty()
        if (curVoiceMode != "device") {
            HinataAutoAuditEngine.logIssue(
                context = context,
                category = "VOICE",
                source = "AUTO_SYSTEM",
                lucyResponse = text.take(160),
                detail = "Fell back to Android local TTS"
            )
        }
        val savedPitch = prefs.getFloat(KEY_TTS_PITCH, DEFAULT_PITCH).coerceIn(1.00f, 1.12f)
        val savedRate = prefs.getFloat(KEY_TTS_RATE, DEFAULT_RATE).coerceIn(0.95f, 1.05f)
        val spokenText = text.take(3500)
        val useEnIn = !shouldUseHindiTtsVoice(spokenText)
        val spans = extractWordSpans(spokenText)
        mainHandler.post {
            if (sessionCounter.get() != sid) return@post
            try {
                cancelWordGlowTimers()
                mediaPlayer?.stop()
                mediaPlayer?.release()
                mediaPlayer = null
                if (!requestSpeechAudioFocus()) {
                    reportStatus("AudioFocus blocked (active call)")
                    notifyPlaybackFinishedIfCurrent(sid)
                    return@post
                }
                val curVoice = tts?.voice
                if (curVoice == null || isMaleVoiceName(curVoice.name)) {
                    cachedHindiFemaleVoice = null
                    cachedEnInFemaleVoice = null
                }
                selectBestFemaleVoice(preferEnglishIndia = useEnIn)
                tts?.setSpeechRate(savedRate)
                tts?.setPitch(savedPitch)
                currentAndroidTtsText = spokenText
                currentAndroidTtsSid = sid
                currentAndroidTtsRangeSeenSid = 0
                currentAndroidTtsBaseWordOffset = baseWordOffset
                currentAndroidTtsTotalWords = maxOf(totalWordsHint, baseWordOffset + spans.size).coerceAtLeast(1)
                currentAndroidTtsWordStarts = spans.map { it.first }
                currentAndroidTtsWordTokens = spans.map { it.third }
                // Word 0 highlights strictly inside UtteranceProgressListener.onStart() when audio actually begins!
                tts?.speak(spokenText, TextToSpeech.QUEUE_FLUSH, null, "hinata_$sid")
                reportStatus("Speaking...")
            } catch (_: Exception) {
                abandonSpeechAudioFocus()
                notifyPlaybackFinishedIfCurrent(sid)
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

    @Synchronized
    private fun trimCache() {
        try {
            val files = cacheDir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
            if (files.size > 40) {
                files.drop(40).forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun discoverLiveTtsModels(apiKey: String): List<String> {
        val now = System.currentTimeMillis()
        sharedLiveTtsModels?.let {
            if (it.isNotEmpty() && (now - sharedTtsDiscoveryAttemptedAtMs) < TTS_DISCOVERY_CACHE_MS) {
                return it
            }
        }
        if (sharedTtsDiscoveryAttemptedAtMs > 0L && (now - sharedTtsDiscoveryAttemptedAtMs) < 60_000L) {
            return emptyList()
        }
        sharedTtsDiscoveryAttemptedAtMs = now
        val cleanKey = apiKey.replace(Regex("[\\s'\"]+"), "").trim()
        return try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models")
                .header("x-goog-api-key", cleanKey)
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
                val name = m.optString("name", "").removePrefix("models/").trim()
                val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                if (name.contains("tts", ignoreCase = true) && methods.contains("generateContent")) {
                    found.add(name)
                }
            }
            val sorted = found.sortedByDescending {
                val lower = it.lowercase(Locale.ROOT)
                when {
                    lower.contains("3.8-flash-lite-tts") -> 130
                    lower.contains("flash-lite-tts") -> 120
                    lower.contains("flash-preview-tts") -> 100
                    lower.contains("flash-tts") -> 90
                    lower.contains("flash") -> 50
                    else -> 10
                }
            }
            if (sorted.isNotEmpty()) sharedLiveTtsModels = sorted
            sorted
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchGeminiTtsFile(
        apiKey: String,
        voiceName: String,
        text: String,
        cacheKey: String,
        sid: Int,
        preferredFirstModel: String? = null
    ): File? {
        val cleanKey = apiKey.replace(Regex("[\\s'\"]+"), "").trim()
        if (cleanKey.isEmpty() || !isDeviceOnline()) return null
        val lockedFemaleVoice = if (voiceName in ALLOWED_FEMALE_GEMINI_VOICES) voiceName else "Aoede"
        val apiFound = discoverLiveTtsModels(cleanKey)
        val fallbackList = listOf(
            "gemini-3.8-flash-lite-tts",
            "gemini-2.5-flash-preview-tts",
            "gemini-2.5-pro-preview-tts"
        )
        val orderedSeed = if (!preferredFirstModel.isNullOrBlank()) {
            listOf(preferredFirstModel) + fallbackList
        } else {
            fallbackList
        }
        val ttsModels = (orderedSeed + apiFound)
            .distinct()
            .filterNot { unavailableTtsModels.contains(it) }
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        var authFatal = false

        suspend fun attemptModel(modelId: String): File? {
            if (sessionCounter.get() != sid || !isDeviceOnline()) return null
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent"
            val bodyJson = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", text)
                    }))
                }))
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", lockedFemaleVoice)
                            })
                        })
                    })
                })
            }.toString()

            var attempt = 0
            while (attempt < 2) {
                if (sessionCounter.get() != sid || !isDeviceOnline()) return null
                var shouldRetryTransient = false
                try {
                    val request = Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", cleanKey)
                        .post(bodyJson.toRequestBody(jsonMedia))
                        .build()

                    var code = 0
                    val respStr = httpClient.newCall(request).execute().use { resp ->
                        code = resp.code
                        if (!resp.isSuccessful) return@use null
                        resp.body?.string()
                    }

                    if (respStr == null) {
                        if (code == 429) {
                            markModel429Cooldown(context, modelId, code)
                            return null
                        }
                        if (code == 404 || code == 410) {
                            unavailableTtsModels.add(modelId)
                            return null
                        }
                        if (code == 401 || code == 403) {
                            authFatal = true
                            HinataBlackBoxLogger.record(context, "TTS_VOICE", "HTTP_$code", "$modelId TTS auth failed")
                            HinataAutoAuditEngine.logIssue(
                                context = context,
                                category = "VOICE",
                                source = "AUTO_SYSTEM",
                                detail = "HTTP_$code auth error on $modelId TTS"
                            )
                            return null
                        }
                        val isTransient = code == 0 || code == 408 || code == 425 || code in 500..599
                        if (isTransient && attempt == 0) {
                            shouldRetryTransient = true
                        } else {
                            if (code != 0) {
                                HinataBlackBoxLogger.record(context, "TTS_VOICE", "HTTP_$code", "$modelId TTS failed")
                            }
                            HinataAutoAuditEngine.logIssue(
                                context = context,
                                category = "VOICE",
                                source = "AUTO_SYSTEM",
                                detail = "HTTP_${if (code > 0) code else "NET_ERR"} on $modelId TTS"
                            )
                            return null
                        }
                    } else {
                        if (sessionCounter.get() != sid) return null
                        val json = JSONObject(respStr)
                        val candidates = json.optJSONArray("candidates")
                        if (candidates == null || candidates.length() == 0) {
                            HinataAutoAuditEngine.logIssue(context, "VOICE", "AUTO_SYSTEM", detail = "Empty TTS candidates from $modelId")
                            return null
                        }
                        val parts = candidates.getJSONObject(0)
                            .optJSONObject("content")
                            ?.optJSONArray("parts") ?: run {
                            HinataAutoAuditEngine.logIssue(context, "VOICE", "AUTO_SYSTEM", detail = "Missing TTS parts from $modelId")
                            return null
                        }

                        var inlineData: JSONObject? = null
                        for (i in 0 until parts.length()) {
                            val p = parts.getJSONObject(i)
                            val idata = p.optJSONObject("inlineData")
                            if (idata != null && idata.optString("data", "").isNotBlank()) {
                                inlineData = idata
                                break
                            }
                        }
                        if (inlineData == null) {
                            HinataAutoAuditEngine.logIssue(context, "VOICE", "AUTO_SYSTEM", detail = "Empty TTS inlineData from $modelId")
                            return null
                        }

                        val b64 = inlineData.optString("data", "")
                        val mime = inlineData.optString("mimeType", "").lowercase(Locale.ROOT)
                        val rawBytes = Base64.decode(b64, Base64.DEFAULT)
                        if (rawBytes.isEmpty()) {
                            HinataAutoAuditEngine.logIssue(context, "VOICE", "AUTO_SYSTEM", detail = "Empty TTS audio bytes from $modelId")
                            return null
                        }

                        trimCache()

                        return when {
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
                                val rateMatch = SAMPLE_RATE_RX.find(mime)
                                val sampleRate = rateMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 24000
                                File(cacheDir, "$cacheKey.wav").also { f ->
                                    writeWavFile(f, rawBytes, sampleRate = sampleRate, channels = 1, bitsPerSample = 16)
                                }
                            }
                        }
                    }
                } catch (ex: Exception) {
                    if (attempt == 0) {
                        shouldRetryTransient = true
                    } else {
                        HinataAutoAuditEngine.logIssue(
                            context = context,
                            category = "VOICE",
                            source = "AUTO_SYSTEM",
                            detail = "TTS timeout/error on $modelId: ${ex.javaClass.simpleName}"
                        )
                        return null
                    }
                }
                if (shouldRetryTransient && attempt == 0) {
                    attempt++
                    delay(1200L)
                } else {
                    break
                }
            }
            return null
        }

        for (modelId in ttsModels) {
            if (sessionCounter.get() != sid || !isDeviceOnline()) return null
            if (isModel429CoolingDown(modelId)) continue
            val f = attemptModel(modelId)
            if (f != null) return f
            if (authFatal) return null
        }

        // If all Gemini TTS models failed or were on 15s cooldown, wait 350ms and do 1 final quick check on the oldest-cooled model
        if (!authFatal && ttsModels.isNotEmpty() && isDeviceOnline()) {
            val oldestModel = ttsModels.minByOrNull { model429CooldownUntil[it] ?: 0L }
            if (oldestModel != null) {
                delay(350L)
                if (sessionCounter.get() == sid && isDeviceOnline()) {
                    val finalTry = attemptModel(oldestModel)
                    if (finalTry != null) return finalTry
                }
            }
        }
        return null
    }

    private fun fetchGoogleFreeTtsFile(text: String, cacheKey: String, sid: Int): File? {
        return try {
            val chunks = splitForGoogleTts(text, 170)
            if (chunks.isEmpty()) return null
            val combined = ByteArrayOutputStream()
            for (chunk in chunks) {
                if (sessionCounter.get() != sid) return null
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
                } ?: return null
                if (bytes.isEmpty()) return null
                combined.write(bytes)
            }
            val mp3Bytes = combined.toByteArray()
            if (mp3Bytes.size < 100) return null
            trimCache()
            File(cacheDir, "$cacheKey.mp3").also { f ->
                FileOutputStream(f).use { it.write(mp3Bytes) }
            }
        } catch (_: Exception) {
            null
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

    private fun requestSpeechAudioFocus(): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
            if (am.mode == AudioManager.MODE_IN_CALL) return false
            val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setWillPauseWhenDucked(false)
                    .build()
                speechFocusReq = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
            if (res == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                Log.w("HinataVoiceHelper", "AUDIOFOCUS_REQUEST_FAILED for speech playback")
                HinataBlackBoxLogger.record(context, "AUDIO_FOCUS", "AUDIOFOCUS_REQUEST_FAILED", "Speech playback focus denied")
                false
            } else {
                true
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun abandonSpeechAudioFocus() {
        val req = speechFocusReq ?: return
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
        speechFocusReq = null
    }

    private fun playAudioFile(
        file: File,
        sid: Int,
        label: String,
        fallbackText: String = "",
        wordOffset: Int = 0,
        totalWords: Int = 0,
        keepAudioFocusOnComplete: Boolean = false,
        onFinished: (() -> Unit)? = null
    ) {
        mainHandler.post {
            if (sessionCounter.get() != sid) return@post
            try {
                cancelWordGlowTimers()
                tts?.stop()
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    setVolume(1.0f, 1.0f)
                    setOnCompletionListener { mp ->
                        cancelWordGlowTimers()
                        try { mp.release() } catch (_: Exception) {}
                        if (mediaPlayer === mp) mediaPlayer = null
                        if (!keepAudioFocusOnComplete) abandonSpeechAudioFocus()
                        onFinished?.invoke()
                    }
                    setOnErrorListener { mp, _, _ ->
                        cancelWordGlowTimers()
                        try { mp.release() } catch (_: Exception) {}
                        if (mediaPlayer === mp) mediaPlayer = null
                        abandonSpeechAudioFocus()
                        if (fallbackText.isNotEmpty() && sessionCounter.get() == sid) {
                            speakViaAndroidTts(fallbackText, sid, wordOffset, totalWords)
                        } else {
                            notifyPlaybackFinishedIfCurrent(sid)
                        }
                        true
                    }
                    setOnPreparedListener { mp ->
                        if (sessionCounter.get() != sid) {
                            try { mp.release() } catch (_: Exception) {}
                            if (mediaPlayer === mp) mediaPlayer = null
                            return@setOnPreparedListener
                        }
                        try {
                            if (!requestSpeechAudioFocus()) {
                                try { mp.release() } catch (_: Exception) {}
                                if (mediaPlayer === mp) mediaPlayer = null
                                reportStatus("AudioFocus blocked (active call)")
                                notifyPlaybackFinishedIfCurrent(sid)
                                return@setOnPreparedListener
                            }
                            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            val savedRate = prefs.getFloat(KEY_TTS_RATE, DEFAULT_RATE).coerceIn(0.90f, 1.15f)
                            val relSpeed = (savedRate / DEFAULT_RATE).coerceIn(0.90f, 1.15f)
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && kotlin.math.abs(relSpeed - 1.0f) >= 0.06f) {
                                mp.playbackParams = mp.playbackParams.setSpeed(relSpeed)
                            }
                            val rawDurMs = try { mp.duration.toLong().coerceAtLeast(360L) } catch (_: Exception) { 1200L }
                            mp.start()
                            startAudioPlaybackWordSync(mp, fallbackText, wordOffset, totalWords, rawDurMs, relSpeed, sid)
                            reportStatus(label)
                        } catch (_: Exception) {
                            cancelWordGlowTimers()
                            try { mp.release() } catch (_: Exception) {}
                            if (mediaPlayer === mp) mediaPlayer = null
                            abandonSpeechAudioFocus()
                            if (fallbackText.isNotEmpty() && sessionCounter.get() == sid) {
                                speakViaAndroidTts(fallbackText, sid, wordOffset, totalWords)
                            } else {
                                notifyPlaybackFinishedIfCurrent(sid)
                            }
                        }
                    }
                    prepareAsync()
                }
            } catch (_: Exception) {
                cancelWordGlowTimers()
                if (fallbackText.isNotEmpty() && sessionCounter.get() == sid) {
                    speakViaAndroidTts(fallbackText, sid, wordOffset, totalWords)
                } else {
                    notifyPlaybackFinishedIfCurrent(sid)
                }
            }
        }
    }

    private fun buildWordTimestampsMs(spans: List<Triple<Int, Int, String>>, rawDurMs: Long): LongArray {
        val n = spans.size
        val starts = LongArray(n)
        if (n <= 1 || rawDurMs <= 0L) return starts
        val charWeights = DoubleArray(n)
        val pauseAfterMs = LongArray(n)
        var totalPauseMs = 0L
        var sumChars = 0.0
        for (i in spans.indices) {
            val w = spans[i].third
            val cw = w.length.coerceAtLeast(2).toDouble()
            charWeights[i] = cw
            sumChars += cw
            val p = when {
                i == n - 1 -> 0L
                w.endsWith(",") || w.endsWith("-") -> 180L
                w.endsWith(".") || w.endsWith("!") || w.endsWith("?") || w.endsWith("।") -> 320L
                else -> 0L
            }
            pauseAfterMs[i] = p
            totalPauseMs += p
        }
        val activeVoiceMs = (rawDurMs - totalPauseMs).coerceAtLeast((rawDurMs * 0.65).toLong()).coerceAtLeast(180L).toDouble()
        val pauseScale = if (totalPauseMs > 0L && totalPauseMs > (rawDurMs * 0.35)) {
            (rawDurMs * 0.35) / totalPauseMs.toDouble()
        } else 1.0

        var cursorMs = 0.0
        for (i in spans.indices) {
            starts[i] = cursorMs.toLong()
            val speakMs = if (sumChars > 0.0) (charWeights[i] / sumChars) * activeVoiceMs else (activeVoiceMs / n)
            cursorMs += speakMs + (pauseAfterMs[i] * pauseScale)
        }
        return starts
    }

    private fun startAudioPlaybackWordSync(
        mp: MediaPlayer,
        chunkText: String,
        wordOffset: Int,
        totalWords: Int,
        rawDurMs: Long,
        playbackSpeed: Float,
        sid: Int
    ) {
        if (onWordProgress == null || chunkText.isBlank()) return
        val spans = extractWordSpans(chunkText)
        if (spans.isEmpty()) return
        val effectiveTotal = maxOf(totalWords, wordOffset + spans.size).coerceAtLeast(1)
        val timestamps = buildWordTimestampsMs(spans, rawDurMs)
        var lastEmitted = -1
        var playbackActuallyStarted = false
        val syncPoll = object : Runnable {
            override fun run() {
                if (activePlaybackSid.get() != sid || sessionCounter.get() != sid || mediaPlayer !== mp) {
                    activeMediaSyncRunnable = null
                    return
                }
                val playing = try { mp.isPlaying } catch (_: Exception) { false }
                val posMs = try { mp.currentPosition.toLong() } catch (_: Exception) { -1L }
                if (playing && posMs >= 0L) {
                    // Track strictly against actual audio playback position (never pre-highlight before audio starts)
                    val adjPos = if (posMs > 0L) {
                        playbackActuallyStarted = true
                        (posMs * playbackSpeed).toLong()
                    } else if (playbackActuallyStarted) 0L else -1L
                    if (adjPos >= 0L) {
                        var target = lastEmitted.coerceAtLeast(0)
                        while (target + 1 < spans.size && adjPos >= timestamps[target + 1]) {
                            target++
                        }
                        if (target != lastEmitted) {
                            lastEmitted = target
                            emitWordProgress(wordOffset + target, effectiveTotal, spans[target].third, false)
                        }
                    }
                }
                mainHandler.postDelayed(this, 16L)
            }
        }
        activeMediaSyncRunnable = syncPoll
        mainHandler.post(syncPoll)
    }

    private fun scheduleChunkWordTimers(chunkText: String, wordOffset: Int, totalWords: Int, durMs: Long, sid: Int) {
        if (onWordProgress == null || chunkText.isBlank()) return
        val spans = extractWordSpans(chunkText)
        if (spans.isEmpty()) return
        val effectiveTotal = maxOf(totalWords, wordOffset + spans.size).coerceAtLeast(1)
        val timestamps = buildWordTimestampsMs(spans, durMs)
        for (i in spans.indices) {
            val delayMs = timestamps[i].coerceAtLeast(0L)
            val token = spans[i].third
            val globalIdx = wordOffset + i
            val r = Runnable {
                if (activePlaybackSid.get() == sid && sessionCounter.get() == sid) {
                    emitWordProgress(globalIdx, effectiveTotal, token, false)
                }
            }
            activeWordRunnables.add(r)
            mainHandler.postDelayed(r, delayMs)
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

    fun releaseAudioFocusNow() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            abandonSpeechAudioFocus()
        } else {
            abandonSpeechAudioFocus()
        }
    }

    fun stop() {
        sessionCounter.incrementAndGet()
        val prevSid = activePlaybackSid.getAndSet(0)
        if (prevSid != 0 || isSpeaking()) {
            markTtsCancelledNow()
        }
        val stopWork = {
            cancelWordGlowTimers()
            emitWordProgress(-1, 0, "", true)
            try { tts?.stop() } catch (_: Exception) {}
            try {
                mediaPlayer?.stop()
                mediaPlayer?.release()
                mediaPlayer = null
            } catch (_: Exception) {}
            abandonSpeechAudioFocus()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopWork()
        } else {
            abandonSpeechAudioFocus()
            mainHandler.postAtFrontOfQueue(stopWork)
        }
    }

    fun isSpeaking(): Boolean {
        val mp = try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }
        val tt = try { tts?.isSpeaking == true } catch (_: Exception) { false }
        return mp || tt
    }

    fun shutdown() {
        stop()
        mainHandler.removeCallbacksAndMessages(null)
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        try { scope.cancel() } catch (_: Exception) {}
    }

    private fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(SANITIZE_PRODUCTS_RX, " ")
            .replace(SANITIZE_MEM_TAG_RX, " ")
            .replace(SANITIZE_MD_LINK_RX, "$1")
            .replace(SANITIZE_SOURCE_TAG_RX, " $1 ke mutabik ")
            .replace(SANITIZE_NEWS_META_RX, " $1 ke mutabik ")
            .replace(SANITIZE_PERCENT_RX, "$1 percent")
            .replace(SANITIZE_RUPEE_RX, "$1 rupaye")
            .replace(SANITIZE_AMP_RX, " aur ")
            .replace(SANITIZE_URL_RX, " ")
            .replace(SANITIZE_HINATA_RX, "हिनाता")
            .replace(SANITIZE_LD_RX, "एल डी सर")
            .replace(SANITIZE_AI_RX, "ए आई")
            .replace(SANITIZE_PDF_RX, "पी डी एफ")
            .replace(SANITIZE_MCQ_RX, "एम सी क्यू")
            .replace(SANITIZE_YT_RX, "यूट्यूब")
            .replace(SANITIZE_AMZ_RX, "अमेज़न")
            .replace(SANITIZE_FK_RX, "फ्लिपकार्ट")
            .replace(SANITIZE_SYM_RX, " ")
            .replace(SANITIZE_EMOJI_RX, " ")
            .replace(SANITIZE_COLON_RX, ". ")
            .replace(SANITIZE_SPACE_RX, " ")
            .trim()
    }
}
