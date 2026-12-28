package com.hinata.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 100% Silent, Zero-Permission, Zero-Popup Auto-Audit & Self-Improvement Engine.
 * - Persists up to 500 deduplicated unique issues + 50 learned behavioral/style rules
 *   inside internal app storage (`filesDir/lucy_auto_audit.json`), surviving restarts & APK updates.
 * - Enforces a strict privacy scrubber: skips/redacts banking, UPI, OTP, PIN, password, card,
 *   API keys, secret codes, and 10+ digit account/phone numbers before writing anything.
 */
object HinataAutoAuditEngine {

    private const val AUDIT_FILE_NAME = "lucy_auto_audit.json"
    private const val MAX_ISSUES = 500
    private const val MAX_RULES = 50
    private const val MAX_PROMPT_RULE_CHARS = 600

    private val VALID_CATEGORIES = setOf(
        "VOICE",
        "REPLY_TONE",
        "COMMAND_BUG",
        "EXAM_PDF",
        "UI_JS",
        "USER_COMPLAINT"
    )

    private val lock = Any()
    private val ioWriter = Executors.newSingleThreadExecutor()
    private val fmt = SimpleDateFormat("dd MMM HH:mm", Locale.US)

    private val SENSITIVE_BANK_AUTH_RX = Regex(
        "(?:\\b(?:upi|paytm|phonepe|gpay|google\\s*pay|bhim|netbanking|ifsc|cvv|atm|debit\\s*card|credit\\s*card|bank\\s*account|account\\s*no|account\\s*number|neft|rtgs|imps|razorpay|kotak|hdfc|icici|sbi|axis\\s*bank|upi\\s*pin|mpin|tpin|otp|one\\s*time\\s*password|pin|password|passcode|ld50k)\\b|(?<!\\d)(?:\\d[ -]*?){13,19}(?!\\d)|(?<!\\d)\\d{10,}(?!\\d))",
        RegexOption.IGNORE_CASE
    )
    private val API_KEY_RX = Regex("(?:AIza[0-9A-Za-z_\\-]{8,}|AQ\\.[0-9A-Za-z_.\\-]{12,}|Bearer\\s+[A-Za-z0-9._\\-]{8,})", RegexOption.IGNORE_CASE)
    private val IFSC_RX = Regex("\\b[A-Za-z]{4}0[A-Za-z0-9]{6}\\b")
    private val LONG_DIGITS_RX = Regex("(?<!\\d)(?:\\d[ -]*?){10,}(?!\\d)")
    private val SPACE_RX = Regex("\\s+")

    @Volatile
    private var loaded = false
    private val issuesList = mutableListOf<JSONObject>()
    private val rulesList = mutableListOf<JSONObject>()

    private fun resolveAppVersion(context: Context?): String {
        val appCtx = context?.applicationContext ?: return "61.2"
        return try {
            @Suppress("DEPRECATION")
            val pi = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
            pi?.versionName?.takeIf { it.isNotBlank() } ?: "61.2"
        } catch (_: Exception) {
            "61.2"
        }
    }

    private fun containsSensitiveTerms(raw: String): Boolean {
        if (raw.isBlank()) return false
        return SENSITIVE_BANK_AUTH_RX.containsMatchIn(raw) || IFSC_RX.containsMatchIn(raw)
    }

    private fun scrubText(raw: String, maxLen: Int): String {
        val trimmed = raw.replace(SPACE_RX, " ").trim()
        if (trimmed.isEmpty()) return ""
        if (containsSensitiveTerms(trimmed)) return ""
        val clean = trimmed
            .replace(API_KEY_RX, "[REDACTED_KEY]")
            .replace(IFSC_RX, "[REDACTED_IFSC]")
            .replace(LONG_DIGITS_RX, "[REDACTED_NUM]")
            .replace(SPACE_RX, " ")
            .trim()
        return if (clean.length > maxLen) clean.take(maxLen - 1) + "…" else clean
    }

