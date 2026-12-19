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
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Continuous Zero-Disturbance Offline Wake Engine (v40.0).
 * - Uses passive AudioRecord (MIC primary with VOICE_RECOGNITION fallback) WITHOUT requestAudioFocus() so YouTube, Reels, and music stay untouched.
 * - Publishes real-time RMS audio level (0-100), engine status, and live heard Vosk text to Settings 5-Point Diagnostics.
 * - Initializes Vosk Recognizer in open/unrestricted mode (ZERO OOV drop for "hinata") + captures inline commands in the same breath.
 */
class HinataOfflineWakeEngine(
    private val context: Context,
    private val onWakeTriggered: (detectedText: String, matchScore: Float, inlineCommand: String) -> Unit,
    private val onEngineError: (message: String) -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 1600 // 100ms
        private const val RING_CAPACITY = 24000 // 1.5s @ 16kHz
        private const val VERIFY_SLICE_SAMPLES = 19200 // 1.2s
        private const val TRIGGER_COOLDOWN_MS = 1400L
        private const val VAD_HANGOVER_CHUNKS = 7
        private const val INLINE_SETTLE_MAX_MS = 750L

        private val WHITESPACE_RX = Regex("\\s+")
        private val PREFIX_WAKE_RX = Regex("^(hey|ok|hello)\\s+")
        private val DEFAULT_HINATA_VARIANTS = listOf(
            "hinataa", "hinata", "hinative", "hi native", "he nata", "hi nata",
            "he not a", "in data", "in a ta", "in at a", "henata", "hinatha",
            "heena", "inata", "anata", "hinta", "hina", "he not", "nata",
            "हिनाता", "हिनाटा", "हिना"
        )
    }

    data class WakeMatchResult(
        val matched: Boolean,
        val wakePhrase: String = "",
        val inlineCommand: String = ""
    )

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
                HinataVoicePrintEngine.setWakeEngineStatus("Permission Needed", "Microphone permission missing")
                return false
            }
            if (!HinataWakeModelManager.isModelReady(appContext)) {
                HinataVoicePrintEngine.setWakeEngineStatus("Model Missing", "Offline model download pending")
                return false
            }
            HinataVoicePrintEngine.setWakeEngineStatus("Initializing", "")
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
        HinataVoicePrintEngine.updateLiveMicStats(level = 0, engineState = "Stopped")
    }

    fun release() {
        stop()
        try { loadedModel?.close() } catch (_: Exception) {}
        loadedModel = null
    }

    private fun buildPhoneticVariants(wakeName: String): List<String> {
        val raw = wakeName.trim().lowercase().replace(WHITESPACE_RX, " ").ifEmpty { "hinata" }
        val core = raw.replace(PREFIX_WAKE_RX, "").trim().ifEmpty { raw }
        val list = linkedSetOf<String>()
        if (core == "hinata" || raw == "hinata") {
            list.add("hey hinata")
            list.add("hi hinata")
            list.add("ok hinata")
            list.addAll(DEFAULT_HINATA_VARIANTS)
        } else {
            list.add(raw)
            list.add("hey $core")
            list.add("hi $core")
            list.add(core)
            val compact = core.replace(" ", "")
            if (compact.length >= 3) list.add(compact)
        }
        return list.sortedByDescending { it.length }
    }

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        if (a == b) return true
        if (abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var diffs = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++
                j++
            } else {
                if (++diffs > 1) return false
                when {
                    a.length > b.length -> i++
                    b.length > a.length -> j++
                    else -> { i++; j++ }
                }
            }
        }
        if (i < a.length || j < b.length) diffs++
        return diffs <= 1
    }

    fun extractWakeMatch(rawText: String, wakeName: String = currentWakeName): WakeMatchResult {
        if (rawText.isBlank()) return WakeMatchResult(false)
        val cleaned = rawText.trim().lowercase()
            .replace("[unk]", " ")
            .replace(WHITESPACE_RX, " ")
            .trim()
        if (cleaned.isEmpty()) return WakeMatchResult(false)

        val variants = buildPhoneticVariants(wakeName)
        for (variant in variants) {
            val rx = Regex("(?:^|\\s)(${Regex.escape(variant)})(?:\\s+(.*))?$")
            val m = rx.find(cleaned)
            if (m != null) {
                val trailing = m.groupValues.getOrNull(2)?.trim().orEmpty()
                return WakeMatchResult(true, variant, trailing)
            }
        }

        // Fuzzy single-token tolerance for custom wake words (or Vosk minor phonetic drift >= 5 chars)
        val rawCore = wakeName.trim().lowercase().replace(PREFIX_WAKE_RX, "").trim().replace(" ", "")
        if (rawCore.length >= 5) {
            val tokens = cleaned.split(" ")
            for (idx in tokens.indices) {
                if (editDistanceAtMostOne(tokens[idx], rawCore)) {
                    val trailing = tokens.drop(idx + 1).joinToString(" ").trim()
                    return WakeMatchResult(true, tokens[idx], trailing)
                }
            }
        }
        return WakeMatchResult(false)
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

    @SuppressLint("MissingPermission")
    private fun createInitializedAudioRecord(bufBytes: Int): Pair<AudioRecord?, String> {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        )
        var lastReason = "AudioRecord initialize nahi hua"
        for (src in sources) {
            var candidate: AudioRecord? = null
            try {
                candidate = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate to ""
                }
                lastReason = "AudioSource $src state=${candidate.state}"
                candidate.release()
            } catch (e: SecurityException) {
                try { candidate?.release() } catch (_: Exception) {}
                lastReason = "Mic permission blocked (${e.message ?: "SecurityException"})"
            } catch (e: Exception) {
                try { candidate?.release() } catch (_: Exception) {}
                lastReason = e.message ?: "AudioRecord init failed ($src)"
            }
        }
        return null to lastReason
    }

    @SuppressLint("MissingPermission")
    private fun runWakeLoop() {
        var audioRecord: AudioRecord? = null
        var recognizer: Recognizer? = null
        try {
            val modelDir = HinataWakeModelManager.getModelDir(appContext)
            val model = loadedModel ?: Model(modelDir.absolutePath).also { loadedModel = it }
            // Unrestricted open Recognizer so Vosk never silently drops OOV "hinata"
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())

            val minBufBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_SAMPLES * 2)
            val bufBytes = maxOf(minBufBytes * 2, CHUNK_SAMPLES * 4)

            val (createdAr, initErr) = createInitializedAudioRecord(bufBytes)
            if (createdAr == null) {
                running = false
                val msg = initErr.ifBlank { "Microphone AudioRecord initialize nahi hua" }
                HinataVoicePrintEngine.setWakeEngineStatus("Error", msg)
                mainHandler.post { onEngineError(msg) }
                return
            }
            val ar = createdAr
            audioRecord = ar
            clearRing()
            ar.startRecording()
            HinataVoicePrintEngine.setWakeEngineStatus("Listening", "")

            val chunk = ShortArray(CHUNK_SAMPLES)
            var noiseFloorRms = 95f
            var hangover = 0
            var fedSinceReset = false

            var pendingWakeDetectedMs = 0L
            var pendingMatch: WakeMatchResult? = null
            var quietAfterWakeChunks = 0

            while (running) {
                val read = ar.read(chunk, 0, CHUNK_SAMPLES)
                if (read <= 0) {
                    if (read < 0) {
                        HinataVoicePrintEngine.setWakeEngineStatus("Error", "AudioRecord read error ($read)")
                        break
                    }
                    continue
                }
                appendRing(chunk, read)

                val (rms, zcr) = computeChunkStats(chunk, read)
                val level = ((rms / 2200f) * 100f).toInt().coerceIn(0, 100)
                HinataVoicePrintEngine.updateLiveMicStats(level = level, engineState = "Listening")

                val gateOpen = rms > maxOf(noiseFloorRms * 1.32f, 95f) && zcr in 0.005f..0.65f

                if (gateOpen) {
                    hangover = VAD_HANGOVER_CHUNKS
                    quietAfterWakeChunks = 0
                } else if (hangover > 0) {
                    hangover--
                    if (pendingMatch != null) quietAfterWakeChunks++
                } else {
                    noiseFloorRms = (noiseFloorRms * 0.94f + rms * 0.06f).coerceIn(50f, 620f)
                    if (pendingMatch != null) {
                        quietAfterWakeChunks += 2
                    } else if (fedSinceReset) {
                        val tailFinal = extractRecognizedText(try { recognizer.finalResult } catch (_: Exception) { "" }, "text")
                        fedSinceReset = false
                        if (tailFinal.isNotBlank()) {
                            HinataVoicePrintEngine.updateLiveMicStats(level = level, heardText = tailFinal, engineState = "Listening")
                        }
                        val tailMatch = extractWakeMatch(tailFinal, currentWakeName)
                        if (tailMatch.matched) {
                            pendingMatch = tailMatch
                            pendingWakeDetectedMs = System.currentTimeMillis()
                            quietAfterWakeChunks = 3
                        } else {
                            continue
                        }
                    } else {
                        continue
                    }
                }

                if (gateOpen || hangover > 0) {
                    fedSinceReset = true
                    val isFinal = recognizer.acceptWaveForm(chunk, read)
                    val spoken = if (isFinal) {
                        extractRecognizedText(recognizer.result, "text")
                    } else {
                        extractRecognizedText(recognizer.partialResult, "partial")
                    }
                    if (spoken.isNotBlank()) {
                        HinataVoicePrintEngine.updateLiveMicStats(level = level, heardText = spoken, engineState = "Listening")
                    }
                    val curMatch = extractWakeMatch(spoken, currentWakeName)
                    if (curMatch.matched) {
                        if (pendingMatch == null) {
                            pendingWakeDetectedMs = System.currentTimeMillis()
                            quietAfterWakeChunks = 0
                        }
                        pendingMatch = curMatch
                        if (!isFinal) {
                            val elapsed = System.currentTimeMillis() - pendingWakeDetectedMs
                            if (elapsed < INLINE_SETTLE_MAX_MS && quietAfterWakeChunks < 2) {
                                continue
                            }
                        }
                    } else if (pendingMatch != null) {
                        val elapsed = System.currentTimeMillis() - pendingWakeDetectedMs
                        if (elapsed < INLINE_SETTLE_MAX_MS && !isFinal && quietAfterWakeChunks < 2) {
                            continue
                        }
                    }
                }

                val readyMatch = pendingMatch ?: continue
                pendingMatch = null
                pendingWakeDetectedMs = 0L
                quietAfterWakeChunks = 0

                val now = System.currentTimeMillis()
                if (now - lastTriggerMs < TRIGGER_COOLDOWN_MS) continue
                lastTriggerMs = now

                val finalTail = extractRecognizedText(try { recognizer.finalResult } catch (_: Exception) { "" }, "text")
                fedSinceReset = false
                val finalMatch = if (finalTail.isNotEmpty()) extractWakeMatch(finalTail, currentWakeName) else readyMatch
                val effectiveMatch = if (finalMatch.matched && finalMatch.inlineCommand.length >= readyMatch.inlineCommand.length) {
                    finalMatch
                } else {
                    readyMatch
                }

                val vmEnabled = HinataVoicePrintEngine.isEnabled(appContext)
                val vmEnrolled = HinataVoicePrintEngine.isEnrolled(appContext)
                var measuredScore = 1.0f
                var passed = true
                if (vmEnrolled) {
                    val slice = snapshotRecentSlice(VERIFY_SLICE_SAMPLES)
                    val vr = HinataVoicePrintEngine.verifySlice(appContext, slice)
                    measuredScore = vr.score
                    if (vmEnabled) {
                        passed = vr.matched
                    }
                }
                val heardDisplay = if (effectiveMatch.inlineCommand.isNotBlank()) {
                    "${effectiveMatch.wakePhrase} ${effectiveMatch.inlineCommand}"
                } else {
                    effectiveMatch.wakePhrase
                }
                HinataVoicePrintEngine.recordWakeTest(
                    heard = heardDisplay,
                    score = if (vmEnrolled) measuredScore else -1f,
                    voiceMatchUsed = vmEnabled && vmEnrolled,
                    passed = passed
                )

                if (!passed) {
                    continue
                }

                // Stop AudioRecord cleanly BEFORE launching one-shot command capture or executing command
                running = false
                try { ar.stop() } catch (_: Exception) {}
                try { ar.release() } catch (_: Exception) {}
                audioRecord = null
                val wakeOut = effectiveMatch.wakePhrase
                val cmdOut = effectiveMatch.inlineCommand
                mainHandler.post { onWakeTriggered(wakeOut, measuredScore, cmdOut) }
                break
            }
        } catch (ex: Exception) {
            val err = ex.message ?: "Offline wake error"
            HinataVoicePrintEngine.setWakeEngineStatus("Error", err)
            if (running) {
                running = false
                mainHandler.post { onEngineError(err) }
            }
        } finally {
            try { audioRecord?.stop() } catch (_: Exception) {}
            try { audioRecord?.release() } catch (_: Exception) {}
            try { recognizer?.close() } catch (_: Exception) {}
            if (!running) {
                HinataVoicePrintEngine.updateLiveMicStats(level = 0)
            }
        }
    }

    /**
     * Zero-Activity one-shot command capture via offline Vosk (used as in-service fallback
     * if system SpeechRecognizer fails or is blocked in background on OEM ROMs).
     */
    @SuppressLint("MissingPermission")
    fun captureOneShotViaVoskAsync(
        timeoutMs: Long = 4500L,
        onPartial: (String) -> Unit,
        onComplete: (String) -> Unit
    ) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            !HinataWakeModelManager.isModelReady(appContext)
        ) {
            mainHandler.post { onComplete("") }
            return
        }
        stop()
        Thread({
            var ar: AudioRecord? = null
            var rec: Recognizer? = null
            var bestText = ""
            try {
                val model = loadedModel ?: Model(HinataWakeModelManager.getModelDir(appContext).absolutePath).also { loadedModel = it }
                rec = Recognizer(model, SAMPLE_RATE.toFloat())
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(CHUNK_SAMPLES * 2)
                val (createdAr, _) = createInitializedAudioRecord(maxOf(minBuf * 2, CHUNK_SAMPLES * 4))
                if (createdAr == null) {
                    mainHandler.post { onComplete("") }
                    return@Thread
                }
                ar = createdAr
                ar.startRecording()
                val buf = ShortArray(CHUNK_SAMPLES)
                val startMs = System.currentTimeMillis()
                var heardSpeech = false
                var lastSpeechMs = startMs
                while (System.currentTimeMillis() - startMs < timeoutMs) {
                    val read = ar.read(buf, 0, CHUNK_SAMPLES)
                    if (read <= 0) break
                    val (rms, _) = computeChunkStats(buf, read)
                    val level = ((rms / 2200f) * 100f).toInt().coerceIn(0, 100)
                    HinataVoicePrintEngine.updateLiveMicStats(level = level)
                    if (rms > 140f) {
                        heardSpeech = true
                        lastSpeechMs = System.currentTimeMillis()
                    }
                    val isFinal = rec.acceptWaveForm(buf, read)
                    val cur = if (isFinal) {
                        extractRecognizedText(rec.result, "text")
                    } else {
                        extractRecognizedText(rec.partialResult, "partial")
                    }
                    if (cur.isNotBlank()) {
                        HinataVoicePrintEngine.updateLiveMicStats(level = level, heardText = cur)
                    }
                    if (cur.isNotBlank() && cur != bestText) {
                        bestText = cur
                        mainHandler.post { onPartial(cur) }
                    }
                    if (heardSpeech && System.currentTimeMillis() - lastSpeechMs > 1250L && bestText.isNotBlank()) {
                        break
                    }
                }
                val finalTxt = extractRecognizedText(rec.finalResult, "text")
                if (finalTxt.isNotBlank()) bestText = finalTxt
            } catch (_: Exception) {
            } finally {
                try { ar?.stop() } catch (_: Exception) {}
                try { ar?.release() } catch (_: Exception) {}
                try { rec?.close() } catch (_: Exception) {}
                HinataVoicePrintEngine.updateLiveMicStats(level = 0)
            }
            val clean = bestText.trim()
            mainHandler.post { onComplete(clean) }
        }, "HinataVoskOneShot").start()
    }
}
