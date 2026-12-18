package com.hinata.app

import android.content.Context

object ScamDetector {

    data class ScamResult(
        val isScam: Boolean,
        val reason: String
    )

    private val NON_DIGITS_PLUS_RX = Regex("[^0-9+]")
    private val HIGH_RISK_PATTERNS = listOf(
        Regex("\\b(account\\s*(blocked|suspended|freeze|band|close)|kyc\\s*(update|pending|expire|verify)|pan\\s*update)\\b") to "Fake Bank / KYC Block Threat",
        Regex("\\b(share|send|enter|batao|bhejo|do).{0,25}(otp|pin|cvv|upi\\s*pin|password|atm\\s*pin|bank\\s*detail)\\b") to "OTP / PIN / Bank Detail Request",
        Regex("\\b(otp|cvv|upi\\s*pin|atm\\s*pin)\\b") to "Sensitive OTP / PIN Mention",
        Regex("\\b(lottery|jackpot|prize|winner|won\\s*(rs|inr|₹|lakh|crore)|kbc)\\b") to "Fake Lottery / Prize Trap",
        Regex("\\b(anydesk|teamviewer|quicksupport|rustdesk|screen\\s*share)\\b") to "Remote Screen-Control Scam App",
        Regex("\\b(digital\\s*arrest|cbi|ncb|customs\\s*parcel|fedex\\s*parcel|arrest\\s*warrant|police\\s*case)\\b") to "Fake Police / Digital Arrest Threat",
        Regex("\\b(electricity\\s*bill|bijli\\s*bill|power\\s*cut|disconnect\\s*tonight)\\b") to "Fake Electricity Disconnection Scam",
        Regex("(\\.apk\\b|bit\\.ly/|tinyurl\\.com/|cutt\\.ly/|rb\\.gy/)") to "Suspicious Link / APK Download"
    )
    private val HINDI_KEYWORDS = listOf(
        "बैंक डिटेल" to "Bank Detail Maangna",
        "ओटीपी" to "OTP Maangna",
        "केवाईसी" to "Fake KYC Alert",
        "खाता बंद" to "Account Band Hone Ki Dhamki",
        "लॉटरी" to "Fake Lottery",
        "इनाम" to "Fake Prize"
    )

    fun isSuspectedSpamNumber(context: Context, rawNumber: String, isSavedContact: Boolean): Pair<Boolean, String> {
        if (isSavedContact) return false to ""
        val digits = rawNumber.replace(NON_DIGITS_PLUS_RX, "")
        if (digits.isEmpty()) return false to ""

        val prefs = context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val blockedSet = prefs.getStringSet("user_spam_numbers", emptySet()) ?: emptySet()
        val last10 = if (digits.length >= 10) digits.takeLast(10) else digits
        if (blockedSet.any { it == digits || (last10.length == 10 && it.endsWith(last10)) }) {
            return true to "Aapke dwara mark kiya gaya Spam Number"
        }

        // Normal unknown 10-digit Indian mobile numbers (6/7/8/9...) are NOT flagged as spam.
        // Flag known Indian telemarketing / promotional / suspicious prefixes:
        val normalized = digits.removePrefix("+91").removePrefix("91").removePrefix("0")
        return when {
            normalized.startsWith("140") -> true to "Telemarketing / Promotional Series (140)"
            normalized.startsWith("160") -> true to "Automated Service / Telemarketing Series (160)"
            digits.startsWith("+") && !digits.startsWith("+91") && normalized.length >= 7 ->
                true to "International Unknown Number (Scam ho sakta hai)"
            else -> false to ""
        }
    }

    fun markSpamNumber(context: Context, rawNumber: String) {
        val digits = rawNumber.replace(NON_DIGITS_PLUS_RX, "")
        if (digits.isEmpty()) return
        val prefs = context.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val existing = prefs.getStringSet("user_spam_numbers", emptySet())?.toMutableSet() ?: mutableSetOf()
        existing.add(digits)
        prefs.edit().putStringSet("user_spam_numbers", existing).apply()
    }

    fun analyzeMessage(text: String, sender: String = ""): ScamResult {
        val lower = text.lowercase()
        val reasons = mutableListOf<String>()
        var score = 0

        for ((regex, label) in HIGH_RISK_PATTERNS) {
            if (regex.containsMatchIn(lower)) {
                score += 2
                if (!reasons.contains(label)) reasons.add(label)
            }
        }

        for ((kw, label) in HINDI_KEYWORDS) {
            if (text.contains(kw)) {
                score += 2
                if (!reasons.contains(label)) reasons.add(label)
            }
        }

        // Legitimate bank transaction alerts (e.g. "debited", "credited", "Avl Bal") WITHOUT asking to click links/share OTP should not false-positive
        val looksLikeNormalBankAlert = (lower.contains("debited") || lower.contains("credited") || lower.contains("avl bal")) &&
            !lower.contains("http") && !lower.contains("click") && !lower.contains("kyc") && !lower.contains("share")
        if (looksLikeNormalBankAlert && score <= 2) {
            return ScamResult(false, "")
        }

        return if (score >= 2) {
            ScamResult(true, reasons.take(2).joinToString(" + "))
        } else {
            ScamResult(false, "")
        }
    }
}