    private fun normalizeCategory(raw: String): String {
        val up = raw.trim().uppercase(Locale.ROOT)
        return if (up in VALID_CATEGORIES) up else "COMMAND_BUG"
    }

    private fun ensureLoadedLocked(context: Context?) {
        if (loaded || context == null) return
        loaded = true
        try {
            val f = File(context.applicationContext.filesDir, AUDIT_FILE_NAME)
            if (!f.exists()) return
            val raw = f.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return
            val root = JSONObject(raw)
            val iArr = root.optJSONArray("issues")
            if (iArr != null) {
                for (i in 0 until iArr.length()) {
                    val obj = iArr.optJSONObject(i) ?: continue
                    issuesList.add(obj)
                    if (issuesList.size >= MAX_ISSUES) break
                }
            }
            val rArr = root.optJSONArray("learnedRules")
            if (rArr != null) {
                for (i in 0 until rArr.length()) {
                    val obj = rArr.optJSONObject(i) ?: continue
                    rulesList.add(obj)
                    if (rulesList.size >= MAX_RULES) break
                }
            }
        } catch (_: Exception) {}
    }

    private fun schedulePersistLocked(context: Context?) {
        val appCtx = context?.applicationContext ?: return
        val snapshotIssues = JSONArray()
        for (it in issuesList) snapshotIssues.put(JSONObject(it.toString()))
        val snapshotRules = JSONArray()
        for (r in rulesList) snapshotRules.put(JSONObject(r.toString()))
        val payload = JSONObject().apply {
            put("issues", snapshotIssues)
            put("learnedRules", snapshotRules)
        }.toString()

        ioWriter.execute {
            try {
                val target = File(appCtx.filesDir, AUDIT_FILE_NAME)
                val tmp = File(appCtx.filesDir, "$AUDIT_FILE_NAME.tmp")
                tmp.writeText(payload, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(payload, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {}
        }
    }

    private fun makeId(prefix: String): String {
        return "${prefix}_${System.currentTimeMillis().toString(36)}_${((Math.random() * 1679616).toInt()).toString(36)}"
    }

    fun logIssue(
        context: Context?,
        category: String,
        source: String = "AUTO_SYSTEM",
        userPrompt: String = "",
        lucyResponse: String = "",
        detail: String
    ) {
        if (context == null) return
        val rawDetail = detail.trim()
        if (rawDetail.isEmpty()) return
        // Strict privacy rule: never store issues tied to banking/UPI/OTP/PIN/passwords/cards/10+ digits
        if (containsSensitiveTerms(rawDetail)) return
        val safeDetail = scrubText(rawDetail, 300)
        if (safeDetail.isEmpty()) return

        val safePrompt = scrubText(userPrompt, 240)
        val safeResp = scrubText(lucyResponse, 280)
        val normCat = normalizeCategory(category)
        val normSrc = if (source.trim().equals("AUTO_CONVERSATION", ignoreCase = true)) "AUTO_CONVERSATION" else "AUTO_SYSTEM"
        val now = System.currentTimeMillis()
        val ver = resolveAppVersion(context)
        val dedupeKey = "$normCat::${safeDetail.lowercase(Locale.ROOT)}"

        synchronized(lock) {
            ensureLoadedLocked(context)
            var matched: JSONObject? = null
            for (item in issuesList) {
                val k = "${item.optString("category")}::${item.optString("detail").lowercase(Locale.ROOT)}"
                if (k == dedupeKey) {
                    matched = item
                    break
                }
            }
            if (matched != null) {
                matched.put("count", matched.optInt("count", 1) + 1)
                matched.put("lastSeen", now)
                matched.put("appVersion", ver)
                if (safePrompt.isNotEmpty()) matched.put("userPrompt", safePrompt)
                if (safeResp.isNotEmpty()) matched.put("lucyResponse", safeResp)
            } else {
                if (issuesList.size >= MAX_ISSUES) {
                    val evictIdx = issuesList.indices.minWithOrNull(
                        compareBy<Int>({ issuesList[it].optInt("count", 1) }, { issuesList[it].optLong("lastSeen", 0L) })
                    ) ?: 0
                    issuesList.removeAt(evictIdx)
                }
                issuesList.add(JSONObject().apply {
                    put("id", makeId("iss"))
                    put("category", normCat)
                    put("source", normSrc)
                    put("userPrompt", safePrompt)
                    put("lucyResponse", safeResp)
                    put("detail", safeDetail)
                    put("appVersion", ver)
                    put("count", 1)
                    put("firstSeen", now)
                    put("lastSeen", now)
                })
            }
            schedulePersistLocked(context)
        }
    }

    fun learnRule(context: Context?, ruleText: String) {
        if (context == null) return
        val raw = ruleText.trim()
        if (raw.length < 4 || containsSensitiveTerms(raw)) return
        val safeRule = scrubText(raw, 140)
        if (safeRule.length < 4) return
        val normKey = safeRule.lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()

        synchronized(lock) {
            ensureLoadedLocked(context)
            var matched: JSONObject? = null
            for (r in rulesList) {
                if (r.optString("rule").lowercase(Locale.ROOT) == normKey) {
                    matched = r
                    break
                }
            }
            if (matched != null) {
                matched.put("count", matched.optInt("count", 1) + 1)
                matched.put("lastSeen", now)
            } else {
                if (rulesList.size >= MAX_RULES) {
                    val evictIdx = rulesList.indices.minByOrNull { rulesList[it].optLong("lastSeen", 0L) } ?: 0
                    rulesList.removeAt(evictIdx)
                }
                rulesList.add(JSONObject().apply {
                    put("id", makeId("rule"))
                    put("rule", safeRule)
                    put("count", 1)
                    put("firstSeen", now)
                    put("lastSeen", now)
                })
            }
            schedulePersistLocked(context)
        }
    }

    fun getLearnedRulesPromptBlock(context: Context?): String {
        if (context == null) return ""
        synchronized(lock) {
            ensureLoadedLocked(context)
            if (rulesList.isEmpty()) return ""
            val sorted = rulesList.sortedWith(
                compareByDescending<JSONObject> { it.optInt("count", 1) }
                    .thenByDescending { it.optLong("lastSeen", 0L) }
            )
            val sb = StringBuilder("USER LEARNED PREFERENCES (FOLLOW SILENTLY):\n")
            for (r in sorted) {
                val txt = r.optString("rule", "").trim()
                if (txt.isEmpty()) continue
                val line = "- $txt\n"
                if (sb.length + line.length > MAX_PROMPT_RULE_CHARS) break
                sb.append(line)
            }
            return if (sb.length <= 44) "" else sb.toString().trim()
        }
    }

    fun getSummaryJson(context: Context?): String {
        if (context == null) return "{\"totalIssues\":0,\"totalOccurrences\":0,\"totalRules\":0,\"issues\":[],\"rules\":[]}"
        synchronized(lock) {
            ensureLoadedLocked(context)
            val sortedIssues = issuesList.sortedWith(
                compareByDescending<JSONObject> { it.optInt("count", 1) }
                    .thenByDescending { it.optLong("lastSeen", 0L) }
            )
            val sortedRules = rulesList.sortedWith(
                compareByDescending<JSONObject> { it.optInt("count", 1) }
                    .thenByDescending { it.optLong("lastSeen", 0L) }
            )
            var totalOcc = 0
            val iArr = JSONArray()
            for (it in sortedIssues) {
                totalOcc += it.optInt("count", 1)
                iArr.put(JSONObject(it.toString()))
            }
            val rArr = JSONArray()
            for (r in sortedRules) {
                rArr.put(JSONObject(r.toString()))
            }
            return JSONObject().apply {
                put("appVersion", resolveAppVersion(context))
                put("totalIssues", sortedIssues.size)
                put("totalOccurrences", totalOcc)
                put("totalRules", sortedRules.size)
                put("issues", iArr)
                put("rules", rArr)
            }.toString()
        }
    }

    fun deleteIssue(context: Context?, id: String): Boolean {
        if (context == null || id.isBlank()) return false
        synchronized(lock) {
            ensureLoadedLocked(context)
            val idx = issuesList.indexOfFirst { it.optString("id") == id }
            if (idx < 0) return false
            issuesList.removeAt(idx)
            schedulePersistLocked(context)
            return true
        }
    }

    fun deleteRule(context: Context?, id: String): Boolean {
        if (context == null || id.isBlank()) return false
        synchronized(lock) {
            ensureLoadedLocked(context)
            val idx = rulesList.indexOfFirst { it.optString("id") == id }
            if (idx < 0) return false
            rulesList.removeAt(idx)
            schedulePersistLocked(context)
            return true
        }
    }

    fun clearAll(context: Context?): Boolean {
        if (context == null) return false
        synchronized(lock) {
            ensureLoadedLocked(context)
            issuesList.clear()
            rulesList.clear()
            schedulePersistLocked(context)
            return true
        }
    }

    fun buildFullReport(context: Context?): String {
        if (context == null) return "Lucy Auto-Audit Report (No context)"
        synchronized(lock) {
            ensureLoadedLocked(context)
            val ver = resolveAppVersion(context)
            val sortedIssues = issuesList.sortedWith(
                compareByDescending<JSONObject> { it.optInt("count", 1) }
                    .thenByDescending { it.optLong("lastSeen", 0L) }
            )
            val sortedRules = rulesList.sortedWith(
                compareByDescending<JSONObject> { it.optInt("count", 1) }
                    .thenByDescending { it.optLong("lastSeen", 0L) }
            )
            val totalOcc = sortedIssues.sumOf { it.optInt("count", 1) }

            val sb = StringBuilder()
            sb.append("# Lucy Auto-Audit Report (v$ver)\n")
            sb.append("- Generated: ${fmt.format(Date())}\n")
            sb.append("- Unique Issues: ${sortedIssues.size} | Total Occurrences: $totalOcc | Active Learned Rules: ${sortedRules.size}\n\n")

            sb.append("## Learned Self-Improvement Rules (${sortedRules.size})\n")
            if (sortedRules.isEmpty()) {
                sb.append("- None yet\n")
            } else {
                for (r in sortedRules) {
                    sb.append("- [x${r.optInt("count", 1)}] ${r.optString("rule")}\n")
                }
            }
            sb.append("\n## Collected Issues by Category\n")
            if (sortedIssues.isEmpty()) {
                sb.append("- No issues logged yet.\n")
            } else {
                val grouped = sortedIssues.groupBy { it.optString("category", "COMMAND_BUG") }
                val catOrder = listOf("USER_COMPLAINT", "VOICE", "REPLY_TONE", "COMMAND_BUG", "EXAM_PDF", "UI_JS")
                val orderedCats = catOrder.filter { grouped.containsKey(it) } + grouped.keys.filter { it !in catOrder }
                for (cat in orderedCats) {
                    val items = grouped[cat] ?: continue
                    sb.append("\n### $cat (${items.size})\n")
                    for (item in items) {
                        val cnt = item.optInt("count", 1)
                        val src = item.optString("source", "AUTO_SYSTEM")
                        val last = fmt.format(Date(item.optLong("lastSeen", System.currentTimeMillis())))
                        val det = item.optString("detail", "")
                        val up = item.optString("userPrompt", "")
                        val lr = item.optString("lucyResponse", "")
                        val iv = item.optString("appVersion", ver)
                        sb.append("- **[x$cnt]** ($src | v$iv | $last) $det\n")
                        if (up.isNotEmpty()) sb.append("  - User: \"$up\"\n")
                        if (lr.isNotEmpty()) sb.append("  - Lucy: \"$lr\"\n")
                    }
                }
            }
            return sb.toString().trim()
        }
    }
}
