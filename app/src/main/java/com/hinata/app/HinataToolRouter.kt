package com.hinata.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class ToolDecision(
    val action: String,
    val appName: String = "",
    val query: String = "",
    val task: String = "",
    val whenText: String = "",
    val target: String = "",
    val replyHinglish: String = ""
)

data class AgentPlan(
    val steps: List<ToolDecision>,
    val summaryHinglish: String = ""
)

object HinataToolRouter {

    private val MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-3.1-flash-lite",
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash"
    )
    private const val MAX_STEPS = 5
    private val routerExecutor = Executors.newFixedThreadPool(2)

    fun routePlanAsync(
        apiKey: String,
        userCommand: String,
        foregroundPkg: String,
        memorySummary: String,
        inGame: Boolean = false,
        onResult: (AgentPlan?) -> Unit
    ) {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            onResult(null)
            return
        }
        routerExecutor.execute {
            val plan = routePlanBlocking(key, userCommand, foregroundPkg, memorySummary, inGame)
            onResult(plan)
        }
    }

    private fun parseDecisionObj(obj: JSONObject): ToolDecision? {
        val act = obj.optString("action", "").trim()
        if (act.isEmpty()) return null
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

    private fun isUnsafeStep(step: ToolDecision): Boolean {
        val combined = "${step.action} ${step.appName} ${step.query} ${step.task} ${step.target}".lowercase()
        val gestureOrSearch = step.action == "search_in_app" ||
            step.action == "swipe_up_scroll" ||
            step.action == "swipe_down_scroll" ||
            step.action == "perform_back"
        return CommandParser.isPaymentCommand(combined) ||
            (gestureOrSearch && AppLauncher.isPaymentOrBankingPackage(step.appName))
    }

    private fun routePlanBlocking(
        apiKey: String,
        userCommand: String,
        foregroundPkg: String,
        memorySummary: String,
        inGame: Boolean
    ): AgentPlan? {
        if (CommandParser.isPaymentCommand(userCommand)) {
            return AgentPlan(
                steps = listOf(
                    ToolDecision(
                        action = "answer_only",
                        replyHinglish = "Safety rule: Payment ya bank transfer sirf aap khud karein."
                    )
                ),
                summaryHinglish = "Safety rule: Payment sirf aap khud karein."
            )
        }

        val memLine = if (memorySummary.isNotBlank()) "User memories: $memorySummary." else ""
        val gameLine = if (inGame) {
            "GAME-SAFE MODE ACTIVE (user is playing a game): NEVER use full-screen open_app, google_search, swipe_up_scroll, or swipe_down_scroll. Use set_alarm/set_reminder (background), play_mini_youtube (floating mini window), save_daily_journal (background note), check_weather, check_mood, save_memory, or answer_only so the user stays inside the game!"
        } else {
            "If user asks for small/mini window YouTube playback, use play_mini_youtube. For Instagram Reels / YouTube Shorts / Chrome scrolling, use swipe_up_scroll (next reel / scroll down) or swipe_down_scroll (previous reel / scroll up)."
        }
        val sysPrompt = "You are Hinata AI's Multi-Step Android Agent Planner. " +
            "Current open app package: '$foregroundPkg'. $memLine $gameLine " +
            "Convert the user's Hindi/Hinglish/English command into EXACTLY ONE JSON object with NO markdown, NO extra text: " +
            "{\"steps\":[{\"action\":\"...\",\"app_name\":\"\",\"query\":\"\",\"task\":\"\",\"when_text\":\"\",\"target\":\"\",\"reply_hinglish\":\"\"}],\"summary_hinglish\":\"\"}. " +
            "Use 1 step for simple commands, or 2 to 5 ordered steps for multi-task commands (example: set_alarm + play_mini_youtube + save_daily_journal + check_weather + check_mood). Never exceed 5 steps. " +
            "Allowed actions: camera_vision, universal_sleep_timer, cancel_sleep_timer, read_notifications, reply_notification, toggle_flashlight, take_screenshot, adjust_volume, toggle_dnd, open_wifi_panel, open_bluetooth_settings, battery_status, translate_screen, open_doc_reader, share_last_screenshot, share_location, return_to_hinata, swipe_up_scroll, swipe_down_scroll, perform_back, perform_home, toggle_media_play_pause, good_night_routine, focus_mode_routine, play_local_music, stop_local_music, next_local_music, prev_local_music, check_live_time, set_alarm, set_reminder, list_reminders, delete_reminder, play_mini_youtube, close_mini_player, save_daily_journal, check_weather, check_mood, open_app, open_notes, search_in_app, call_contact, copy_number, create_note, search_photos, save_memory, search_memory, delete_memory, google_search, answer_only. " +
            "SAFETY: Never automate payments, UPI, or bank transfers; for any payment request return a single step with action='answer_only' and a polite refusal in reply_hinglish. " +
            "Order background steps (set_alarm, set_reminder, save_daily_journal, save_memory, check_weather, check_mood) smoothly alongside play_mini_youtube. " +
            "For casual questions or short facts, return 1 step with action='answer_only' and a short 1-line Roman Hinglish reply_hinglish."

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
                        put("responseMimeType", "application/json")
                        when {
                            model.contains("gemini-3") || model.contains("gemini-4") -> {
                                put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                            }
                            model.contains("2.5") -> {
                                put("temperature", 0.1)
                                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                            }
                            else -> {
                                put("temperature", 0.1)
                            }
                        }
                    })
                }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                val respCode = conn.responseCode
                if (respCode in 200..299) {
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
                        val root = JSONObject(cleanJson)
                        val summary = root.optString("summary_hinglish", "").trim()
                        val stepsOut = mutableListOf<ToolDecision>()
                        val arr = root.optJSONArray("steps")
                        if (arr != null && arr.length() > 0) {
                            val lim = arr.length().coerceAtMost(MAX_STEPS)
                            for (i in 0 until lim) {
                                val stepObj = arr.optJSONObject(i) ?: continue
                                val parsed = parseDecisionObj(stepObj) ?: continue
                                if (isUnsafeStep(parsed)) {
                                    return AgentPlan(
                                        steps = listOf(
                                            ToolDecision(
                                                action = "answer_only",
                                                replyHinglish = "Safety rule: Payment ya bank transfer sirf aap khud karein."
                                            )
                                        ),
                                        summaryHinglish = "Safety rule: Payment sirf aap khud karein."
                                    )
                                }
                                stepsOut.add(parsed)
                            }
                        } else {
                            val single = parseDecisionObj(root)
                            if (single != null) {
                                if (isUnsafeStep(single)) {
                                    return AgentPlan(
                                        steps = listOf(
                                            ToolDecision(
                                                action = "answer_only",
                                                replyHinglish = "Safety rule: Payment ya bank transfer sirf aap khud karein."
                                            )
                                        )
                                    )
                                }
                                stepsOut.add(single)
                            }
                        }
                        if (stepsOut.isNotEmpty()) {
                            return AgentPlan(steps = stepsOut, summaryHinglish = summary)
                        }
                    }
                } else if (respCode == 401 || respCode == 403 || respCode == 429) {
                    break
                }
            } catch (_: Exception) {}
        }
        return null
    }
}
