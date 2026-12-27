package com.hinata.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight Read-Only Black-Box Diagnostic Ring Buffer (max 50 events + rolling API latency).
 * Strictly privacy-safe: redacts API keys, secret codes, URL key params, and user/chat text.
 */
object HinataBlackBoxLogger {

    private const val PREF_NAME = "hinata_blackbox_prefs"
    private const val KEY_EVENTS_JSON = "events_ring_v1"
    private const val KEY_COUNTS_JSON = "error_counts_v1"
    private const val KEY_LATENCIES_JSON = "api_latencies_v1"
    private const val MAX_EVENTS = 50
    private const val MAX_LATENCIES = 20

    private val lock = Any()
    private val timeFmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)

    private val API_KEY_RX = Regex("(?:AIza[0-9A-Za-z_\\-]{8,}|AQ\\.[0-9A-Za-z_.\\-]{12,})")
    private val QUERY_KEY_RX = Regex("([?&]key=)[^&\\s]+", RegexOption.IGNORE_CASE)
    private val BEARER_RX = Regex("Bearer\\s+[A-Za-z0-9._\\-]{8,}", RegexOption.IGNORE_CASE)
    private val SECRET_CODE_RX = Regex("\\bld50k\\b", RegexOption.IGNORE_CASE)
    private val EMAIL_RX = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val SPACE_RX = Regex("\\s+")

    @Volatile
    private var loadedFromPrefs = false
    private val events = ArrayDeque<JSONObject>()
    private val errorCounts = LinkedHashMap<String, Int>()
    private val latenciesMs = ArrayDeque<Long>()
    @Volatile
    private var lastSuccessModel: String = ""
    @Volatile
    private var lastSuccessLatencyMs: Long = 0L

    private fun ensureLoadedLocked(context: Context?) {
        if (loadedFromPrefs || context == null) return
        loadedFromPrefs = true
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val evArr = JSONArray(prefs.getString(KEY_EVENTS_JSON, "[]") ?: "[]")
            for (i in 0 until evArr.length()) {
                val obj = evArr.optJSONObject(i) ?: continue
                events.addLast(obj)
            }
            while (events.size > MAX_EVENTS) events.removeFirst()

            val cntObj = JSONObject(prefs.getString(KEY_COUNTS_JSON, "{}") ?: "{}")
            val keys = cntObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                errorCounts[k] = cntObj.optInt(k, 0)
            }

            val latArr = JSONArray(prefs.getString(KEY_LATENCIES_JSON, "[]") ?: "[]")
            for (i in 0 until latArr.length()) {
                val v = latArr.optLong(i, -1L)
                if (v >= 0L) latenciesMs.addLast(v)
            }
            while (latenciesMs.size > MAX_LATENCIES) latenciesMs.removeFirst()
        } catch (_: Exception) {}
    }

    private fun persistLocked(context: Context?) {
        val appCtx = context?.applicationContext ?: return
        try {
            val evArr = JSONArray()
            for (e in events) evArr.put(e)
            val cntObj = JSONObject()
            for ((k, v) in errorCounts) cntObj.put(k, v)
            val latArr = JSONArray()
            for (v in latenciesMs) latArr.put(v)

            appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_EVENTS_JSON, evArr.toString())
                .putString(KEY_COUNTS_JSON, cntObj.toString())
                .putString(KEY_LATENCIES_JSON, latArr.toString())
                .apply()
        } catch (_: Exception) {}
    }

    fun sanitizeDetail(raw: String): String {
        return raw
            .replace(API_KEY_RX, "[REDACTED_KEY]")
            .replace(QUERY_KEY_RX, "$1[REDACTED]")
            .replace(BEARER_RX, "Bearer [REDACTED]")
            .replace(SECRET_CODE_RX, "[REDACTED]")
            .replace(EMAIL_RX, "[REDACTED_EMAIL]")
            .replace(SPACE_RX, " ")
            .trim()
            .take(120)
    }

    /**
     * Records a sanitized technical error or warning into the 50-entry ring buffer.
     */
    fun record(context: Context?, subsystem: String, code: String, detail: String = "") {
        val cleanSub = subsystem.trim().uppercase(Locale.ROOT).ifEmpty { "GENERAL" }.take(24)
        val cleanCode = code.trim().uppercase(Locale.ROOT).ifEmpty { "EVENT" }.take(40)
        val cleanDetail = sanitizeDetail(detail)
        val now = System.currentTimeMillis()
        val entry = JSONObject().apply {
            put("ts", now)
            put("time", synchronized(timeFmt) { timeFmt.format(Date(now)) })
            put("subsystem", cleanSub)
            put("code", cleanCode)
            put("detail", cleanDetail)
        }
        synchronized(lock) {
            ensureLoadedLocked(context)
            events.addLast(entry)
            while (events.size > MAX_EVENTS) events.removeFirst()
            errorCounts[cleanSub] = (errorCounts[cleanSub] ?: 0) + 1
            persistLocked(context)
        }
    }

    /**
     * Records a successful AI latency sample to compute rolling average response speed.
     */
    fun recordApiLatency(context: Context?, model: String, latencyMs: Long) {
        if (latencyMs <= 0L || latencyMs > 180_000L) return
        val cleanModel = model.trim().take(48)
        if (cleanModel.isNotEmpty()) lastSuccessModel = cleanModel
        lastSuccessLatencyMs = latencyMs
        synchronized(lock) {
            ensureLoadedLocked(context)
            latenciesMs.addLast(latencyMs)
            while (latenciesMs.size > MAX_LATENCIES) latenciesMs.removeFirst()
            persistLocked(context)
        }
    }

    /**
     * Read-only diagnostic snapshot used by System Health Check & Self-Audit Scanner.
     */
    fun getSnapshotReadOnly(context: Context?): JSONObject {
        synchronized(lock) {
            ensureLoadedLocked(context)
            val recent = JSONArray()
            val tail = events.toList().takeLast(12).asReversed()
            for (e in tail) recent.put(e)

            val countsObj = JSONObject()
            var totalErrs = 0
            for ((k, v) in errorCounts) {
                countsObj.put(k, v)
                totalErrs += v
            }

            val avgLatency = if (latenciesMs.isEmpty()) {
                0L
            } else {
                latenciesMs.sum() / latenciesMs.size
            }

            return JSONObject().apply {
                put("bufferCount", events.size)
                put("maxBuffer", MAX_EVENTS)
                put("totalRecordedErrors", totalErrs)
                put("countsBySubsystem", countsObj)
                put("recentEvents", recent)
                put("avgLatencyMs", avgLatency)
                put("latencySamples", latenciesMs.size)
                put("lastSuccessModel", lastSuccessModel)
                put("lastSuccessLatencyMs", lastSuccessLatencyMs)
            }
        }
    }
}
