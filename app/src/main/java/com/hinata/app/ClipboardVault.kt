package com.hinata.app

import android.content.ClipboardManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ClipboardEntry(
    val text: String,
    val timestampMs: Long,
    val sourcePkg: String = ""
)

/**
 * Smart Rolling Clipboard Vault (last 10 non-sensitive copied snippets).
 * STRICT PRIVACY FILTER: Never stores OTPs, passwords, card numbers, UPI IDs/PINs,
 * API tokens, or anything copied inside banking/UPI/password-manager apps.
 */
object ClipboardVault {

    private const val PREF_NAME = "hinata_clipboard_vault"
    private const val KEY_ITEMS_JSON = "vault_items_v1"
    private const val MAX_ITEMS = 10
    private val vaultLock = Any()

    private val PASSWORD_MANAGER_HINTS = listOf(
        "1password", "bitwarden", "lastpass", "dashlane", "keepass", "proton.pass", "keeper"
    )
    private val PURE_OTP_RX = Regex("^\\s*\\d{4,8}\\s*$")
    private val OTP_CONTEXT_RX = Regex(
        "\\b(?:otp|verification\\s*code|one[- ]?time\\s*pass|security\\s*code|mpin|cvv)\\b",
        RegexOption.IGNORE_CASE
    )
    private val UPI_HANDLE_RX = Regex(
        "[a-z0-9._-]+@(?:okaxis|oksbi|okicici|okhdfcbank|ybl|ibl|axl|paytm|upi|apl|fampay)\\b|upi://",
        RegexOption.IGNORE_CASE
    )
    private val CARD_NUM_RX = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")
    private val SECRET_KEY_RX = Regex(
        "(?:AIza[0-9A-Za-z_\\-]{20,}|AQ\\.[0-9A-Za-z_.\\-]{16,}|sk-[0-9A-Za-z_\\-]{16,}|(?:password|passcode|pin|cvv|secret)\\s*[:=])",
        RegexOption.IGNORE_CASE
    )

    fun isSensitiveText(rawText: String, foregroundPkg: String = ""): Boolean {
        val pkgLow = foregroundPkg.trim().lowercase()
        if (pkgLow.isNotEmpty()) {
            if (AppLauncher.isPaymentOrBankingPackage(pkgLow)) return true
            if (PASSWORD_MANAGER_HINTS.any { pkgLow.contains(it) }) return true
        }
        val t = rawText.trim()
        if (t.length < 2 || t.length > 2500) return true
        if (PURE_OTP_RX.matches(t)) return true
        if (OTP_CONTEXT_RX.containsMatchIn(t) && Regex("\\d{4,8}").containsMatchIn(t)) return true
        if (UPI_HANDLE_RX.containsMatchIn(t)) return true
        if (CARD_NUM_RX.containsMatchIn(t)) return true
        if (SECRET_KEY_RX.containsMatchIn(t)) return true
        return false
    }

    fun captureFromSystemClipboard(context: Context, foregroundPkg: String = ""): Boolean {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            if (!cm.hasPrimaryClip()) return false
            val clip = cm.primaryClip ?: return false
            if (clip.itemCount <= 0) return false
            val raw = clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) return false
            val pkg = foregroundPkg.ifEmpty { HinataAccessibilityService.getCurrentForegroundPackage() }
            recordText(context, raw, pkg)
        } catch (_: Exception) {
            false
        }
    }

    fun recordText(context: Context, rawText: String, foregroundPkg: String = ""): Boolean {
        val clean = rawText.trim()
        if (isSensitiveText(clean, foregroundPkg)) return false
        synchronized(vaultLock) {
            val current = readListLocked(context).toMutableList()
            current.removeAll { it.text == clean }
            current.add(0, ClipboardEntry(clean, System.currentTimeMillis(), foregroundPkg))
            val trimmed = current.take(MAX_ITEMS)
            writeListLocked(context, trimmed)
            return true
        }
    }

    fun getItems(context: Context): List<ClipboardEntry> {
        captureFromSystemClipboard(context)
        synchronized(vaultLock) {
            return readListLocked(context)
        }
    }

    fun getItemAt(context: Context, oneBasedIndex: Int): ClipboardEntry? {
        val items = getItems(context)
        val idx = oneBasedIndex - 1
        return if (idx in items.indices) items[idx] else null
    }

    fun clearVault(context: Context) {
        synchronized(vaultLock) {
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ITEMS_JSON)
                .apply()
        }
    }

    fun getItemsJsonString(context: Context): String {
        val arr = JSONArray()
        for (item in getItems(context)) {
            arr.put(JSONObject().apply {
                put("text", item.text)
                put("ts", item.timestampMs)
                put("sourcePkg", item.sourcePkg)
            })
        }
        return arr.toString()
    }

    fun formatSpeakableSummary(context: Context, latestOnly: Boolean): String {
        val items = getItems(context)
        if (items.isEmpty()) {
            return "Clipboard Vault abhi khali hai Boss. Non-sensitive text copy karne par yahan save hoga."
        }
        if (latestOnly) {
            return "Pichla copy yeh tha: ${items[0].text.take(160)}"
        }
        val lines = items.take(5).mapIndexed { i, e ->
            "${i + 1}) ${e.text.replace(Regex("\\s+"), " ").take(75)}"
        }
        return "Clipboard Vault (${items.size} saved):\n" + lines.joinToString("\n")
    }

    private fun readListLocked(context: Context): List<ClipboardEntry> {
        val raw = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS_JSON, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<ClipboardEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val txt = obj.optString("text", "").trim()
                if (txt.isEmpty()) continue
                out.add(
                    ClipboardEntry(
                        text = txt,
                        timestampMs = obj.optLong("ts", 0L),
                        sourcePkg = obj.optString("sourcePkg", "")
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeListLocked(context: Context, items: List<ClipboardEntry>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("text", item.text)
                put("ts", item.timestampMs)
                put("sourcePkg", item.sourcePkg)
            })
        }
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS_JSON, arr.toString())
            .apply()
    }
}
