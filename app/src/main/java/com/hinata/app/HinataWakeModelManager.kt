package com.hinata.app

import android.content.Context
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Speech Wake Engine Availability Status.
 * Uses Android's built-in SpeechRecognizer (hi-IN) instead of external offline model downloads.
 */
object HinataWakeModelManager {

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
}
