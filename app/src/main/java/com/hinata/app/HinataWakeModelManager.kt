package com.hinata.app

import android.content.Context
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Wake Engine Availability Status.
 * Passive background wake uses Sherpa-ONNX KWS (100% silent offline AudioRecord),
 * while post-wake command capture uses single-shot Android SpeechRecognizer.
 */
object HinataWakeModelManager {

    fun isModelReady(context: Context): Boolean {
        return try {
            SherpaWakeEngine.areModelAssetsPresent(context)
        } catch (_: Exception) {
            false
        }
    }

    fun getStatusJson(context: Context): JSONObject {
        val kwsReady = isModelReady(context)
        val speechOk = try {
            SpeechRecognizer.isRecognitionAvailable(context.applicationContext)
        } catch (_: Exception) {
            false
        }
        val err = when {
            !kwsReady -> "Sherpa-ONNX KWS model files missing in APK"
            !speechOk -> "Device Speech Recognition unavailable for command capture"
            else -> ""
        }
        return JSONObject().apply {
            put("ready", kwsReady)
            put("kwsAssetsReady", kwsReady)
            put("speechAvailable", speechOk)
            put("engineName", "Sherpa-ONNX KWS (Silent Offline)")
            put("downloading", false)
            put("percent", if (kwsReady) 100 else 0)
            put("error", err)
        }
    }
}
