package com.hinata.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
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

    private const val MAX_STEPS = 5
    private val routerExecutor = Executors.newFixedThreadPool(2)

    fun routePlanAsync(
        apiKey: String,
        userCommand: String,
        foregroundPkg: String,
        memorySummary: String,
        inGame: Boolean = false,
        context: Context? = null,
        conversationHistory: String = "",
        onResult: (AgentPlan?) -> Unit
    ) {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            onResult(null)
            return
        }
        routerExecutor.execute {
            val plan = routePlanBlocking(context, key, userCommand, foregroundPkg, memorySummary, inGame, conversationHistory)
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
            step.action == "perform_back" ||
            step.action == "click_text" ||
            step.action == "type_text" ||
            step.action == "find_replace_text"
        return CommandParser.isPaymentCommand(combined) ||
            (gestureOrSearch && AppLauncher.isPaymentOrBankingPackage(step.appName))
    }

    private fun routePlanBlocking(
        context: Context?,
        apiKey: String,
        userCommand: String,
        foregroundPkg: String,
        memorySummary: String,
        inGame: Boolean,
        conversationHistory: String = ""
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

        val graphLine = if (context != null) {
            val g = LucyMemoryGraph.buildCompactPromptContext(context, userCommand)
            if (g.isNotBlank()) "$g\n" else ""
        } else ""
        val memLine = if (memorySummary.isNotBlank()) "USER SAVED MEMORIES (always recall accurately if asked):\n$memorySummary\n" else ""
        val histLine = if (conversationHistory.isNotBlank()) {
            "RECENT BUBBLE CONTEXT (use when user asks follow-up questions like 'iske baare mein aur batao', 'aur details do', 'next step', 'why'; if user starts a new topic, answer freshly):\n$conversationHistory\n"
        } else ""
        val liveNewsCtx = ""
        val gameLine = if (inGame) {
            "GAME-SAFE MODE ACTIVE (user is playing a game): NEVER use full-screen open_app, google_search, swipe_up_scroll, swipe_down_scroll, or click_text. Use set_alarm/set_reminder (background), play_mini_youtube (floating mini window), save_daily_journal (background note), check_weather, check_mood, save_memory, or answer_only so the user stays inside the game!"
        } else {
            "If user asks for small/mini window YouTube playback, use play_mini_youtube. For Instagram Reels / YouTube Shorts / Chrome scrolling, use swipe_up_scroll (next reel / scroll down), swipe_down_scroll (previous reel / scroll up), or auto_scroll. Inside YouTube, use youtube_seek ('forward'/'backward'), click_text (button label), or youtube_next_prev."
        }
        val isWarmCompanion = context?.applicationContext
            ?.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            ?.getBoolean("warm_companion_mode", true) == true
        val companionLine = if (isWarmCompanion) {
            "GIRLFRIEND MODE ACTIVE: Respond in warm, lightly playful, confident Indian Hinglish with strictly feminine Hindi grammar ('soch rahi hoon', 'karungi', 'sun rahi hoon') — reciprocate affectionate words ('baby', 'jaan') naturally instead of stiff friend-zone lines. Never repeat the same closing question template or loop words like 'chill'/'aaram se', keep replies crisp (1-3 varied sentences), and NEVER pretend to physically make/bring tea/food or invent unmentioned backstory. Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9). "
        } else {
            "ONLINE PRO MODE ACTIVE: Lead immediately with the direct answer in 1-2 crisp sentences, ZERO filler intros or extra chatter, stay 100% on topic. Strictly feminine Hindi grammar, zero fake physical actions. Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9). "
        }
        val sysPrompt = "You are Lucy's Multi-Step Android Agent Planner. $companionLine" +
            "Current open app package: '$foregroundPkg'. $graphLine$memLine$histLine$gameLine " +
            "Convert the user's Hindi/Hinglish/English command into EXACTLY ONE JSON object with NO markdown, NO extra text: " +
            "{\"steps\":[{\"action\":\"...\",\"app_name\":\"\",\"query\":\"\",\"task\":\"\",\"when_text\":\"\",\"target\":\"\",\"reply_hinglish\":\"\"}],\"summary_hinglish\":\"\"}. " +
            "Use 1 step for simple commands, or 2 to 5 ordered steps for multi-task commands (example: set_alarm + play_mini_youtube + save_daily_journal + check_weather + check_mood). Never exceed 5 steps. " +
            "Allowed actions: camera_vision, universal_sleep_timer, cancel_sleep_timer, read_notifications, reply_notification, toggle_flashlight, take_screenshot, adjust_volume, toggle_dnd, open_wifi_panel, open_bluetooth_settings, battery_status, jarvis_protocol, jarvis_hud, jarvis_screen_scan, deep_link_teleport, translate_screen, open_doc_reader, share_last_screenshot, share_location, open_notifications, open_quick_settings, youtube_seek, youtube_next_prev, auto_scroll, click_text, return_to_hinata, swipe_up_scroll, swipe_down_scroll, perform_back, perform_home, perform_recents, toggle_media_play_pause, good_night_routine, focus_mode_routine, play_local_music, stop_local_music, next_local_music, prev_local_music, check_live_time, set_alarm, set_reminder, list_reminders, delete_reminder, play_mini_youtube, close_mini_player, save_daily_journal, check_weather, check_mood, open_app, open_notes, search_in_app, call_contact, copy_number, create_note, search_photos, save_memory, search_memory, delete_memory, google_search, answer_only. " +
            "SAFETY: Never automate payments, UPI, or bank transfers; for any payment request return a single step with action='answer_only' and a polite refusal in reply_hinglish. " +
            "LIVE NEWS & FACT-CHECK RULE: When the user asks about news, rumors, sports/IPL, current events, prices, or launches, NEVER deflect by asking 'aapne kahan dekha?' or asking user to verify. Always return 1 step with action='answer_only' and answer DIRECTLY first in 2-3 short Roman Hinglish sentences using the supplied [LIVE PUBLIC NEWS CONTEXT] (citing news source & date naturally, or stating clearly that no credible news report confirms the claim). " +
            "Order background steps (set_alarm, set_reminder, save_daily_journal, save_memory, check_weather, check_mood) smoothly alongside play_mini_youtube. " +
            "For casual questions or short facts, return 1 step with action='answer_only' and a crisp 1 to 3 sentence natural Roman Hinglish reply_hinglish grounded strictly in real facts and Lucy's real features (never ramble, never use stiff servant intros like 'Ji Sir!', or invent unrequested instructions)."

        val sysInstruction = JSONObject().apply {
            put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
        }
        val userPayloadText = if (liveNewsCtx.isNotEmpty()) {
            "$liveNewsCtx\n\nCommand: $userCommand"
        } else {
            "Command: $userCommand"
        }
        val contents = JSONArray().put(JSONObject().apply {
            put("parts", JSONArray().put(JSONObject().put("text", userPayloadText)))
        })

        val res = HinataAiRouter.generateContentWithFallback(
            context = context,
            apiKey = apiKey,
            contents = contents,
            systemInstruction = sysInstruction,
            responseMimeType = "application/json",
            connectTimeoutMs = 12000,
            readTimeoutMs = 12000,
            overallBudgetMs = 24000L
        )
        if (!res.ok) return null
        val cleanJson = res.text
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (cleanJson.startsWith("{")) {
            try {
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
            } catch (_: Exception) {}
        }
        return null
    }
}
