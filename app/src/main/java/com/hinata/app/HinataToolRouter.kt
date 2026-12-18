package com.hinata.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

data class ToolDecision(
    val action: String,
    val appName: String = "",
    val query: String = "",
    val task: String = "",
    val whenText: String = "",
    val target: String = "",
    val replyHinglish: String = ""
)

object HinataToolRouter {

    private val MODELS = listOf("gemini-2.5-flash", "gemini-2.5-flash-lite")

    fun routeAsync(
        apiKey: String,
        userCommand: String,
        foregroundPkg: String,
        memorySummary: String,
        onResult: (ToolDecision?) -> Unit
    ) {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            onResult(null)
            return
        }
        thread {
            val decision = routeBlocking(key, userCommand, foregroundPkg, memorySummary)
            onResult(decision)
        }
    }

    private fun routeBlocking(
        apiKey: String,
        userCommand: String,
        foregroundPkg: String,
        memorySummary: String
    ): ToolDecision? {
        val memLine = if (memorySummary.isNotBlank()) "User memories: $memorySummary." else ""
        val sysPrompt = "You are Hinata AI's smart action router on Android. " +
            "Current open app package: '$foregroundPkg'. $memLine " +
            "Convert the user's Hindi/Hinglish/English command into EXACTLY ONE JSON object with NO markdown, NO extra text: " +
            "{\"action\":\"...\",\"app_name\":\"\",\"query\":\"\",\"task\":\"\",\"when_text\":\"\",\"target\":\"\",\"reply_hinglish\":\"\"}. " +
            "Allowed actions: open_app, search_in_app, set_reminder, list_reminders, delete_reminder, call_contact, copy_number, create_note, search_photos, save_memory, google_search, answer_only. " +
            "SAFETY: Never automate payments or bank transfers; for payment requests return action='answer_only' with a polite refusal in reply_hinglish. " +
            "For casual questions or short facts, return action='answer_only' with a short 1-line Roman Hinglish reply_hinglish."

        val userPrompt = "Command: $userCommand"

        for (model in MODELS) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 5000
                    readTimeout = 8000
                    doOutput = true
                }
                val body = JSONObject().apply {
                    put("system_instruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
                    })
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.1)
                        put("responseMimeType", "application/json")
                    })
                }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                if (conn.responseCode in 200..299) {
                    val resp = conn.inputStream.bufferedReader().readText()
                    val text = JSONObject(resp)
                        .optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text", "")
                        ?.trim()
                        .orEmpty()
                    val cleanJson = text
                        .removePrefix("```json")
                        .removePrefix("```")
                        .removeSuffix("```")
                        .trim()
                    if (cleanJson.startsWith("{")) {
                        val obj = JSONObject(cleanJson)
                        val act = obj.optString("action", "").trim()
                        if (act.isNotEmpty()) {
                            return ToolDecision(
                                action = act,
                                appName = obj.optString("app_name", "").trim(),
                                query = obj.optString("query", "").trim(),
                                task = obj.optString("task", "").trim(),
                                whenText = obj.optString("when_text", "").trim(),
                                target = obj.optString("target", "").trim(),
                                replyHinglish = obj.optString("reply_hinglish", "").trim()
                            )
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return null
    }
}
