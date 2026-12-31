package com.hinata.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight Modular Cognitive Brain Intent Router (v62.1).
 * Uses Gemini structured JSON function calling (`actions` array up to 3 ordered steps) with:
 * - Confidence Gate (`< 0.75` asks clarification instead of acting blindly)
 * - Relational alias resolution via `LucyMemoryGraph` ("mere cousin" -> contact name)
 * - Payment/UPI hard-refusal safety invariant
 * - `x-goog-api-key` HTTP header authentication only (via `HinataAiRouter`)
 */
object LucyBrainEngine {

    private const val MAX_CHAINED_ACTIONS = 3
    const val CONFIDENCE_THRESHOLD = 0.75

    data class StructuredAction(
        val intent: String,
        val targetPerson: String = "",
        val appName: String = "",
        val messageBody: String = "",
        val query: String = "",
        val value: String = "",
        val confidence: Double = 1.0,
        val clarificationQuestion: String = ""
    )

    data class BrainPlanResult(
        val ok: Boolean,
        val actions: List<StructuredAction> = emptyList(),
        val needsClarification: Boolean = false,
        val clarificationText: String = "",
        val modelUsed: String = ""
    )

    private val ALLOWED_INTENTS = setOf(
        "chat",
        "whatsapp_message",
        "phone_call",
        "youtube_play",
        "alarm",
        "timer",
        "toggle_torch",
        "toggle_settings",
        "volume",
        "open_app",
        "camera_vision"
    )

    fun planStructuredActionsBlocking(
        context: Context,
        apiKey: String,
        rawCommand: String,
        recentHistory: String = "",
        activeTopicHint: String = ""
    ): BrainPlanResult {
        val cleanCmd = rawCommand.trim()
        if (cleanCmd.isEmpty()) return BrainPlanResult(ok = false)

        if (CommandParser.isPaymentCommand(cleanCmd)) {
            return BrainPlanResult(
                ok = true,
                needsClarification = true,
                clarificationText = "Safety rule: Payment, UPI ya bank transfer sirf aap khud karein."
            )
        }

        // Fast-path check for learned recurring Hinglish personal shortcuts
        LucyMemoryGraph.findPersonalShortcut(context, cleanCmd)?.let { sc ->
            val scIntent = sc.optString("intent", "")
            if (scIntent in ALLOWED_INTENTS && scIntent != "chat") {
                return BrainPlanResult(
                    ok = true,
                    actions = listOf(
                        StructuredAction(
                            intent = scIntent,
                            targetPerson = sc.optString("target", ""),
                            appName = sc.optString("target", ""),
                            query = sc.optString("value", cleanCmd),
                            value = sc.optString("value", ""),
                            confidence = 0.92
                        )
                    )
                )
            }
        }

        val cleanKey = apiKey.replace(Regex("[\\s'\"]+"), "").trim()
        if (cleanKey.isEmpty()) return BrainPlanResult(ok = false)

        val graphCtx = LucyMemoryGraph.buildCompactPromptContext(context, cleanCmd)
        val topicLine = if (activeTopicHint.isNotBlank()) "ACTIVE TOPIC STACK: $activeTopicHint\n" else ""
        val histLine = if (recentHistory.isNotBlank()) "RECENT CHAT:\n${recentHistory.take(900)}\n" else ""
        val graphLine = if (graphCtx.isNotBlank()) "$graphCtx\n" else ""

        val sysPrompt = buildString {
            append("You are Lucy's Structured Cognitive Brain Intent Router. ")
            append("Parse the user's Hindi/Hinglish/English command into STRICT JSON ONLY matching exact schema: ")
            append("{\"actions\":[{\"intent\":\"chat|whatsapp_message|phone_call|youtube_play|alarm|timer|toggle_torch|toggle_settings|volume|open_app|camera_vision\",")
            append("\"target_person\":null,\"app_name\":null,\"message_body\":null,\"query\":null,\"value\":null,\"confidence\":0.0,\"clarification_question\":null}]}. ")
            append("Support 1 action OR up to 3 sequential safe actions for chained requests (e.g. 'Torch band karo aur subah 6 baje ka alarm lagao'). ")
            append("CONFIDENCE GATE: If target, time, contact, or intent is unclear/ambiguous, set confidence < 0.75 and put a crisp short Hinglish clarification_question! ")
            append("SAFETY: NEVER output actions for payments, UPI, banking, OTPs, or password screens (for those return intent='chat' refusing politely in query). ")
            append("For WhatsApp message_body, always convert Hindi text to natural Roman Hinglish script (never Devanagari). ")
            append("For toggle_torch set value='on'|'off'. For toggle_settings set value='wifi'|'bluetooth'|'dnd_on'|'dnd_off'|'settings'. ")
            append("For alarm set value='HH:MM' 24h format. For timer set value='seconds' (integer string). For volume set value='up|down|full|mute|percent:N|ring:up'. ")
            append("Resolve relations like 'mere cousin' or 'ammi' using PEOPLE GRAPH when available.\n")
            append(graphLine)
            append(topicLine)
            append(histLine)
        }

        val sysInstruction = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
        val contents = JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", cleanCmd))))

        val res = HinataAiRouter.generateContentWithFallback(
            context = context,
            apiKey = cleanKey,
            contents = contents,
            systemInstruction = sysInstruction,
            responseMimeType = "application/json",
            connectTimeoutMs = 12000,
            readTimeoutMs = 12000,
            overallBudgetMs = 20000L,
            useSearchGrounding = false
        )
        if (!res.ok || res.text.isBlank()) return BrainPlanResult(ok = false)

        val cleanedJson = res.text
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return parseActionsJson(cleanedJson, res.modelUsed)
    }

