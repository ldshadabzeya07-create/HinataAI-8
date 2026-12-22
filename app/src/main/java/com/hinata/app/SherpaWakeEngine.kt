package com.hinata.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 100% silent, offline always-on Keyword Spotter powered by Sherpa-ONNX KWS + AudioRecord.
 * Reads 16kHz mono PCM in 100ms chunks with zero SpeechRecognizer start/stop beeps,
 * and completely stops & releases AudioRecord before invoking onWakeDetected.
 */
class SherpaWakeEngine(
    context: Context,
    private val onWakeDetected: (detectedName: String) -> Unit,
    private val onErrorOrBlocked: ((reason: String, isOsZeroBlock: Boolean) -> Unit)? = null
) {
    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 100ms at 16kHz
        private const val KWS_ASSET_DIR = "kws"
        private val REQUIRED_ASSETS = listOf(
            "encoder.int8.onnx",
            "decoder.onnx",
            "joiner.int8.onnx",
            "tokens.txt",
            "keywords.txt"
        )
        private val NORM_RX = Regex("[\\s._\\-@]+")

        fun areModelAssetsPresent(context: Context): Boolean {
            return try {
                val files = context.applicationContext.assets.list(KWS_ASSET_DIR)?.toSet() ?: return false
                REQUIRED_ASSETS.all { it in files }
            } catch (_: Exception) {
                false
            }
        }

        fun normalizeWakeKey(raw: String): String {
            return raw.trim()
                .lowercase(Locale.ROOT)
                .replace(NORM_RX, "")
        }

        fun matchesSelectedWakeWord(detectedTag: String, selectedWakeName: String): Boolean {
            val tag = normalizeWakeKey(detectedTag)
            if (tag.isEmpty()) return false
            // Always accept HINATA, LUCY, and JARVIS as built-in wake words; keep MARY opt-in only (avoids Hindi "meri" false-triggers)
            if (tag == "hinata" || tag == "lucy" || tag == "jarvis") return true

            val target = normalizeWakeKey(selectedWakeName).ifEmpty { "hinata" }
            val expectedTag = when {
                target == "ld" || target in setOf("eldi", "aldi", "eld", "led", "ldee") -> "ld"
                target.contains("jarvis") -> "jarvis"
                target.contains("lucy") -> "lucy"
                target.contains("mary") -> "mary"
                target.contains("hinata") -> "hinata"
                else -> target
            }
            return tag == expectedTag || tag.contains(expectedTag) || expectedTag.contains(tag)
        }

        fun displayNameForTag(tag: String, selectedWakeName: String): String {
            val norm = normalizeWakeKey(tag)
            return when {
                norm == "ld" -> "LD"
                norm.contains("jarvis") -> "Jarvis"
                norm.contains("lucy") -> "Lucy"
                norm.contains("mary") -> "Mary"
                norm.contains("hinata") -> "Hinata"
                else -> selectedWakeName.ifBlank { "Hinata" }
            }
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val audioRecordLock = Any()

    private var spotter: KeywordSpotter? = null
    private var workerThread: Thread? = null

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    @Volatile
    private var wakeWordName: String = "Hinata"

    private val shouldRun = AtomicBoolean(false)
    val isActivelyReading = AtomicBoolean(false)
    val framesProcessed = AtomicLong(0L)

    @Volatile
    private var paused: Boolean = false

    @Volatile
    private var released: Boolean = false

    @Volatile
    private var activeSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE

    @Volatile
    private var lastClosedSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE

    @Volatile
    private var lastReleasedAtMs: Long = 0L

    @Volatile
    private var lastStartedAtMs: Long = 0L

    @Volatile
    private var currentSourceIndex: Int = 0 // 0 = VOICE_RECOGNITION, 1 = MIC

    @Volatile
    private var lastInitError: String = ""

    fun updateWakeWordName(name: String) {
        wakeWordName = name.trim().ifEmpty { "Hinata" }.take(28)
    }

    fun isActivelyListening(): Boolean = shouldRun.get() && !paused && !released &&
        workerThread?.isAlive == true && isActivelyReading.get()

    fun getFramesProcessedCount(): Long = framesProcessed.get()

    fun getActiveAudioSessionId(): Int = activeSessionId

    fun getLastClosedAudioSessionId(): Int = lastClosedSessionId

    fun getLastReleasedAtMs(): Long = lastReleasedAtMs

    fun getLastStartedAtMs(): Long = lastStartedAtMs

    fun getLastError(): String = lastInitError

    fun start(currentWakeName: String? = null): Boolean {
        if (!currentWakeName.isNullOrBlank()) {
            updateWakeWordName(currentWakeName)
        }
        synchronized(stateLock) {
            if (released) return false
            if (workerThread?.isAlive == true && isActivelyReading.get() && shouldRun.get() && !paused) {
                return true
            }
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                lastInitError = "Microphone permission missing"
                HinataVoicePrintEngine.setWakeEngineStatus("Permission Needed", "Microphone permission allow karein")
                return false
            }
            if (!areModelAssetsPresent(appContext)) {
                lastInitError = "KWS model assets missing in APK"
                HinataBlackBoxLogger.record(appContext, "SHERPA_KWS", "ASSETS_MISSING", "assets/kws/* files not bundled")
                HinataVoicePrintEngine.setWakeEngineStatus("Unavailable", "KWS model files missing")
                return false
            }
            stopOrPauseLocked(markPaused = false)
            paused = false
            shouldRun.set(true)
            lastInitError = ""
            currentSourceIndex = 0
            lastStartedAtMs = SystemClock.elapsedRealtime()

            val t = Thread({
                runKwsLoop()
            }, "Hinata-SherpaKWS").apply {
                isDaemon = true
            }
            workerThread = t
            t.start()
            return true
        }
    }

    fun stopOrPause() {
        synchronized(stateLock) {
            stopOrPauseLocked(markPaused = true)
        }
    }

    fun pauseForCommand() = stopOrPause()

    private fun stopOrPauseLocked(markPaused: Boolean) {
        if (markPaused) paused = true
        shouldRun.set(false)
        isActivelyReading.set(false)
        val arToStop = synchronized(audioRecordLock) { activeAudioRecord }
        if (arToStop != null) {
            try {
                if (arToStop.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    arToStop.stop()
                }
            } catch (_: Exception) {}
        }
        val t = workerThread
        if (t != null && t.isAlive && Thread.currentThread() !== t) {
            try { t.interrupt() } catch (_: Exception) {}
            try { t.join(250L) } catch (_: Exception) {}
        }
        workerThread = null
        releaseActiveAudioRecordSafely()
    }

    fun resumeAfterCommand(currentWakeName: String? = null): Boolean {
        if (released) return false
        return start(currentWakeName)
    }

    fun release() {
        synchronized(stateLock) {
            released = true
            stopOrPauseLocked(markPaused = true)
            try {
                spotter?.release()
            } catch (_: Exception) {
            } finally {
                spotter = null
            }
        }
    }

    private fun releaseActiveAudioRecordSafely() {
        synchronized(audioRecordLock) {
            val ar = activeAudioRecord ?: return
            activeAudioRecord = null
            val prevId = activeSessionId
            activeSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
            if (prevId != AudioManager.AUDIO_SESSION_ID_GENERATE) {
                lastClosedSessionId = prevId
            }
            try {
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    ar.stop()
                }
            } catch (_: Exception) {}
            try {
                ar.release()
            } catch (_: Exception) {}
            lastReleasedAtMs = SystemClock.elapsedRealtime()
        }
    }

    private fun ensureSpotterInitialized(): KeywordSpotter? {
        spotter?.let { return it }
        return try {
            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(
                    sampleRate = SAMPLE_RATE,
                    featureDim = 80
                ),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$KWS_ASSET_DIR/encoder.int8.onnx",
                        decoder = "$KWS_ASSET_DIR/decoder.onnx",
                        joiner = "$KWS_ASSET_DIR/joiner.int8.onnx"
                    ),
                    tokens = "$KWS_ASSET_DIR/tokens.txt",
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                ),
                keywordsFile = "$KWS_ASSET_DIR/keywords.txt",
                keywordsScore = 2.0f,
                keywordsThreshold = 0.12f
            )
            val created = KeywordSpotter(assetManager = appContext.assets, config = config)
            synchronized(stateLock) {
                if (released) {
                    try { created.release() } catch (_: Exception) {}
                    return null
                }
                spotter = created
            }
            created
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            lastInitError = msg
            HinataBlackBoxLogger.record(appContext, "SHERPA_KWS", "INIT_ERR", msg)
            HinataVoicePrintEngine.setWakeEngineStatus("Error", "Sherpa KWS init failed: $msg")
            mainHandler.post {
                onErrorOrBlocked?.invoke(msg, false)
            }
            null
        }
    }

    private fun openAudioRecord(preferredSourceIndex: Int = currentSourceIndex): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SAMPLES * 2)
        val bufBytes = max(minBuf, FRAME_SAMPLES * 2 * 4)
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        val order = if (preferredSourceIndex == 1) intArrayOf(1, 0) else intArrayOf(0, 1)
        for (idx in order) {
            try {
                val ar = AudioRecord(
                    sources[idx],
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (ar.state == AudioRecord.STATE_INITIALIZED) {
                    currentSourceIndex = idx
                    return ar
                }
                try { ar.release() } catch (_: Exception) {}
            } catch (_: SecurityException) {
                return null
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun runKwsLoop() {
        val kws = ensureSpotterInitialized()
        if (kws == null) {
            shouldRun.set(false)
            isActivelyReading.set(false)
            return
        }

        var stream: OnlineStream? = null
        var detectedWakeTag: String? = null
        var terminalErrorReason: String? = null

        try {
            stream = kws.createStream()
            try { kws.reset(stream) } catch (_: Exception) {}

            val shortBuf = ShortArray(FRAME_SAMPLES)
            var reopenFailures = 0

            outer@ while (shouldRun.get() && !paused && !released && !Thread.currentThread().isInterrupted) {
                val ar = openAudioRecord(currentSourceIndex)
                if (ar == null) {
                    reopenFailures++
                    isActivelyReading.set(false)
                    if (reopenFailures >= 5) {
                        terminalErrorReason = "AudioRecord unavailable"
                        lastInitError = terminalErrorReason
                        HinataBlackBoxLogger.record(appContext, "SHERPA_KWS", "MIC_OPEN_FAIL", "Could not open AudioRecord after retries")
                        break@outer
                    }
                    try { Thread.sleep(300L) } catch (_: InterruptedException) { break@outer }
                    continue@outer
                }

                var stoppedBeforeStart = false
                synchronized(audioRecordLock) {
                    if (!shouldRun.get() || paused || released) {
                        stoppedBeforeStart = true
                        try { ar.release() } catch (_: Exception) {}
                    } else {
                        activeAudioRecord = ar
                        activeSessionId = ar.audioSessionId
                    }
                }
                if (stoppedBeforeStart) break@outer

                var needsReopen = false
                var reopenDelayMs = 300L

                try {
                    ar.startRecording()
                    if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        throw IllegalStateException("AudioRecord state=${ar.recordingState}")
                    }

                    reopenFailures = 0
                    isActivelyReading.set(true)
                    HinataVoicePrintEngine.setWakeEngineStatus("Standby (Silent KWS)", "")

                    var zeroFrames = 0
                    var uiTick = 0

                    while (shouldRun.get() && !paused && !released && !Thread.currentThread().isInterrupted) {
                        val n = ar.read(shortBuf, 0, FRAME_SAMPLES)
                        if (n < 0) {
                            HinataBlackBoxLogger.record(appContext, "SHERPA_KWS", "READ_RECOVER", "AudioRecord.read returned $n; reopening")
                            needsReopen = true
                            reopenDelayMs = 300L
                            break
                        }
                        if (n == 0) continue

                        framesProcessed.incrementAndGet()
                        uiTick++
                        var peak = 0
                        var sumSq = 0.0
                        for (i in 0 until n) {
                            val s = shortBuf[i].toInt()
                            val a = if (s < 0) -s else s
                            if (a > peak) peak = a
                            sumSq += s.toDouble() * s.toDouble()
                        }

                        if (peak == 0) {
                            zeroFrames++
                            if (currentSourceIndex == 0 && zeroFrames >= 20) {
                                HinataBlackBoxLogger.record(
                                    appContext,
                                    "SHERPA_KWS",
                                    "SRC_FALLBACK_MIC",
                                    "VOICE_RECOGNITION fed 20 zero frames; switching to MIC"
                                )
                                currentSourceIndex = 1
                                needsReopen = true
                                reopenDelayMs = 150L
                                break
                            }
                            if (currentSourceIndex != 0 && zeroFrames >= 50) {
                                HinataBlackBoxLogger.record(
                                    appContext,
                                    "SHERPA_KWS",
                                    "OS_ZERO_MIC",
                                    "MIC fed 50 consecutive zero frames; sleeping 2s and retrying"
                                )
                                HinataVoicePrintEngine.setWakeEngineStatus(
                                    "Paused (OS Mic Block)",
                                    "Background mic silent — auto-retrying..."
                                )
                                mainHandler.post {
                                    onErrorOrBlocked?.invoke("OS blocked background mic", true)
                                }
                                currentSourceIndex = 0
                                needsReopen = true
                                reopenDelayMs = 2000L
                                break
                            }
                            continue
                        } else {
                            zeroFrames = 0
                        }

                        val floatSamples = FloatArray(n)
                        for (i in 0 until n) {
                            floatSamples[i] = shortBuf[i] / 32768.0f
                        }

                        if (uiTick % 3 == 0) {
                            val rms = sqrt(sumSq / n).toFloat()
                            val pct = ((rms / 2600f) * 100f).toInt().coerceIn(0, 100)
                            HinataVoicePrintEngine.updateLiveMicStats(level = pct, engineState = "Standby (Silent KWS)")
                        }

                        stream.acceptWaveform(floatSamples, SAMPLE_RATE)
                        while (kws.isReady(stream)) {
                            kws.decode(stream)
                        }

                        val kw = kws.getResult(stream).keyword.trim()
                        if (kw.isNotEmpty()) {
                            kws.reset(stream)
                            if (matchesSelectedWakeWord(kw, wakeWordName)) {
                                detectedWakeTag = kw
                                shouldRun.set(false)
                                isActivelyReading.set(false)
                                break@outer
                            }
                        }
                    }
                } catch (ex: Exception) {
                    if (shouldRun.get() && !paused && !released) {
                        HinataBlackBoxLogger.record(appContext, "SHERPA_KWS", "READ_EX", ex.message ?: "AudioRecord exception")
                        needsReopen = true
                        reopenDelayMs = 300L
                    }
                } finally {
                    isActivelyReading.set(false)
                    releaseActiveAudioRecordSafely()
                }

                if (needsReopen && shouldRun.get() && !paused && !released) {
                    try { kws.reset(stream) } catch (_: Exception) {}
                    try { Thread.sleep(reopenDelayMs) } catch (_: InterruptedException) { break@outer }
                }
            }
        } finally {
            shouldRun.set(false)
            isActivelyReading.set(false)
            try { stream?.release() } catch (_: Exception) {}
            releaseActiveAudioRecordSafely()
            if (workerThread === Thread.currentThread()) {
                workerThread = null
            }
        }

        val wakeHit = detectedWakeTag
        if (wakeHit != null && !paused && !released) {
            val friendlyName = displayNameForTag(wakeHit, wakeWordName)
            HinataVoicePrintEngine.recordWakeTest(
                heard = friendlyName,
                score = 1.0f,
                voiceMatchUsed = false,
                passed = true
            )
            mainHandler.post {
                onWakeDetected(friendlyName)
            }
            return
        }

        if (terminalErrorReason != null && !paused && !released) {
            HinataVoicePrintEngine.setWakeEngineStatus("Error", "Mic busy ya OS restriction")
            mainHandler.post {
                onErrorOrBlocked?.invoke(terminalErrorReason, false)
            }
        }
    }
}
