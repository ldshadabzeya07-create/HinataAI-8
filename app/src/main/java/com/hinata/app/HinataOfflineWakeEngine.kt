package com.hinata.app

import android.content.Context
import kotlin.math.abs

/**
 * Universal Dynamic Custom Wake-Word Phonetic & Fuzzy Matcher (v43.0).
 * Supports ANY saved custom wake name (English or Hindi Devanagari: Hinata, Jarvis, Lucy, Mary, LD, etc.)
 * via Indian-accent phonetic normalization, Devanagari transliteration, Soundex-style keys,
 * and adaptive Levenshtein matching across SpeechRecognizer top-5 partial & final hypotheses.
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
        private val PUNCT_CLEAN_RX = Regex("[,!?.;:'\"()\\-\\u2014\\u2013]+")
        private val NON_ALNUM_RX = Regex("[^a-z0-9]")
        private val PREFIX_WAKE_RX = Regex("^(hey|ok|okay|hello|hi|suno|ओके|हे|हेलो|सुनो)\\s+")

        private val DEFAULT_HINATA_VARIANTS = listOf(
            "hey hinata", "hi hinata", "ok hinata", "hello hinata",
            "hey nata", "ok nata", "hinaata", "hinataa", "hinata",
            "hinative", "hi native", "he nata", "hi nata", "he not a",
            "in data", "in a ta", "in at a", "henata", "hinatha",
            "heena", "inata", "anata", "hinta", "hina", "he not", "nata", "pinata",
            "हे हिनाता", "ओके हिनाता", "हेलो हिनाता", "हिनाता", "हीनाता",
            "हिनाटा", "हिनाथा", "हिना", "हीनता", "हिनता", "इनाता", "नाता"
        )

        private val LD_VARIANTS = listOf(
            "hey ld", "ok ld", "hi ld", "ld", "l d", "l.d", "l.d.",
            "eldi", "aldi", "eldy", "eld", "l dee", "el di", "al di",
            "एलडी", "एल्डी", "एल डी", "एल्ड", "अलडी", "एल दी"
        )

        private val JARVIS_VARIANTS = listOf(
            "hey jarvis", "hi jarvis", "ok jarvis", "jarvis", "jarvish",
            "jarves", "jarvez", "jarvas", "jarwis", "जार्विस", "जर्विस", "जार्विश", "जार्वेस"
        )

        private val LUCY_VARIANTS = listOf(
            "hey lucy", "hi lucy", "ok lucy", "lucy", "lusi", "luci",
            "lucie", "loosey", "लूसी", "लुसी", "ल्यूसी"
        )

        private val MARY_VARIANTS = listOf(
            "hey mary", "hi mary", "ok mary", "mary", "meri", "marry",
            "marie", "mayri", "मैरी", "मेरी", "मरी"
        )

        private val DEVA_CONS = mapOf(
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
            'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
            'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
            'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
            'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
            'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
            'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
            '\u0958' to "q", '\u0959' to "kh", '\u095A' to "gh", '\u095B' to "z",
            '\u095C' to "r", '\u095D' to "rh", '\u095E' to "f", '\u095F' to "y"
        )

        private val DEVA_INDEP = mapOf(
            'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u", 'ऊ' to "oo",
            'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au", 'ऑ' to "o", 'ऋ' to "ri"
        )

        private val DEVA_MATRA = mapOf(
            'ा' to "aa", 'ि' to "i", 'ी' to "ee", 'ु' to "u", 'ू' to "oo",
            'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au", 'ॉ' to "o", 'ृ' to "ri",
            'ं' to "n", 'ँ' to "n", 'ः' to "h", '्' to ""
        )

        fun devanagariToLatin(input: String): String {
            val src = input.trim()
            if (src.isEmpty() || src.none { it in '\u0900'..'\u097F' }) return src.lowercase()
            val sb = StringBuilder(src.length * 2)
            var i = 0
            while (i < src.length) {
                val ch = src[i]
                val nx = if (i + 1 < src.length) src[i + 1] else '\u0000'
                when {
                    ch == '\u093C' -> { /* skip standalone nukta */ }
                    ch in DEVA_INDEP -> sb.append(DEVA_INDEP[ch])
                    ch in DEVA_CONS -> {
                        val base = if (nx == '\u093C') {
                            i++
                            when (ch) {
                                'फ' -> "f"
                                'ज' -> "z"
                                'क' -> "q"
                                'ख' -> "kh"
                                'ग' -> "g"
                                'ड' -> "r"
                                'ढ' -> "rh"
                                else -> DEVA_CONS[ch] ?: ""
                            }
                        } else {
                            DEVA_CONS[ch] ?: ""
                        }
                        sb.append(base)
                        val after = if (i + 1 < src.length) src[i + 1] else '\u0000'
                        if (after in DEVA_MATRA) {
                            sb.append(DEVA_MATRA[after])
                            i++
                        } else if (after != '\u0000' && (after in DEVA_CONS || after in DEVA_INDEP)) {
                            sb.append('a')
                        }
                    }
                    ch in DEVA_MATRA -> sb.append(DEVA_MATRA[ch])
                    ch in '०'..'९' -> sb.append(('0'.code + (ch.code - '०'.code)).toChar())
                    else -> sb.append(ch.lowercaseChar())
                }
                i++
            }
            return sb.toString().replace(WHITESPACE_RX, " ").trim()
        }

        private fun phoneticKey(rawInput: String): String {
            var s = devanagariToLatin(rawInput).lowercase().trim()
            if (s.isEmpty()) return ""
            s = s.replace("ph", "f")
                .replace("sh", "s")
                .replace(Regex("c(?![ehi])"), "k")
                .replace(Regex("c(?=[eiy])"), "s")
                .replace("ch", "c")
                .replace("q", "k")
                .replace("z", "j")
                .replace("v", "w")
                .replace(Regex("g(?=[eiy])"), "j")
                .replace(Regex("(kh|gh|th|dh|bh|jh)")) { it.value.take(1) }
                .replace(Regex("(au|aw|ou|ow|oo)"), "o")
                .replace(Regex("(aa|ah)"), "a")
                .replace(Regex("(ee|ii|ea|ie|y\\b)"), "i")
                .replace(Regex("(ai|ei|ay|ey)"), "e")
                .replace(Regex("([a-z])\\1+"), "$1")
                .replace(Regex("(?<=\\w{3})e\\b"), "")
            return NON_ALNUM_RX.replace(s, "")
        }

        private fun soundexKey(word: String): String {
            val w = NON_ALNUM_RX.replace(devanagariToLatin(word).lowercase(), "")
            if (w.isEmpty()) return ""
            val map = mapOf(
                'b' to '1', 'f' to '1', 'p' to '1', 'v' to '1', 'w' to '1',
                'c' to '2', 'g' to '2', 'j' to '2', 'k' to '2', 'q' to '2', 's' to '2', 'x' to '2', 'z' to '2',
                'd' to '3', 't' to '3',
                'l' to '4',
                'm' to '5', 'n' to '5',
                'r' to '6'
            )
            val sb = StringBuilder()
            val lead = when (w[0]) {
                'g', 'j' -> 'j'
                'k', 'c', 'q' -> 'k'
                'p' -> if (w.startsWith("ph")) 'f' else 'p'
                'v' -> 'w'
                else -> w[0]
            }
            sb.append(lead)
            var lastCode = map[w[0]] ?: '0'
            for (i in 1 until w.length) {
                val c = map[w[i]] ?: continue
                if (c != lastCode) {
                    sb.append(c)
                    if (sb.length >= 4) break
                }
                lastCode = c
            }
            while (sb.length < 4) sb.append('0')
            return sb.toString()
        }

        private fun buildPhoneticVariants(wakeName: String): List<String> {
            val raw = wakeName.trim().lowercase().replace(WHITESPACE_RX, " ").ifEmpty { "lucy" }
            val core = raw.replace(PREFIX_WAKE_RX, "").trim().ifEmpty { raw }
            val latinCore = devanagariToLatin(core).replace(WHITESPACE_RX, " ").trim()
            val compactNorm = NON_ALNUM_RX.replace(latinCore, "")
            val list = linkedSetOf<String>()

            when {
                compactNorm == "hinata" || core == "हिनाता" -> list.addAll(DEFAULT_HINATA_VARIANTS)
                compactNorm == "ld" || latinCore == "l d" || core in listOf("एलडी", "एल्डी", "एल डी", "एल दी") -> list.addAll(LD_VARIANTS)
                compactNorm == "jarvis" || core in listOf("जार्विस", "जर्विस") -> list.addAll(JARVIS_VARIANTS)
                compactNorm == "lucy" || compactNorm == "lusi" || compactNorm == "luci" || core in listOf("लूसी", "लुसी", "ल्यूसी") -> {
                    list.addAll(LUCY_VARIANTS)
                    // Also recognize "Hinata" if spoken out of habit after rebrand to Lucy
                    list.addAll(DEFAULT_HINATA_VARIANTS)
                }
                compactNorm == "mary" || core in listOf("मैरी", "मेरी") -> list.addAll(MARY_VARIANTS)
            }

            list.add(raw)
            list.add(core)
            if (latinCore.length >= 2) {
                list.add("hey $latinCore")
                list.add("hi $latinCore")
                list.add("ok $latinCore")
                list.add("hello $latinCore")
                list.add(latinCore)
            }
            list.add("hey $core")
            list.add("hi $core")
            list.add("ok $core")
            list.add("ओके $core")
            list.add("हे $core")
            if (compactNorm.length >= 3) list.add(compactNorm)
            return list.sortedByDescending { it.length }
        }

        private fun levenshteinDistance(a: String, b: String, maxAllowed: Int): Int {
            if (a == b) return 0
            if (abs(a.length - b.length) > maxAllowed) return maxAllowed + 1
            val prev = IntArray(b.length + 1) { it }
            val cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                var rowMin = cur[0]
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
                    if (cur[j] < rowMin) rowMin = cur[j]
                }
                if (rowMin > maxAllowed) return maxAllowed + 1
                System.arraycopy(cur, 0, prev, 0, prev.size)
            }
            return prev[b.length]
        }

        fun extractWakeMatch(rawText: String, wakeName: String = "Hinata"): WakeMatchResult {
            if (rawText.isBlank()) return WakeMatchResult(false)
            val cleaned = rawText.trim().lowercase()
                .replace(WHITESPACE_RX, " ")
                .trim()
            if (cleaned.isEmpty()) return WakeMatchResult(false)
            val latinSentence = devanagariToLatin(cleaned).replace(WHITESPACE_RX, " ").trim()

            // 1. Exact & Indian-STT alias family variants (checks both raw & Devanagari-transliterated text)
            val variants = buildPhoneticVariants(wakeName)
            for (variant in variants) {
                val escaped = Regex.escape(variant)
                val rx = Regex("(?:^|\\s)($escaped)(?:[,!?.:\\s]+(.*))?$")
                val m = rx.find(cleaned)
                if (m != null) {
                    val trailing = m.groupValues.getOrNull(2)?.trim().orEmpty()
                    return WakeMatchResult(true, variant, trailing)
                }
                if (latinSentence != cleaned) {
                    val ml = rx.find(latinSentence)
                    if (ml != null) {
                        val rawToks = cleaned.split(" ")
                        val latinPrefixCount = latinSentence.substring(0, ml.range.last + 1)
                            .trim().split(" ").count { it.isNotBlank() }
                        val rawTrailing = if (rawToks.size >= latinPrefixCount) {
                            rawToks.drop(latinPrefixCount).joinToString(" ").trim()
                        } else {
                            ml.groupValues.getOrNull(2)?.trim().orEmpty()
                        }
                        return WakeMatchResult(true, variant, rawTrailing)
                    }
                }
            }

            // 2. Universal Phonetic + Soundex + Adaptive Levenshtein Matcher for ANY custom wake name
            val rawCore = wakeName.trim().lowercase().replace(PREFIX_WAKE_RX, "").trim()
            val latinCore = devanagariToLatin(rawCore)
            val normCore = NON_ALNUM_RX.replace(latinCore, "")
            val corePhon = phoneticKey(latinCore)
            val coreSoundex = soundexKey(latinCore)
            if (normCore.length < 2) return WakeMatchResult(false)

            val rawTokens = cleaned.split(" ").filter { it.isNotBlank() }
            val maxFuzzy = when {
                normCore.length >= 5 -> 2
                normCore.length >= 3 -> 1
                else -> 0 // 2-char names like LD match strictly via exact / alias / "l d" / "eldi"
            }

            for (idx in rawTokens.indices) {
                val tokRaw = rawTokens[idx].replace(PUNCT_CLEAN_RX, "")
                val tokLatin = devanagariToLatin(tokRaw)
                val tokNorm = NON_ALNUM_RX.replace(tokLatin, "")
                if (tokNorm.isEmpty()) continue

                // Single-token check
                val matchedSingle = when {
                    tokNorm == normCore -> true
                    corePhon.length >= 3 && phoneticKey(tokLatin) == corePhon -> true
                    maxFuzzy > 0 && tokNorm.length >= 3 && levenshteinDistance(tokNorm, normCore, maxFuzzy) <= maxFuzzy -> true
                    corePhon.length >= 4 && phoneticKey(tokLatin).let { tp ->
                        tp.length >= 3 && levenshteinDistance(tp, corePhon, 1) <= 1
                    } -> true
                    normCore.length >= 4 && tokNorm.length >= 3 &&
                        soundexKey(tokLatin) == coreSoundex &&
                        levenshteinDistance(tokNorm, normCore, 2) <= 2 -> true
                    else -> false
                }
                if (matchedSingle) {
                    val trailing = rawTokens.drop(idx + 1).joinToString(" ").trim()
                    return WakeMatchResult(true, tokRaw, trailing)
                }

                // 2-token bigram check (handles split transcriptions like "l d", "hi nata", "find hub")
                if (idx + 1 < rawTokens.size) {
                    val nextRaw = rawTokens[idx + 1].replace(PUNCT_CLEAN_RX, "")
                    val pairLatin = "${devanagariToLatin(tokRaw)} ${devanagariToLatin(nextRaw)}".trim()
                    val pairNorm = NON_ALNUM_RX.replace(pairLatin, "")
                    val pairPhon = phoneticKey(pairLatin)
                    val matchedPair = pairNorm == normCore ||
                        (corePhon.length >= 3 && pairPhon == corePhon) ||
                        (maxFuzzy > 0 && pairNorm.length >= 3 && levenshteinDistance(pairNorm, normCore, 1) <= 1)
                    if (matchedPair) {
                        val trailing = rawTokens.drop(idx + 2).joinToString(" ").trim()
                        return WakeMatchResult(true, "$tokRaw $nextRaw", trailing)
                    }
                }
            }
            return WakeMatchResult(false)
        }

        fun stripLeadingWakeWord(rawText: String, wakeName: String = "Hinata"): String {
            val match = extractWakeMatch(rawText, wakeName)
            return if (match.matched) {
                match.inlineCommand.trim().ifEmpty { rawText.trim() }
            } else {
                rawText.trim()
            }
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