    fun parseActionsJson(rawJson: String, modelUsed: String = ""): BrainPlanResult {
        return try {
            val root = JSONObject(rawJson)
            val arr = root.optJSONArray("actions") ?: return BrainPlanResult(ok = false)
            val out = mutableListOf<StructuredAction>()
            val limit = arr.length().coerceAtMost(MAX_CHAINED_ACTIONS)
            for (i in 0 until limit) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawIntent = obj.optString("intent", "").trim().lowercase()
                if (rawIntent !in ALLOWED_INTENTS) continue
                val conf = obj.optDouble("confidence", 1.0).coerceIn(0.0, 1.0)
                val targetPerson = obj.optString("target_person", "").takeUnless { it == "null" }.orEmpty().trim()
                val appName = obj.optString("app_name", "").takeUnless { it == "null" }.orEmpty().trim()
                val messageBody = obj.optString("message_body", "").takeUnless { it == "null" }.orEmpty().trim()
                val query = obj.optString("query", "").takeUnless { it == "null" }.orEmpty().trim()
                val value = obj.optString("value", "").takeUnless { it == "null" }.orEmpty().trim()
                val clarif = obj.optString("clarification_question", "").takeUnless { it == "null" }.orEmpty().trim()

                val combinedText = "$targetPerson $appName $messageBody $query $value"
                if (CommandParser.isPaymentCommand(combinedText) || AppLauncher.isPaymentOrBankingPackage(appName)) {
                    return BrainPlanResult(
                        ok = true,
                        needsClarification = true,
                        clarificationText = "Safety rule: Payment aur banking apps aap khud handle karein.",
                        modelUsed = modelUsed
                    )
                }

                if (rawIntent != "chat" && conf < CONFIDENCE_THRESHOLD) {
                    val qAsk = clarif.ifBlank { "Thoda clear bolein — kya karna hai?" }
                    return BrainPlanResult(
                        ok = true,
                        needsClarification = true,
                        clarificationText = qAsk,
                        modelUsed = modelUsed
                    )
                }

                out.add(
                    StructuredAction(
                        intent = rawIntent,
                        targetPerson = targetPerson,
                        appName = appName,
                        messageBody = messageBody,
                        query = query,
                        value = value,
                        confidence = conf,
                        clarificationQuestion = clarif
                    )
                )
            }
            if (out.isEmpty()) BrainPlanResult(ok = false, modelUsed = modelUsed)
            else BrainPlanResult(ok = true, actions = out, modelUsed = modelUsed)
        } catch (_: Exception) {
            BrainPlanResult(ok = false, modelUsed = modelUsed)
        }
    }
}
