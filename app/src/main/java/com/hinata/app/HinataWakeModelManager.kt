package com.hinata.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Wake Engine Availability Status (v41.0).
 * Uses Android's built-in SpeechRecognizer (hi-IN) instead of external offline model downloads.
 */
object HinataWakeModelManager {

    private val mainHandler = Handler(Looper.getMainLooper())

    fun isModelReady(context: Context): Boolean {
        return try {
            SpeechRecognizer.isRecognitionAvailable(context.applicationContext)
        } catch (_: Exception) {
            false
        }
    }

    fun getStatusJson(context: Context): JSONObject {
        val ready = isModelReady(context)
        return JSONObject().apply {
            put("ready", ready)
            put("downloading", false)
            put("percent", if (ready) 100 else 0)
            put("error", if (ready) "" else "Device Speech Recognition unavailable")
        }
    }

    fun ensureModelDownloadedAsync(
        context: Context,
        onProgress: ((percent: Int, ready: Boolean, error: String) -> Unit)? = null
    ) {
        val ready = isModelReady(context)
        val err = if (ready) "" else "Device Google Speech service ON karein"
        onProgress?.let { cb ->
            mainHandler.post { cb(if (ready) 100 else 0, ready, err) }
        }
    }
}
