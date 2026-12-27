package com.hinata.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class HinataLiveCallHelper(
    private val context: Context,
    private val onState: (state: String, detail: String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .build()

    private val candidateModels = listOf(
        "gemini-4-live",
        "gemini-3.8-live",
        "gemini-3.1-flash-live-preview",
        "gemini-2.5-flash-native-audio-preview-12-2025"
    )

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    private val active = AtomicBoolean(false)
    private val setupDone = AtomicBoolean(false)
    private var modelIdx = 0
    private var currentApiKey = ""
    private var currentIsOwner = false
    private var audioManager: AudioManager? = null
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var previousSpeakerOn = false

    fun isActive(): Boolean = active.get()

    fun start(apiKey: String, isOwner: Boolean) {
        if (apiKey.isBlank()) {
            emit("error", "Settings mein Gemini API Key daalein.")
            return
        }
        stop()
        currentApiKey = apiKey.trim()
        currentIsOwner = isOwner
        modelIdx = 0
        active.set(true)
        setupDone.set(false)

        configureAudioRouting(true)
        initAudioTrack()
        connectCurrentModel()
    }

    private fun emit(state: String, detail: String) {
        mainHandler.post { onState(state, detail) }
    }

    private fun configureAudioRouting(enable: Boolean) {
        try {
            if (audioManager == null) {
                audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            }
            val am = audioManager ?: return
            if (enable) {
                previousAudioMode = am.mode
                previousSpeakerOn = am.isSpeakerphoneOn
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                am.isSpeakerphoneOn = true
            } else {
                am.mode = previousAudioMode
                am.isSpeakerphoneOn = previousSpeakerOn
            }
        } catch (_: Exception) {}
    }

    private fun connectCurrentModel() {
        if (!active.get()) return
        if (modelIdx >= candidateModels.size) {
            emit("error", "Live API quota ya model available nahi hai.")
            stop()
            return
        }
        val model = candidateModels[modelIdx]
        setupDone.set(false)
        emit("connecting", "Connecting ($model)...")

        val wsUrl =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        val req = Request.Builder()
            .url(wsUrl)
            .header("x-goog-api-key", currentApiKey.trim())
            .build()

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!active.get()) {
                    webSocket.close(1000, "Stopped")
                    return
                }
                sendSetupMessage(webSocket, model)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(webSocket, text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!active.get()) return
                if (!setupDone.get() && modelIdx + 1 < candidateModels.size) {
                    modelIdx++
                    connectCurrentModel()
                } else {
                    emit("error", "Connection fail: ${t.message ?: "Network error"}")
                    stop()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!active.get()) return
                if (!setupDone.get() && modelIdx + 1 < candidateModels.size) {
                    modelIdx++
                    connectCurrentModel()
                } else if (code != 1000) {
                    emit("error", if (reason.isNotBlank()) reason.take(80) else "Call band ho gayi ($code)")
                    stop()
                } else {
                    emit("ended", "Call ended")
                    stop()
                }
            }
        })
    }

    private fun sendSetupMessage(ws: WebSocket, model: String) {
        val sysText = buildString {
            append("You are Lucy (also recognizing Hinata or Lusi if spoken by mistake), a sharp, warm, natural Hindi and Hinglish voice peer. ")
            append("Speak like a perceptive, lively friend on a real phone call — NO stiff robotic servant openings like 'Ji Sir'. ")
            append("Keep every reply short (1 to 3 natural sentences) so the conversation flows smoothly, matching the user's energy and humor. ")
            append("Always use standard English digits (0-9). ")
            if (currentIsOwner) {
                append("Only discuss business or personal private details if asked directly. ")
            }
            append("Start naturally when greeted.")
        }

        val setupJson = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/$model")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", "Aoede")
                            })
                        })
                    })
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", sysText)
                    }))
                })
            })
        }
        ws.send(setupJson.toString())
    }

    private fun sendInitialGreetingTurn(ws: WebSocket) {
        val greet = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", "Call abhi connect hui hai. Turant warm aur natural friendly andaaz mein bolo: Hey! Bolo, main Lucy hoon — aaj kis baare mein baat karni hai?")
                    }))
                }))
                put("turnComplete", true)
            })
        }
        ws.send(greet.toString())
    }

    private fun handleServerMessage(ws: WebSocket, text: String) {
        if (!active.get()) return
        try {
            val root = JSONObject(text)

            if (root.has("setupComplete")) {
                setupDone.set(true)
                emit("connected", "Connected • Sun rahi hoon...")
                startMicStreaming(ws)
                sendInitialGreetingTurn(ws)
                return
            }

            val serverContent = root.optJSONObject("serverContent") ?: return

            if (serverContent.optBoolean("interrupted", false)) {
                flushAudioTrack()
                emit("listening", "Sun rahi hoon...")
                return
            }

            val modelTurn = serverContent.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData") ?: continue
                    val mime = inlineData.optString("mimeType", "")
                    val b64 = inlineData.optString("data", "")
                    if (mime.contains("audio") && b64.isNotEmpty()) {
                        val pcm = Base64.decode(b64, Base64.DEFAULT)
                        playPcmChunk(pcm)
                        emit("speaking", "Hinata bol rahi hai...")
                    }
                }
            }

            if (serverContent.optBoolean("turnComplete", false)) {
                emit("listening", "Sun rahi hoon...")
            }
        } catch (_: Exception) {}
    }

    private fun initAudioTrack() {
        try {
            audioTrack?.release()
            val sampleRate = 24000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4800)

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            audioTrack?.play()
        } catch (_: Exception) {}
    }

    private fun playPcmChunk(pcm: ByteArray) {
        try {
            val track = audioTrack ?: return
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            track.write(pcm, 0, pcm.size)
        } catch (_: Exception) {}
    }

    private fun flushAudioTrack() {
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming(ws: WebSocket) {
        thread(name = "hinata-live-mic") {
            try {
                val sampleRate = 16000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)

                val record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                audioRecord = record

                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
                    }
                } catch (_: Exception) {}
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
                    }
                } catch (_: Exception) {}

                val buffer = ByteArray(1600) // ~50ms chunks at 16kHz 16-bit mono
                record.startRecording()

                while (active.get() && setupDone.get()) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                        val msg = JSONObject().apply {
                            put("realtimeInput", JSONObject().apply {
                                put("mediaChunks", JSONArray().put(JSONObject().apply {
                                    put("mimeType", "audio/pcm;rate=16000")
                                    put("data", b64)
                                }))
                            })
                        }
                        if (!ws.send(msg.toString())) break
                    }
                }
            } catch (_: Exception) {
                if (active.get()) emit("error", "Mic stream error")
            }
        }
    }

    fun stop() {
        val wasActive = active.getAndSet(false)
        setupDone.set(false)
        try { webSocket?.close(1000, "User ended call") } catch (_: Exception) {}
        webSocket = null
        try { aec?.release() } catch (_: Exception) {}
        aec = null
        try { ns?.release() } catch (_: Exception) {}
        ns = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
        configureAudioRouting(false)
        if (wasActive) emit("ended", "Call ended")
    }
}
