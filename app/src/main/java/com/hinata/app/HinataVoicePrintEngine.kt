package com.hinata.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin On-Device Speaker Verification / Owner Voice Match Engine (v37.0).
 * Pipeline: Silence trim -> Pre-emphasis -> Hamming window -> 512-pt Radix-2 FFT
 *           -> 26-band Mel Filterbank -> Log energy -> DCT-II (13 MFCCs + 13 Delta MFCCs)
 *           -> Autocorrelation F0 pitch -> L2-normalized Speaker Embedding -> Cosine Similarity.
 */
object HinataVoicePrintEngine {

    const val SAMPLE_RATE = 16000
    private const val FRAME_LEN = 400 // 25ms
    private const val HOP_LEN = 160   // 10ms
    private const val FFT_SIZE = 512
    private const val NUM_MEL_BANDS = 26
    private const val NUM_MFCC = 13   // c1..c13 (skips c0 loudness)
    private const val LIFTER_L = 22f
    private const val EMBEDDING_DIM = (NUM_MFCC * 3) + 2 // 13 MFCC mean + 13 Delta mean + 13 MFCC std + F0 pitch + voiced ratio = 41
    private const val ENROLL_DURATION_MS = 2000L

    private const val PREF_NAME = "hinata_prefs"
    private const val KEY_VOICE_PRINT = "owner_voice_print_json"
    private const val KEY_VOICE_MATCH_ENABLED = "voice_match_enabled"
    private const val KEY_VOICE_SENSITIVITY = "voice_match_sensitivity"

    data class VerifyResult(
        val matched: Boolean,
        val score: Float,
        val threshold: Float
    )

