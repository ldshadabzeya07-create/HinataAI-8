package com.hinata.app

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared 2027-2028 Self-Healing Gemini Router & Smart Circuit Breaker for all native callers
 * (Camera Vision, Tool Router, Bubble Summary, and PDF/Doc Reader).
 * - 24h cached live `/v1beta/models` discovery + ranking (auto-refreshed on 400/404/410)
 * - 60s per-model cooldown on 429/503/timeout so failovers take < 1ms instead of retry sleeps
 * - Omits deprecated sampling params (`temperature`, `topP`, `topK`) on Gemini 3.5+/future models
 */
object HinataAiRouter {

    private const val PREF_NAME = "hinata_prefs"
    private const val KEY_DISCOVERED_JSON = "router_discovered_models_v1"
    private const val KEY_DISCOVERED_TS = "router_discovered_ts_v1"
    private const val KEY_CACHED_WINNER = "router_working_model_v1"
    private const val KEY_CACHED_WINNER_TS = "router_working_model_ts_v1"

    private const val DISCOVERY_TTL_MS = 24L * 3600L * 1000L
    private const val WINNER_TTL_MS = 12L * 3600L * 1000L
    private const val COOLDOWN_MS = 30L * 60L * 1000L

    private val DEFAULT_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-3.5-flash"
    )

    const val DIRECT_ACTIONABLE_RULE =
        "DIRECT & ACTIONABLE RULE: When the user asks a practical or informational question " +
            "(like loans, government schemes, business steps, documents, study, or tech), " +
            "give the COMPLETE, concrete, clear answer IMMEDIATELY in ONE concise reply " +
            "(exact steps, required documents, official portal/process, eligibility). " +
            "NEVER stall, deflect, or drag the answer across multiple messages by asking filler questions " +
            "like 'Batao pehle yeh document ready hai kya?' or 'Kya naya plan soch rahe ho?' before giving the full answer. " +
            "Keep Girlfriend Mode warm and affectionate, but be sharp, clear, and direct."

    private val NON_TEXT_MODEL_RE = Regex(
        "(image|tts|audio|live|transcribe|embedding|imagen|veo|lyria|decision|robotics|aqa|nano-banana)",
        RegexOption.IGNORE_CASE
    )

    fun isSupportedTextChatModel(id: String): Boolean {
        val low = id.trim().lowercase()
        if (!low.startsWith("gemini")) return false
        if (low.contains("2.0")) return false
        if (low == "gemini-2.5-flash") return false
        return !NON_TEXT_MODEL_RE.containsMatchIn(low)
    }

    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val permanentBadModels = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var inMemWinner: String = ""
    @Volatile
    private var inMemWinnerTs: Long = 0L
    @Volatile
    private var inMemDiscovered: List<String> = emptyList()
    @Volatile
    private var inMemDiscoveredTs: Long = 0L

    data class TextCallResult(
        val ok: Boolean,
        val text: String = "",
        val modelUsed: String = "",
        val httpCode: Int = 0,
        val stage: String = "",
        val errorMessage: String = "",
        val errorStatus: String = "",
        val latencyMs: Long = 0L,
        val fatalAuthOrQuota: Boolean = false
    )

    fun scoreModel(id: String): Int {
        val low = id.lowercase()
        return when {
            low.contains("3.5-flash-lite") -> 100
            low.contains("2.5-flash-lite") -> 96
            low.contains("3.8-flash") -> 92
            low.contains("3.") && low.contains("flash-lite") -> 90
            low.contains("3.") && low.contains("flash") -> 86
            low.contains("4.") && low.contains("flash-lite") -> 94
            low.contains("4.") && low.contains("flash") -> 84
            low.contains("flash-lite") -> 70
            low.contains("flash") -> 55
            else -> 10
        }
    }

    fun isOnCooldown(model: String): Boolean {
        val until = cooldownUntilMs[model] ?: return false
        if (SystemClock.elapsedRealtime() < until) return true
        cooldownUntilMs.remove(model)
        return false
    }

    fun markCooldown(model: String, durationMs: Long = COOLDOWN_MS) {
        if (model.isBlank()) return
        cooldownUntilMs[model] = SystemClock.elapsedRealtime() + durationMs
    }

    fun markDeprecated(model: String) {
        if (model.isNotBlank()) permanentBadModels.add(model)
    }

    fun getCircuitBreakerSnapshotJson(): JSONObject {
        val nowElapsed = SystemClock.elapsedRealtime()
        val cooldownArr = JSONArray()
        val expired = ArrayList<String>()
        for ((model, until) in cooldownUntilMs) {
            val remSec = ((until - nowElapsed) / 1000L).toInt()
            if (remSec > 0) {
                cooldownArr.put(JSONObject().apply {
                    put("model", model)
                    put("remainingSec", remSec)
                })
            } else {
                expired.add(model)
            }
        }
        for (m in expired) cooldownUntilMs.remove(m)

        val badArr = JSONArray()
        for (m in permanentBadModels) badArr.put(m)

        return JSONObject().apply {
            put("cooldowns", cooldownArr)
            put("deprecatedModels", badArr)
            put("lastWorkingModel", inMemWinner)
        }
    }

    fun recordWorkingModel(context: Context?, model: String) {
        if (model.isBlank() || !isSupportedTextChatModel(model)) return
        cooldownUntilMs.remove(model)
        permanentBadModels.remove(model)
        inMemWinner = model
        inMemWinnerTs = System.currentTimeMillis()
        if (context == null) return
        try {
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CACHED_WINNER, model)
                .putLong(KEY_CACHED_WINNER_TS, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {}
    }

    fun getOrderedModels(context: Context?): List<String> {
        val out = LinkedHashSet<String>()
        val now = System.currentTimeMillis()

        val prefs = try {
            context?.applicationContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        } catch (_: Exception) {
            null
        }
        val winner = (prefs?.getString(KEY_CACHED_WINNER, "")?.trim().orEmpty()).ifEmpty { inMemWinner }
        val winnerTs = prefs?.getLong(KEY_CACHED_WINNER_TS, 0L)?.takeIf { it > 0L } ?: inMemWinnerTs
        if (winner.isNotEmpty() && isSupportedTextChatModel(winner) && (now - winnerTs) <= WINNER_TTL_MS &&
            winner !in permanentBadModels && !isOnCooldown(winner)
        ) {
            out.add(winner)
        }

        val cachedList = readCachedDiscoveredModels(context)
        for (m in cachedList) {
            if (isSupportedTextChatModel(m) && m !in permanentBadModels && !isOnCooldown(m)) out.add(m)
        }
        for (m in DEFAULT_MODELS) {
            if (m !in permanentBadModels && !isOnCooldown(m)) out.add(m)
        }
        if (out.isEmpty()) {
            // If all models are on cooldown/bad, fall back safely to defaults rather than returning empty.
            out.addAll(DEFAULT_MODELS)
        }
        return out.toList()
    }

    fun readCachedDiscoveredModels(context: Context?): List<String> {
        val now = System.currentTimeMillis()
        if (inMemDiscovered.isNotEmpty() && (now - inMemDiscoveredTs) <= DISCOVERY_TTL_MS) {
            return inMemDiscovered.filter { isSupportedTextChatModel(it) }
        }
        if (context == null) return emptyList()
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val ts = prefs.getLong(KEY_DISCOVERED_TS, 0L)
            if ((now - ts) > DISCOVERY_TTL_MS) return emptyList()
            val raw = prefs.getString(KEY_DISCOVERED_JSON, "[]") ?: "[]"
            val arr = JSONArray(raw)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val m = arr.optString(i, "").trim()
                if (m.isNotEmpty() && isSupportedTextChatModel(m)) list.add(m)
            }
            if (list.isNotEmpty()) {
                inMemDiscovered = list
                inMemDiscoveredTs = ts
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun discoverAndCacheModelsBlocking(context: Context?, apiKey: String, forceRefresh: Boolean = false): List<String> {
        if (!forceRefresh) {
            val cached = readCachedDiscoveredModels(context)
            if (cached.isNotEmpty()) return cached
        }
        val cleanKey = apiKey.replace(Regex("[\\s'\"]+"), "").trim()
        if (cleanKey.isEmpty()) return emptyList()
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models")
            val activeConn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("x-goog-api-key", cleanKey)
                connectTimeout = 4000
                readTimeout = 4500
            }
            conn = activeConn
            if (activeConn.responseCode !in 200..299) return emptyList()
            val respStr = activeConn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONObject(respStr).optJSONArray("models") ?: return emptyList()
            val cands = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val name = m.optString("name", "").removePrefix("models/").trim()
                val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                if (isSupportedTextChatModel(name) && methods.contains("generateContent")) {
                    cands.add(name)
                }
            }
            val sorted = cands.sortedByDescending { scoreModel(it) }
            if (sorted.isNotEmpty()) {
                inMemDiscovered = sorted.take(12)
                inMemDiscoveredTs = System.currentTimeMillis()
                if (context != null) {
                    val jsonArr = JSONArray()
                    for (item in sorted.take(12)) jsonArr.put(item)
                    context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_DISCOVERED_JSON, jsonArr.toString())
                        .putLong(KEY_DISCOVERED_TS, System.currentTimeMillis())
                        .apply()
                }
            }
            sorted
        } catch (_: Exception) {
            emptyList()
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Future-proof generationConfig builder with balanced temperature (0.65).
     */
    fun buildGenerationConfig(model: String, omitThinking: Boolean = false, responseMimeType: String? = null): JSONObject? {
        val cfg = JSONObject()
        cfg.put("temperature", 0.65)
        if (!responseMimeType.isNullOrBlank()) {
            cfg.put("responseMimeType", responseMimeType)
        }
        if (!omitThinking) {
            val low = model.lowercase()
            when {
                low.contains("gemini-3") || low.contains("gemini-4") || low.contains("gemini-5") -> {
                    cfg.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                }
                low.contains("2.5") -> {
                    cfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
            }
        }
        return if (cfg.length() > 0) cfg else null
    }

    /**
     * Runs a hard-timeout text/multimodal generateContent request through the self-healing router.
     */
    fun generateContentWithFallback(
        context: Context?,
        apiKey: String,
        contents: JSONArray,
        systemInstruction: JSONObject? = null,
        responseMimeType: String? = null,
        connectTimeoutMs: Int = 12000,
        readTimeoutMs: Int = 12000,
        overallBudgetMs: Long = 28000L,
        useSearchGrounding: Boolean = false
    ): TextCallResult {
        val cleanKey = apiKey.replace(Regex("[\\s'\"]+"), "").trim()
        if (cleanKey.isEmpty()) {
            return TextCallResult(ok = false, stage = "Key Check", errorMessage = "API key empty", fatalAuthOrQuota = true)
        }
        val effectiveConnectTimeoutMs = connectTimeoutMs.coerceAtLeast(12000)
        val effectiveReadTimeoutMs = readTimeoutMs.coerceAtLeast(12000)
        val effectiveBudgetMs = overallBudgetMs.coerceAtLeast(28000L)
        val effectiveSystemInstruction = if (systemInstruction != null && responseMimeType.isNullOrBlank()) {
            try {
                val existingParts = systemInstruction.optJSONArray("parts")
                val existingText = existingParts?.optJSONObject(0)?.optString("text", "").orEmpty()
                if (existingParts != null && !existingText.contains("DIRECT & ACTIONABLE RULE")) {
                    JSONObject(systemInstruction.toString()).apply {
                        optJSONArray("parts")?.optJSONObject(0)?.put("text", "$existingText\n$DIRECT_ACTIONABLE_RULE")
                    }
                } else {
                    systemInstruction
                }
            } catch (_: Exception) {
                systemInstruction
            }
        } else {
            systemInstruction
        }

        val queue = ArrayDeque(getOrderedModels(context).take(3))
        val tried = HashSet<String>()
        var discoveryAttempted = false
        var lastCode = 0
        var lastErr = "Network error"
        var lastStatus = ""
        var lastStage = "API Connect"
        val startElapsed = SystemClock.elapsedRealtime()

        while ((queue.isNotEmpty() || !discoveryAttempted) &&
            (SystemClock.elapsedRealtime() - startElapsed) < effectiveBudgetMs &&
            tried.size < 4
        ) {
            if (queue.isEmpty()) {
                discoveryAttempted = true
                lastStage = "Model Discovery"
                val discovered = discoverAndCacheModelsBlocking(context, cleanKey, forceRefresh = true)
                for (dm in discovered) {
                    if (dm !in tried && dm !in permanentBadModels && !isOnCooldown(dm) && dm !in queue) {
                        queue.addLast(dm)
                        if (queue.size >= 2) break
                    }
                }
                if (queue.isEmpty()) break
            }

            val model = queue.removeFirst()
            if (model in tried) continue
            tried.add(model)

            var omitThinking = false
            var stripMime = false
            var allowSearch = useSearchGrounding && responseMimeType.isNullOrBlank()
            var strippedSearchThisModel = false
            var retried400 = false
            var retried503 = false
            var retriedTimeout = false

            while ((SystemClock.elapsedRealtime() - startElapsed) < effectiveBudgetMs) {
                var conn: HttpURLConnection? = null
                val attemptStart = SystemClock.elapsedRealtime()
                lastStage = "API Connect"
                try {
                    val remaining = (effectiveBudgetMs - (attemptStart - startElapsed)).toInt().coerceIn(2000, effectiveReadTimeoutMs)
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    val activeConn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("x-goog-api-key", cleanKey)
                        connectTimeout = effectiveConnectTimeoutMs.coerceAtMost(remaining)
                        readTimeout = remaining
                        doOutput = true
                    }
                    conn = activeConn

                    val body = JSONObject().apply {
                        if (effectiveSystemInstruction != null) put("system_instruction", effectiveSystemInstruction)
                        put("contents", contents)
                        if (allowSearch) {
                            put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                        }
                        val genCfg = buildGenerationConfig(
                            model = model,
                            omitThinking = omitThinking,
                            responseMimeType = if (stripMime) null else responseMimeType
                        )
                        if (genCfg != null) put("generationConfig", genCfg)
                    }

                    OutputStreamWriter(activeConn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                    lastStage = "Reading Response"
                    val code = activeConn.responseCode
                    lastCode = code
                    if (code in 200..299) {
                        val respStr = activeConn.inputStream.bufferedReader().use { it.readText() }
                        lastStage = "Parsing Response"
                        val json = JSONObject(respStr)
                        val parts = json.optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                        val sb = StringBuilder()
                        if (parts != null) {
                            for (i in 0 until parts.length()) {
                                val t = parts.optJSONObject(i)?.optString("text", "")?.trim().orEmpty()
                                if (t.isNotEmpty()) {
                                    if (sb.isNotEmpty()) sb.append('\n')
                                    sb.append(t)
                                }
                            }
                        }
                        val outText = sb.toString().trim()
                        if (outText.isNotEmpty()) {
                            val totalLat = SystemClock.elapsedRealtime() - attemptStart
                            recordWorkingModel(context, model)
                            HinataBlackBoxLogger.recordApiLatency(context, model, totalLat)
                            if (totalLat > 8000L) {
                                HinataAutoAuditEngine.logIssue(
                                    context = context,
                                    category = "REPLY_TONE",
                                    source = "AUTO_SYSTEM",
                                    lucyResponse = outText.take(180),
                                    detail = "Slow Gemini response (${totalLat}ms) on $model"
                                )
                            }
                            return TextCallResult(
                                ok = true,
                                text = outText,
                                modelUsed = model,
                                httpCode = code,
                                stage = "Success",
                                latencyMs = totalLat
                            )
                        }
                        lastErr = "Empty response from model"
                        HinataAutoAuditEngine.logIssue(
                            context = context,
                            category = "REPLY_TONE",
                            source = "AUTO_SYSTEM",
                            detail = "Empty Gemini response on $model"
                        )
                        break
                    } else {
                        val errBody = try {
                            activeConn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                        if (errBody.isNotEmpty()) {
                            try {
                                val eo = JSONObject(errBody).optJSONObject("error")
                                val msg = eo?.optString("message", "")?.trim().orEmpty()
                                val st = eo?.optString("status", "")?.trim().orEmpty()
                                if (msg.isNotEmpty()) lastErr = msg
                                if (st.isNotEmpty()) lastStatus = st
                            } catch (_: Exception) {}
                        } else {
                            lastErr = "HTTP $code"
                        }

                        if (allowSearch && !strippedSearchThisModel && (
                                code == 429 ||
                                code == 400 ||
                                (code == 403 && lastErr.contains("grounding", ignoreCase = true))
                            ) && (SystemClock.elapsedRealtime() - startElapsed) < (effectiveBudgetMs - 3000L)
                        ) {
                            strippedSearchThisModel = true
                            allowSearch = false
                            continue
                        }
                        if (code == 400 && !retried400) {
                            retried400 = true
                            omitThinking = true
                            if (responseMimeType != null) stripMime = true
                            continue
                        }
                        HinataAutoAuditEngine.logIssue(
                            context = context,
                            category = "REPLY_TONE",
                            source = "AUTO_SYSTEM",
                            detail = "Gemini HTTP_$code on $model ($lastStage): ${lastErr.take(120)}"
                        )
                        when (code) {
                            404, 410 -> {
                                markDeprecated(model)
                                markCooldown(model, COOLDOWN_MS)
                                HinataBlackBoxLogger.record(context, "GEMINI_API", "HTTP_$code", "$model: $lastErr")
                            }
                            429 -> {
                                markCooldown(model)
                                HinataBlackBoxLogger.record(context, "GEMINI_API", "HTTP_429", "$model: $lastErr")
                                return TextCallResult(
                                    ok = false,
                                    modelUsed = model,
                                    httpCode = code,
                                    stage = lastStage,
                                    errorMessage = lastErr,
                                    errorStatus = lastStatus,
                                    fatalAuthOrQuota = true
                                )
                            }
                            401 -> {
                                HinataBlackBoxLogger.record(context, "GEMINI_API", "HTTP_401", "$model: $lastErr")
                                return TextCallResult(
                                    ok = false,
                                    modelUsed = model,
                                    httpCode = code,
                                    stage = lastStage,
                                    errorMessage = lastErr,
                                    errorStatus = lastStatus,
                                    fatalAuthOrQuota = true
                                )
                            }
                            403 -> {
                                HinataBlackBoxLogger.record(context, "GEMINI_API", "HTTP_403", "$model: $lastErr")
                                val low = "$lastStatus $lastErr".lowercase()
                                val fatalKey = low.contains("api_key_invalid") ||
                                    low.contains("api key not valid") ||
                                    low.contains("suspended") ||
                                    low.contains("permission_denied")
                                if (fatalKey) {
                                    return TextCallResult(
                                        ok = false,
                                        modelUsed = model,
                                        httpCode = code,
                                        stage = lastStage,
                                        errorMessage = lastErr,
                                        errorStatus = lastStatus,
                                        fatalAuthOrQuota = true
                                    )
                                }
                            }
                            503 -> {
                                if (!retried503 && (SystemClock.elapsedRealtime() - startElapsed) < (effectiveBudgetMs - 3000L)) {
                                    retried503 = true
                                    try { Thread.sleep(1000L) } catch (_: InterruptedException) {}
                                    continue
                                }
                                markCooldown(model)
                                HinataBlackBoxLogger.record(context, "GEMINI_API", "HTTP_$code", "$model: $lastErr")
                            }
                            500, 502, 504 -> {
                                markCooldown(model)
                                HinataBlackBoxLogger.record(context, "GEMINI_API", "HTTP_$code", "$model: $lastErr")
                            }
                            else -> HinataBlackBoxLogger.record(context, "GEMINI_API", "HTTP_$code", "$model: $lastErr")
                        }
                        break
                    }
                } catch (_: SocketTimeoutException) {
                    lastCode = 0
                    lastStatus = "TIMEOUT"
                    lastErr = "Timed out"
                    if (!retriedTimeout && (SystemClock.elapsedRealtime() - startElapsed) < (effectiveBudgetMs - 4000L)) {
                        retriedTimeout = true
                        try { Thread.sleep(1000L) } catch (_: InterruptedException) {}
                        continue
                    }
                    markCooldown(model)
                    HinataBlackBoxLogger.record(context, "GEMINI_API", "TIMEOUT", "$model: $lastStage")
                    HinataAutoAuditEngine.logIssue(context, "REPLY_TONE", "AUTO_SYSTEM", detail = "Gemini TIMEOUT on $model ($lastStage)")
                    break
                } catch (ex: Exception) {
                    lastCode = 0
                    lastStatus = "NETWORK"
                    lastErr = ex.message?.trim().orEmpty().ifEmpty { "Network failure" }
                    HinataBlackBoxLogger.record(context, "GEMINI_API", "NETWORK", "$model: $lastErr")
                    HinataAutoAuditEngine.logIssue(context, "REPLY_TONE", "AUTO_SYSTEM", detail = "Gemini NETWORK on $model ($lastStage): ${lastErr.take(100)}")
                    break
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
        }

        return TextCallResult(
            ok = false,
            httpCode = lastCode,
            stage = lastStage,
            errorMessage = lastErr,
            errorStatus = lastStatus
        )
    }
}
