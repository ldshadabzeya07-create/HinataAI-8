package com.hinata.app

import android.content.Context
import kotlin.math.abs

/**
 * Wake-Word Phonetic Matcher (v41.0).
 * Pure Kotlin fuzzy wake-word matcher used by BubbleService's SpeechRecognizer (hi-IN)
 * with zero background AudioRecord locks and zero Vosk native footprint.
 */
class HinataOfflineWakeEngine(
    @Suppress("UNUSED_PARAMETER") context: Context,
    @Suppress("UNUSED_PARAMETER") private val onWakeTriggered: (detectedText: String, matchScore: Float, inlineCommand: String) -> Unit = { _, _, _ -> },
    @Suppress("UNUSED_PARAMETER") private val onEngineError: (message: String) -> Unit = {}
) {
    data class WakeMatchResult(
        val matched: Boolean,
        val wakePhrase: String = "",
        val inlineCommand: String = ""
    )

    companion object {
        private val WHITESPACE_RX = Regex("\\s+")
        private val PREFIX_WAKE_RX = Regex("^(hey|ok|hello|hi|ओके|हे)\\s+")
        private val DEFAULT_HINATA_VARIANTS = listOf(
            "hey hinata", "hi hinata", "ok hinata", "hello hinata",
            "hey nata", "ok nata", "hinaata", "hinataa", "hinata",
            "hinative", "hi native", "he nata", "hi nata", "he not a",
            "in data", "in a ta", "in at a", "henata", "hinatha",
            "heena", "inata", "anata", "hinta", "hina", "he not", "nata",
            "हे हिनाता", "ओके हिनाता", "हेलो हिनाता", "हिनाता", "हीनाता",
            "हिनाटा", "हिनाथा", "हिना", "हीनता", "हिनता", "इनाता", "नाता"
        )

        private fun buildPhoneticVariants(wakeName: String): List<String> {
            val raw = wakeName.trim().lowercase().replace(WHITESPACE_RX, " ").ifEmpty { "hinata" }
            val core = raw.replace(PREFIX_WAKE_RX, "").trim().ifEmpty { raw }
            val list = linkedSetOf<String>()
            if (core == "hinata" || raw == "hinata" || core == "हिनाता") {
                list.addAll(DEFAULT_HINATA_VARIANTS)
            } else {
                list.add(raw)
                list.add("hey $core")
                list.add("hi $core")
                list.add("ok $core")
                list.add(core)
                val compact = core.replace(" ", "")
                if (compact.length >= 3) list.add(compact)
            }
            return list.sortedByDescending { it.length }
        }

        private fun editDistanceAtMostOne(a: String, b: String): Boolean {
            if (a == b) return true
            if (abs(a.length - b.length) > 1) return false
            var i = 0
            var j = 0
            var diffs = 0
            while (i < a.length && j < b.length) {
                if (a[i] == b[j]) {
                    i++
                    j++
                } else {
                    if (++diffs > 1) return false
                    when {
                        a.length > b.length -> i++
                        b.length > a.length -> j++
                        else -> { i++; j++ }
                    }
                }
            }
            if (i < a.length || j < b.length) diffs++
            return diffs <= 1
        }

        fun extractWakeMatch(rawText: String, wakeName: String = "Hinata"): WakeMatchResult {
            if (rawText.isBlank()) return WakeMatchResult(false)
            val cleaned = rawText.trim().lowercase()
                .replace(WHITESPACE_RX, " ")
                .trim()
            if (cleaned.isEmpty()) return WakeMatchResult(false)

            val variants = buildPhoneticVariants(wakeName)
            for (variant in variants) {
                val rx = Regex("(?:^|\\s)(${Regex.escape(variant)})(?:[,!?.:]?\\s+(.*))?$")
                val m = rx.find(cleaned)
                if (m != null) {
                    val trailing = m.groupValues.getOrNull(2)?.trim().orEmpty()
                    return WakeMatchResult(true, variant, trailing)
                }
            }

            val rawCore = wakeName.trim().lowercase().replace(PREFIX_WAKE_RX, "").trim().replace(" ", "")
            if (rawCore.length >= 5) {
                val tokens = cleaned.split(" ")
                for (idx in tokens.indices) {
                    val tok = tokens[idx].trim(',', '!', '?', '.', ':')
                    if (editDistanceAtMostOne(tok, rawCore)) {
                        val trailing = tokens.drop(idx + 1).joinToString(" ").trim()
                        return WakeMatchResult(true, tok, trailing)
                    }
                }
            }
            return WakeMatchResult(false)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun updateWakeName(name: String) {}

    @Suppress("UNUSED_PARAMETER")
    fun start(wakeName: String = "Hinata"): Boolean = false

    fun stop() {}

    fun release() {}

    fun isRunning(): Boolean = false

    fun isEngineReady(): Boolean = true

    fun extractWakeMatch(rawText: String, wakeName: String = "Hinata"): WakeMatchResult =
        Companion.extractWakeMatch(rawText, wakeName)
}