    data class SaveResult(
        val ok: Boolean,
        val message: String
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val enrollExecutor = Executors.newSingleThreadExecutor()
    private val pendingSamples = arrayOfNulls<FloatArray>(3)

    @Volatile
    private var isRecordingSample = false

    @Volatile
    var lastHeardPhrase: String = ""
        private set

    @Volatile
    var lastMatchScore: Float = -1f
        private set

    @Volatile
    var lastVoiceMatchUsed: Boolean = false
        private set

    @Volatile
    var lastMatchPassed: Boolean = false
        private set

    @Volatile
    var lastWakeTestAtMs: Long = 0L
        private set

    @Volatile
    var onWakeTestListener: (() -> Unit)? = null

    @Volatile
    var liveMicLevel: Int = 0
        private set

    @Volatile
    var liveHeardText: String = ""
        private set

    @Volatile
    var wakeEngineState: String = "Idle"
        private set

    @Volatile
    var wakeEngineError: String = ""
        private set

    @Volatile
    private var lastLiveMicNotifyMs: Long = 0L

    @Volatile
    var onLiveMicListener: (() -> Unit)? = null

    fun updateLiveMicStats(
        level: Int,
        heardText: String? = null,
        engineState: String? = null,
        errorMsg: String? = null
    ) {
        liveMicLevel = level.coerceIn(0, 100)
        if (!heardText.isNullOrBlank()) {
            liveHeardText = heardText.trim().take(72)
        }
        if (engineState != null) {
            wakeEngineState = engineState
        }
        if (errorMsg != null) {
            wakeEngineError = errorMsg.trim().take(120)
        }
        val now = System.currentTimeMillis()
        val listener = onLiveMicListener
        if (listener != null && (now - lastLiveMicNotifyMs >= 95L || !heardText.isNullOrBlank() || errorMsg != null || engineState != null)) {
            lastLiveMicNotifyMs = now
            mainHandler.post { try { listener() } catch (_: Exception) {} }
        }
    }

    fun setWakeEngineStatus(state: String, errorMsg: String = "") {
        wakeEngineState = state
        wakeEngineError = errorMsg.trim().take(120)
        val listener = onLiveMicListener
        if (listener != null) {
            mainHandler.post { try { listener() } catch (_: Exception) {} }
        }
    }

    fun recordWakeTest(heard: String, score: Float, voiceMatchUsed: Boolean, passed: Boolean) {
        lastHeardPhrase = heard.trim().take(64)
        if (lastHeardPhrase.isNotEmpty()) {
            liveHeardText = lastHeardPhrase
        }
        lastMatchScore = score
        lastVoiceMatchUsed = voiceMatchUsed
        lastMatchPassed = passed
        lastWakeTestAtMs = System.currentTimeMillis()
        val listener = onWakeTestListener
        if (listener != null) {
            mainHandler.post { try { listener() } catch (_: Exception) {} }
        }
    }

    private val HAMMING_WINDOW: FloatArray by lazy {
        FloatArray(FRAME_LEN) { i ->
            (0.54 - 0.46 * cos(2.0 * PI * i / (FRAME_LEN - 1))).toFloat()
        }
    }

    private val LIFTER_WEIGHTS: FloatArray by lazy {
        FloatArray(NUM_MFCC) { idx ->
            if (idx == 0) 0.25f else (1.2f + idx * 0.22f)
        }
    }

    private val MEL_FILTERS: Array<FloatArray> by lazy {
        buildMelFilterBank(SAMPLE_RATE, FFT_SIZE, NUM_MEL_BANDS, 80f, 7600f)
    }

    private val DCT_COSINES: Array<FloatArray> by lazy {
        Array(NUM_MFCC) { kIdx ->
            val k = kIdx + 1 // skip c0 energy
            FloatArray(NUM_MEL_BANDS) { m ->
                (sqrt(2.0 / NUM_MEL_BANDS) * cos(PI * k * (m + 0.5) / NUM_MEL_BANDS)).toFloat()
            }
        }
    }

    fun thresholdForSensitivity(sensitivity: String): Float {
        return when (sensitivity.lowercase().trim()) {
            "relaxed" -> 0.42f
            "strict" -> 0.68f
            else -> 0.55f // balanced default
        }
    }

    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_VOICE_MATCH_ENABLED, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_VOICE_MATCH_ENABLED, enabled).apply()
    }

    fun getSensitivity(context: Context): String {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_VOICE_SENSITIVITY, "balanced")?.trim()?.lowercase().orEmpty()
        return if (raw == "relaxed" || raw == "strict") raw else "balanced"
    }

    fun setSensitivity(context: Context, level: String): String {
        val clean = when (level.trim().lowercase()) {
            "relaxed" -> "relaxed"
            "strict" -> "strict"
            else -> "balanced"
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_VOICE_SENSITIVITY, clean).apply()
        return clean
    }

    fun isEnrolled(context: Context): Boolean {
        val json = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_VOICE_PRINT, "")?.trim().orEmpty()
        return json.startsWith("[") && json.length > 20
    }

    fun getStatusJson(context: Context): JSONObject {
        val sens = getSensitivity(context)
        val thresh = thresholdForSensitivity(sens)
        val readySamples = pendingSamples.count { it != null }
        val scorePct = if (lastMatchScore >= 0f) (lastMatchScore * 100f).toInt().coerceIn(0, 100) else -1
        return JSONObject().apply {
            put("enabled", isEnabled(context))
            put("enrolled", isEnrolled(context))
            put("sensitivity", sens)
            put("threshold", thresh.toDouble())
            put("thresholdPct", (thresh * 100f).toInt())
            put("pendingSamples", readySamples)
            put("lastHeard", lastHeardPhrase)
            put("lastScorePct", scorePct)
            put("lastVoiceMatchUsed", lastVoiceMatchUsed)
            put("lastPassed", lastMatchPassed)
            put("lastTestAtMs", lastWakeTestAtMs)
            put("liveMicLevel", liveMicLevel)
            put("liveHeardText", liveHeardText.ifEmpty { lastHeardPhrase })
            put("wakeEngineState", wakeEngineState)
            put("wakeEngineError", wakeEngineError)
        }
    }

    fun clearVoicePrint(context: Context) {
        for (i in pendingSamples.indices) pendingSamples[i] = null
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_VOICE_PRINT)
            .putBoolean(KEY_VOICE_MATCH_ENABLED, false)
            .apply()
    }

    fun resetPendingSamples() {
        for (i in pendingSamples.indices) pendingSamples[i] = null
    }

    @SuppressLint("MissingPermission")
    fun startEnrollmentSample(
        context: Context,
        sampleIndex: Int,
        onLevel: (sampleIndex: Int, level: Int) -> Unit,
        onComplete: (sampleIndex: Int, ok: Boolean, message: String) -> Unit
    ): Boolean {
        if (sampleIndex !in 0..2) {
            mainHandler.post { onComplete(sampleIndex, false, "Sample index invalid") }
            return false
        }
        if (isRecordingSample) {
            mainHandler.post { onComplete(sampleIndex, false, "Recording already running") }
            return false
        }
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            mainHandler.post { onComplete(sampleIndex, false, "Microphone permission allow karein") }
            return false
        }

        isRecordingSample = true
        enrollExecutor.execute {
            var ar: AudioRecord? = null
            try {
                val totalTargetSamples = ((SAMPLE_RATE * ENROLL_DURATION_MS) / 1000L).toInt()
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)
                ar = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, 6400)
                )
                if (ar.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord unavailable")
                }

                val captured = ShortArray(totalTargetSamples)
                val chunk = ShortArray(800) // 50ms updates
                var offset = 0
                ar.startRecording()

                while (offset < totalTargetSamples) {
                    val toRead = minOf(chunk.size, totalTargetSamples - offset)
                    val read = ar.read(chunk, 0, toRead)
                    if (read <= 0) break
                    System.arraycopy(chunk, 0, captured, offset, read)
                    offset += read

                    var sumSq = 0.0
                    for (k in 0 until read) {
                        val s = chunk[k].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read).toFloat()
                    val level = ((rms / 3200f) * 100f).toInt().coerceIn(0, 100)
                    mainHandler.post { onLevel(sampleIndex, level) }
                }

                val slice = if (offset == captured.size) captured else captured.copyOf(offset)
                val emb = extractEmbedding(slice, SAMPLE_RATE)
                if (emb == null) {
                    mainHandler.post {
                        onComplete(sampleIndex, false, "Awaaz saaf nahi aayi — thoda paas se wake word bolein.")
                    }
                } else {
                    pendingSamples[sampleIndex] = emb
                    mainHandler.post {
                        onComplete(sampleIndex, true, "Sample ${sampleIndex + 1}/3 recorded!")
                    }
                }
            } catch (ex: Exception) {
                mainHandler.post {
                    onComplete(sampleIndex, false, ex.message ?: "Recording failed")
                }
            } finally {
                isRecordingSample = false
                try { ar?.stop() } catch (_: Exception) {}
                try { ar?.release() } catch (_: Exception) {}
            }
        }
        return true
    }

    fun saveEnrolledVoicePrint(context: Context): SaveResult {
        val s0 = pendingSamples[0]
        val s1 = pendingSamples[1]
        val s2 = pendingSamples[2]
        if (s0 == null || s1 == null || s2 == null) {
            return SaveResult(false, "Pehle teeno voice samples (1/3, 2/3, 3/3) record karein.")
        }

        val c01 = cosineSimilarity(s0, s1)
        val c12 = cosineSimilarity(s1, s2)
        val c02 = cosineSimilarity(s0, s2)
        val avgConsistency = (c01 + c12 + c02) / 3f
        if (avgConsistency < 0.42f) {
            return SaveResult(false, "Samples match nahi hue (shor zyada tha) — ek baar phir teeno samples bolein.")
        }

        val averaged = FloatArray(EMBEDDING_DIM)
        for (i in 0 until EMBEDDING_DIM) {
            averaged[i] = (s0[i] + s1[i] + s2[i]) / 3f
        }
        l2NormalizeInPlace(averaged)

        val arr = JSONArray()
        for (v in averaged) arr.put(v.toDouble())

        // Keep Only My Voice OFF by default until user tests Live Wake score and enables it explicitly
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VOICE_PRINT, arr.toString())
            .apply()

        return SaveResult(true, "Voiceprint saved ✓ — Live Wake Test karke 'Only My Voice' ON karein.")
    }

    fun loadEnrolledEmbedding(context: Context): FloatArray? {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_VOICE_PRINT, "")?.trim().orEmpty()
        if (!raw.startsWith("[")) return null
        return try {
            val arr = JSONArray(raw)
            if (arr.length() != EMBEDDING_DIM) return null
            val out = FloatArray(EMBEDDING_DIM) { i -> arr.optDouble(i, 0.0).toFloat() }
            l2NormalizeInPlace(out)
            out
        } catch (_: Exception) {
            null
        }
    }

    fun verifySlice(context: Context, pcmSlice: ShortArray): VerifyResult {
        val sens = getSensitivity(context)
        val threshold = thresholdForSensitivity(sens)
        val ownerEmb = loadEnrolledEmbedding(context)
            ?: return VerifyResult(true, 1.0f, threshold)
        val probe = extractEmbedding(pcmSlice, SAMPLE_RATE)
            ?: return VerifyResult(false, 0.0f, threshold)
        val score = cosineSimilarity(ownerEmb, probe)
        return VerifyResult(score >= threshold, score, threshold)
    }

    fun extractEmbedding(pcm: ShortArray, sampleRate: Int = SAMPLE_RATE): FloatArray? {
        if (pcm.size < FRAME_LEN * 8) return null

        // 1. Frame energy scan + silence trimming
        val totalFrames = (pcm.size - FRAME_LEN) / HOP_LEN + 1
        if (totalFrames < 10) return null

        val frameRms = FloatArray(totalFrames)
        var peakRms = 0f
        for (f in 0 until totalFrames) {
            val start = f * HOP_LEN
            var sumSq = 0.0
            for (i in 0 until FRAME_LEN) {
                val s = pcm[start + i].toDouble()
                sumSq += s * s
            }
            val r = sqrt(sumSq / FRAME_LEN).toFloat()
            frameRms[f] = r
            if (r > peakRms) peakRms = r
        }
        if (peakRms < 300f) return null

        val activeThresh = maxOf(180f, peakRms * 0.14f)
        var firstActive = -1
        var lastActive = -1
        for (f in 0 until totalFrames) {
            if (frameRms[f] >= activeThresh) {
                if (firstActive == -1) firstActive = f
                lastActive = f
            }
        }
        if (firstActive == -1) return null
        val trimStartSample = (maxOf(0, firstActive - 1) * HOP_LEN)
        val trimEndSample = minOf(pcm.size, (lastActive + 1) * HOP_LEN + FRAME_LEN)
        val activeLen = trimEndSample - trimStartSample
        val trimmedFrames = (activeLen - FRAME_LEN) / HOP_LEN + 1
        if (trimmedFrames < 10) return null

        // Normalize PCM amplitude softly to [-1, 1] scale by peak so volume differences cancel
        var maxSample = 1f
        for (i in trimStartSample until trimEndSample) {
            val a = abs(pcm[i].toFloat())
            if (a > maxSample) maxSample = a
        }
        val normSignal = FloatArray(activeLen) { idx ->
            pcm[trimStartSample + idx].toFloat() / maxSample
        }

        // 2. Per-frame Pre-emphasis -> Hamming -> Radix-2 FFT -> Mel -> DCT MFCC + Autocorrelation F0
        val mfccFrames = Array(trimmedFrames) { FloatArray(NUM_MFCC) }
        val f0Values = ArrayList<Float>(trimmedFrames)
        val real = FloatArray(FFT_SIZE)
        val imag = FloatArray(FFT_SIZE)
        val powerSpec = FloatArray(FFT_SIZE / 2 + 1)
        val logMel = FloatArray(NUM_MEL_BANDS)

        val melFilters = MEL_FILTERS
        val dctCosines = DCT_COSINES
        val lifter = LIFTER_WEIGHTS
        val window = HAMMING_WINDOW
        val activeNormThresh = activeThresh / maxSample

        for (f in 0 until trimmedFrames) {
            val start = f * HOP_LEN
            real.fill(0f)
            imag.fill(0f)

            // Pre-emphasis + Hamming window
            real[0] = normSignal[start] * window[0]
            for (i in 1 until FRAME_LEN) {
                val preEmph = normSignal[start + i] - 0.97f * normSignal[start + i - 1]
                real[i] = preEmph * window[i]
            }

            // Autocorrelation F0 estimate on voiced frames (60Hz..300Hz @ 16kHz -> lag 53..266)
            val fRms = frameRms[maxOf(0, firstActive - 1) + f] / maxSample
            if (fRms >= activeNormThresh) {
                val f0 = estimatePitchHz(normSignal, start, FRAME_LEN, sampleRate)
                if (f0 > 0f) f0Values.add(f0)
            }

            // 512-pt FFT
            fftRadix2(real, imag)

            for (k in 0..FFT_SIZE / 2) {
                powerSpec[k] = real[k] * real[k] + imag[k] * imag[k]
            }

            // 26-band Mel Filterbank + Log Energy
            for (m in 0 until NUM_MEL_BANDS) {
                var e = 0f
                val filt = melFilters[m]
                for (k in 0..FFT_SIZE / 2) {
                    val w = filt[k]
                    if (w > 0f) e += powerSpec[k] * w
                }
                logMel[m] = ln(maxOf(1e-6f, e))
            }

            // DCT-II -> 13 liftered MFCCs (c1..c13)
            val coeffs = mfccFrames[f]
            for (cIdx in 0 until NUM_MFCC) {
                var sum = 0f
                val basis = dctCosines[cIdx]
                for (m in 0 until NUM_MEL_BANDS) {
                    sum += logMel[m] * basis[m]
                }
                coeffs[cIdx] = sum * lifter[cIdx]
            }
        }

        // 3. Delta MFCCs
        val deltaFrames = Array(trimmedFrames) { FloatArray(NUM_MFCC) }
        for (f in 0 until trimmedFrames) {
            val m1 = mfccFrames[maxOf(0, f - 1)]
            val p1 = mfccFrames[minOf(trimmedFrames - 1, f + 1)]
            val m2 = mfccFrames[maxOf(0, f - 2)]
            val p2 = mfccFrames[minOf(trimmedFrames - 1, f + 2)]
            val dOut = deltaFrames[f]
            for (c in 0 until NUM_MFCC) {
                dOut[c] = (2f * (p2[c] - m2[c]) + (p1[c] - m1[c])) / 10f
            }
        }

        // 4. Aggregate Stats across frames -> compact Speaker Embedding Vector
        val mfccMean = FloatArray(NUM_MFCC)
        val deltaMean = FloatArray(NUM_MFCC)
        val mfccStd = FloatArray(NUM_MFCC)

        for (f in 0 until trimmedFrames) {
            val mf = mfccFrames[f]
            val df = deltaFrames[f]
            for (c in 0 until NUM_MFCC) {
                mfccMean[c] += mf[c]
                deltaMean[c] += df[c]
            }
        }
        val invT = 1f / trimmedFrames
        for (c in 0 until NUM_MFCC) {
            mfccMean[c] *= invT
            deltaMean[c] *= invT
        }
        for (f in 0 until trimmedFrames) {
            val mf = mfccFrames[f]
            for (c in 0 until NUM_MFCC) {
                val diff = mf[c] - mfccMean[c]
                mfccStd[c] += diff * diff
            }
        }
        for (c in 0 until NUM_MFCC) {
            mfccStd[c] = sqrt(mfccStd[c] * invT)
        }

        val voicedRatio = f0Values.size.toFloat() / trimmedFrames.toFloat()
        val f0Norm = if (f0Values.isNotEmpty()) {
            f0Values.sort()
            val medianF0 = f0Values[f0Values.size / 2]
            ((ln(medianF0.toDouble() / 155.0) / ln(2.0)) * 9.0).toFloat().coerceIn(-6f, 6f)
        } else {
            0f
        }

        val emb = FloatArray(EMBEDDING_DIM)
        var ptr = 0
        for (c in 0 until NUM_MFCC) emb[ptr++] = mfccMean[c]
        for (c in 0 until NUM_MFCC) emb[ptr++] = deltaMean[c] * 2.0f
        for (c in 0 until NUM_MFCC) emb[ptr++] = mfccStd[c] * 0.7f
        emb[ptr++] = f0Norm
        emb[ptr] = (voicedRatio - 0.5f) * 1.5f

        l2NormalizeInPlace(emb)
        return emb
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var magA = 0.0
        var magB = 0.0
        for (i in a.indices) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            dot += va * vb
            magA += va * va
            magB += vb * vb
        }
        val denom = sqrt(magA) * sqrt(magB)
        return if (denom > 1e-9) (dot / denom).toFloat().coerceIn(-1f, 1f) else 0f
    }

    private fun l2NormalizeInPlace(vec: FloatArray) {
        var sq = 0.0
        for (v in vec) sq += v * v
        val norm = sqrt(sq).toFloat()
        if (norm > 1e-8f) {
            for (i in vec.indices) vec[i] /= norm
        }
    }

    private fun estimatePitchHz(signal: FloatArray, offset: Int, len: Int, sampleRate: Int): Float {
        val minLag = (sampleRate / 300).coerceAtLeast(20)
        val maxLag = minOf(len - 20, sampleRate / 60)
        if (maxLag <= minLag) return 0f

        var r0 = 0.0
        for (i in 0 until len) {
            val s = signal[offset + i].toDouble()
            r0 += s * s
        }
        if (r0 < 1e-6) return 0f

        var bestLag = -1
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var num = 0.0
            var eLeft = 0.0
            var eRight = 0.0
            val count = len - lag
            for (i in 0 until count) {
                val a = signal[offset + i].toDouble()
                val b = signal[offset + i + lag].toDouble()
                num += a * b
                eLeft += a * a
                eRight += b * b
            }
            val normDenom = sqrt(eLeft * eRight)
            if (normDenom > 1e-7) {
                val c = num / normDenom
                if (c > bestCorr) {
                    bestCorr = c
                    bestLag = lag
                }
            }
        }
        return if (bestLag > 0 && bestCorr >= 0.36) sampleRate.toFloat() / bestLag.toFloat() else 0f
    }

    private fun hzToMel(hz: Float): Float = (2595.0 * log10(1.0 + hz / 700.0)).toFloat()
    private fun melToHz(mel: Float): Float = (700.0 * (10.0.pow(mel / 2595.0) - 1.0)).toFloat()

    private fun buildMelFilterBank(
        sampleRate: Int,
        fftSize: Int,
        numBands: Int,
        lowHz: Float,
        highHz: Float
    ): Array<FloatArray> {
        val numBins = fftSize / 2 + 1
        val lowMel = hzToMel(lowHz)
        val highMel = hzToMel(highHz)
        val melPoints = FloatArray(numBands + 2) { i ->
            lowMel + (highMel - lowMel) * i / (numBands + 1)
        }
        val binIndices = IntArray(numBands + 2) { i ->
            val hz = melToHz(melPoints[i])
            (((fftSize + 1) * hz) / sampleRate).toInt().coerceIn(0, numBins - 1)
        }
        return Array(numBands) { m ->
            val filter = FloatArray(numBins)
            val left = binIndices[m]
            val center = binIndices[m + 1]
            val right = binIndices[m + 2]
            var area = 0.0
            if (center > left) {
                for (k in left until center) {
                    val v = (k - left).toFloat() / (center - left).toFloat()
                    filter[k] = v
                    area += v
                }
            }
            if (right > center) {
                for (k in center..right) {
                    val v = (right - k).toFloat() / (right - center).toFloat()
                    filter[k] = v
                    area += v
                }
            }
            if (area > 0.0) {
                for (k in left..right) filter[k] = (filter[k] / area.toFloat())
            }
            filter
        }
    }

    private fun fftRadix2(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val angle = -2.0 * PI / len
            val wLenR = cos(angle).toFloat()
            val wLenI = sin(angle).toFloat()
            var i = 0
            while (i < n) {
                var wR = 1f
                var wI = 0f
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val tR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val tI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + tR
                    imag[i + k] = uI + tI
                    real[i + k + half] = uR - tR
                    imag[i + k + half] = uI - tI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }
}
