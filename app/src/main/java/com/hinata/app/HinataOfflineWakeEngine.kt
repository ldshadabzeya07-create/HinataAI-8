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
import org.vosk.Model
import org.vosk.Recognizer
import kotlin.math.sqrt

/**
 * Continuous Zero-Disturbance Offline Wake Engine (v37.0).
 * - Uses passive AudioRecord (VOICE_RECOGNITION) WITHOUT requestAudioFocus() so YouTube, Reels, and music stay untouched.
 * - Maintains a 1.5s rolling circular PCM ring buffer (24,000 samples @ 16kHz) for instant speaker verification.
 * - Gates Vosk inference with RMS Energy + Zero-Crossing VAD to preserve battery when quiet.
 * - Uses restricted dynamic Vosk JSON grammar for <300ms wake trigger and ignores "[unk]".
 */
class HinataOfflineWakeEngine(
    private val context: Context,
    private val onWakeTriggered: (detectedText: String, matchScore: Float) -> Unit,
    private val onEngineError: (message: String) -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 1600 // 100ms
        private const val RING_CAPACITY = 24000 // 1.5s @ 16kHz
        private const val VERIFY_SLICE_SAMPLES = 19200 // 1.2s
        private const val TRIGGER_COOLDOWN_MS = 1500L
        private const val VAD_HANGOVER_CHUNKS = 8
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val ringLock = Any()

    @Volatile
    private var running: Boolean = false
    @Volatile
    private var loadedModel: Model? = null
    @Volatile
    private var currentWakeName: String = "Hinata"
    @Volatile
    private var lastTriggerMs: Long = 0L

    private var workerThread: Thread? = null
    private val ringBuffer = ShortArray(RING_CAPACITY)
    private var ringWritePos = 0
    private var ringTotalSamples = 0L

    fun isRunning(): Boolean = running

    fun isEngineReady(): Boolean = HinataWakeModelManager.isModelReady(appContext)

    fun updateWakeName(name: String) {
        val clean = name.trim().ifEmpty { "Hinata" }.take(28)
        if (clean != currentWakeName) {
            currentWakeName = clean
            if (running) {
                stop()
                start(clean)
            }
        }
    }

    fun start(wakeName: String = currentWakeName): Boolean {
        synchronized(stateLock) {
            currentWakeName = wakeName.trim().ifEmpty { "Hinata" }.take(28)
            if (running) return true
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
            if (!HinataWakeModelManager.isModelReady(appContext)) {
                return false
            }
            running = true
            val t = Thread({ runWakeLoop() }, "HinataOfflineWakeThread")
            t.priority = Thread.NORM_PRIORITY
            workerThread = t
            t.start()
            return true
        }
    }

    fun stop() {
        val t: Thread?
        synchronized(stateLock) {
            running = false
            t = workerThread
            workerThread = null
        }
        if (t != null && Thread.currentThread() !== t) {
            try { t.join(500L) } catch (_: Exception) {}
        }
    }

    fun release() {
        stop()
        try { loadedModel?.close() } catch (_: Exception) {}
        loadedModel = null
    }

    private fun buildGrammarConfig(wakeName: String): Pair<String, Set<String>> {
        val raw = wakeName.trim().lowercase().ifEmpty { "hinata" }
        val core = raw.replace(Regex("^(hey|ok|hello)\\s+"), "").trim().ifEmpty { raw }
        val phrases = linkedSetOf<String>()
        if (core == "hinata" || raw == "hinata") {
            phrases.addAll(listOf("hinata", "hey hinata", "hi hinata", "he nata", "hinatha", "hinta"))
        } else {
            phrases.add(raw)
            phrases.add(core)
            phrases.add("hey $core")
            phrases.add("hi $core")
        }
        val arr = JSONArray()
        for (p in phrases) arr.put(p)
        arr.put("[unk]")
        return arr.toString() to phrases.toSet()
    }

    private fun appendRing(samples: ShortArray, count: Int) {
        synchronized(ringLock) {
            for (i in 0 until count) {
                ringBuffer[ringWritePos] = samples[i]
                ringWritePos = (ringWritePos + 1) % RING_CAPACITY
            }
            ringTotalSamples = (ringTotalSamples + count).coerceAtMost(RING_CAPACITY.toLong())
        }
    }

    private fun clearRing() {
        synchronized(ringLock) {
            ringBuffer.fill(0)
            ringWritePos = 0
            ringTotalSamples = 0L
        }
    }

    private fun snapshotRecentSlice(requestedSamples: Int = VERIFY_SLICE_SAMPLES): ShortArray {
        synchronized(ringLock) {
            val avail = ringTotalSamples.toInt().coerceAtMost(requestedSamples).coerceAtMost(RING_CAPACITY)
            if (avail <= 0) return ShortArray(0)
            val out = ShortArray(avail)
            var readIdx = (ringWritePos - avail + RING_CAPACITY) % RING_CAPACITY
            for (i in 0 until avail) {
                out[i] = ringBuffer[readIdx]
                readIdx = (readIdx + 1) % RING_CAPACITY
            }
            return out
        }
    }

    private fun computeChunkStats(buf: ShortArray, count: Int): Pair<Float, Float> {
        if (count <= 1) return 0f to 0f
        var sumSq = 0.0
        var zeroCross = 0
        var prevSign = buf[0] >= 0
        for (i in 0 until count) {
            val s = buf[i].toDouble()
            sumSq += s * s
            val curSign = buf[i] >= 0
            if (i > 0 && curSign != prevSign) zeroCross++
            prevSign = curSign
        }
        val rms = sqrt(sumSq / count).toFloat()
        val zcr = zeroCross.toFloat() / (count - 1).toFloat()
        return rms to zcr
    }

    private fun extractRecognizedText(jsonStr: String?, key: String): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            JSONObject(jsonStr).optString(key, "").trim().lowercase()
        } catch (_: Exception) {
            ""
        }
    }

    private fun matchesWakeGrammar(text: String, validPhrases: Set<String>): Boolean {
        if (text.isBlank()) return false
        val tokens = text.split(Regex("\\s+")).filter { it.isNotBlank() && it != "[unk]" }
        if (tokens.isEmpty()) return false
        val cleaned = tokens.joinToString(" ")
        for (phrase in validPhrases) {
            if (cleaned == phrase || cleaned.contains(phrase)) return true
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun runWakeLoop() {
        var audioRecord: AudioRecord? = null
        var recognizer: Recognizer? = null
        try {
            val modelDir = HinataWakeModelManager.getModelDir(appContext)
            val model = loadedModel ?: Model(modelDir.absolutePath).also { loadedModel = it }
            val (grammarJson, validPhrases) = buildGrammarConfig(currentWakeName)
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat(), grammarJson)

            val minBufBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_SAMPLES * 2)
            val bufBytes = maxOf(minBufBytes * 2, CHUNK_SAMPLES * 4)

            val ar = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes
            )
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                ar.release()
                running = false
                mainHandler.post { onEngineError("Microphone AudioRecord initialize nahi hua") }
                return
            }
            audioRecord = ar
            clearRing()
            ar.startRecording()

            val chunk = ShortArray(CHUNK_SAMPLES)
            var noiseFloorRms = 110f
            var hangover = 0
            var fedSinceReset = false

            while (running) {
                val read = ar.read(chunk, 0, CHUNK_SAMPLES)
                if (read <= 0) {
                    if (read < 0) break
                    continue
                }
                appendRing(chunk, read)

                val (rms, zcr) = computeChunkStats(chunk, read)
                val gateOpen = rms > maxOf(noiseFloorRms * 1.45f, 155f) && zcr in 0.012f..0.52f

                if (gateOpen) {
                    hangover = VAD_HANGOVER_CHUNKS
                } else if (hangover > 0) {
                    hangover--
                } else {
                    noiseFloorRms = (noiseFloorRms * 0.94f + rms * 0.06f).coerceIn(60f, 650f)
                    if (fedSinceReset) {
                        try { recognizer.finalResult } catch (_: Exception) {}
                        fedSinceReset = false
                    }
                    continue
                }

                fedSinceReset = true
                val isFinal = recognizer.acceptWaveForm(chunk, read)
                val spoken = if (isFinal) {
                    extractRecognizedText(recognizer.result, "text")
                } else {
                    extractRecognizedText(recognizer.partialResult, "partial")
                }

                if (matchesWakeGrammar(spoken, validPhrases)) {
                    val now = System.currentTimeMillis()
                    if (now - lastTriggerMs >= TRIGGER_COOLDOWN_MS) {
                        lastTriggerMs = now
                        // Flush recognizer state cleanly so old word doesn't re-trigger
                        try { recognizer.finalResult } catch (_: Exception) {}
                        fedSinceReset = false

                        var matchedScore = 1.0f
                        if (HinataVoicePrintEngine.isEnabled(appContext) && HinataVoicePrintEngine.isEnrolled(appContext)) {
                            val slice = snapshotRecentSlice(VERIFY_SLICE_SAMPLES)
                            val vr = HinataVoicePrintEngine.verifySlice(appContext, slice)
                            matchedScore = vr.score
                            if (!vr.matched) {
                                // Silently ignore non-owner voices and YouTube audio
                                continue
                            }
                        }

                        // Stop AudioRecord cleanly BEFORE launching one-shot command mic
                        running = false
                        try { ar.stop() } catch (_: Exception) {}
                        try { ar.release() } catch (_: Exception) {}
                        audioRecord = null
                        mainHandler.post { onWakeTriggered(spoken, matchedScore) }
                        break
                    }
                }
            }
        } catch (ex: Exception) {
            if (running) {
                running = false
                mainHandler.post { onEngineError(ex.message ?: "Offline wake error") }
            }
        } finally {
            try { audioRecord?.stop() } catch (_: Exception) {}
            try { audioRecord?.release() } catch (_: Exception) {}
            try { recognizer?.close() } catch (_: Exception) {}
        }
    }
}
