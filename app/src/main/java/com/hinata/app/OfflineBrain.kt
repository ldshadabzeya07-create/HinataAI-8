package com.hinata.app

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

data class OfflineBrainReply(
    val title: String,
    val displayText: String,
    val speakText: String
)

/**
 * 100% Offline Brain Utilities (zero Gemini network calls):
 * - Hindi/Hinglish/English Calculator ("245 guna 18 kitna hota hai", "2500 ka 18 percent")
 * - Unit Conversions (km<->m, km<->miles, kg<->g, C<->F, hours<->min)
 * - Date/Day/Time & Offline Exam Coach flashcard lookup.
 */
object OfflineBrain {

    private val PERCENT_OF_RX = Regex(
        "(-?\\d+(?:\\.\\d+)?)\\s*(?:ka|of|के|का)\\s*(-?\\d+(?:\\.\\d+)?)\\s*(?:%|percent|pratishat|प्रतिशत|परसेंट)",
        RegexOption.IGNORE_CASE
    )
    private val SQRT_RX = Regex(
        "(?:(-?\\d+(?:\\.\\d+)?)\\s*(?:ka|of|का)?\\s*(?:square\\s*root|vargmul|वर्गमूल)|(?:square\\s*root|sqrt)\\s*(?:of)?\\s*(-?\\d+(?:\\.\\d+)?))",
        RegexOption.IGNORE_CASE
    )
    private val SQUARE_RX = Regex(
        "(-?\\d+(?:\\.\\d+)?)\\s*(?:ka|of|का)?\\s*(?:square|varg|स्क्वायर|वर्ग)",
        RegexOption.IGNORE_CASE
    )
    private val MATH_OP_HINT_RX = Regex(
        "(?:\\d\\s*[+\\-*/×÷^]|\\b(?:guna|gunna|into|multiply|multiplied|bhag|bhaag|divide|divided|jod|jodo|plus|ghatao|minus|गुना|गुणा|भाग|जोड़|घटा)\\b)",
        RegexOption.IGNORE_CASE
    )
    private val UNIT_RX = Regex(
        "(-?\\d+(?:\\.\\d+)?)\\s*(km|kilometer|kilometers|kilometre|m|meter|meters|metre|cm|centimeter|mm|mile|miles|foot|feet|ft|inch|inches|kg|kilogram|kilograms|g|gram|grams|lb|lbs|pound|pounds|c|celsius|centigrade|f|fahrenheit|k|kelvin|gb|mb|kb|hr|hrs|hour|hours|ghanta|ghante|min|mins|minute|minutes|sec|secs|second|seconds)\\b.*\\b(?:mein|me|in|to|into|kitne|kitna|convert|बदल|कितने)\\s*(?:kitne|kitna)?\\s*(km|kilometer|kilometers|kilometre|m|meter|meters|metre|cm|centimeter|mm|mile|miles|foot|feet|ft|inch|inches|kg|kilogram|kilograms|g|gram|grams|lb|lbs|pound|pounds|c|celsius|centigrade|f|fahrenheit|k|kelvin|gb|mb|kb|hr|hrs|hour|hours|ghanta|ghante|min|mins|minute|minutes|sec|secs|second|seconds)?",
        RegexOption.IGNORE_CASE
    )
    private val DATE_DAY_RX = Regex(
        "(?:aaj\\s+(?:kya|kaun\\s*sa|kaunsi)\\s+(?:din|date|tarikh|tareekh|day)|today'?s?\\s*(?:date|day)|aaj\\s+ki\\s+(?:date|tarikh|tareekh)|आज\\s+(?:कौन\\s*सा\\s*दिन|क्या\\s*तारीख|की\\s*तारीख))",
        RegexOption.IGNORE_CASE
    )

    fun isOfflineBrainQuery(raw: String): Boolean {
        val l = raw.trim().lowercase(Locale.ROOT)
        if (l.isEmpty() || l.length > 140) return false
        return DATE_DAY_RX.containsMatchIn(l) ||
            PERCENT_OF_RX.containsMatchIn(l) ||
            SQRT_RX.containsMatchIn(l) ||
            SQUARE_RX.containsMatchIn(l) ||
            UNIT_RX.containsMatchIn(l) ||
            (MATH_OP_HINT_RX.containsMatchIn(l) && Regex("\\d").containsMatchIn(l))
    }

    fun tryEvaluate(context: Context, raw: String): OfflineBrainReply? {
        val l = raw.trim()
        if (DATE_DAY_RX.containsMatchIn(l)) {
            val dayStr = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale("en", "IN")).format(Date())
            val timeStr = SimpleDateFormat("h:mm a", Locale("en", "IN")).format(Date())
            val txt = "Aaj $dayStr hai Boss, aur abhi $timeStr baj rahe hain."
            return OfflineBrainReply("📅 Live Date & Day", txt, txt)
        }

        PERCENT_OF_RX.find(l)?.let { m ->
            val base = m.groupValues[1].toDoubleOrNull()
            val pct = m.groupValues[2].toDoubleOrNull()
            if (base != null && pct != null) {
                val res = (base * pct) / 100.0
                val fRes = fmtNum(res)
                val txt = "${fmtNum(base)} ka ${fmtNum(pct)}% = $fRes"
                return OfflineBrainReply("🧮 Offline Calculator", txt, "$txt hota hai Boss.")
            }
        }

        SQRT_RX.find(l)?.let { m ->
            val v = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toDoubleOrNull()
            if (v != null && v >= 0.0) {
                val fRes = fmtNum(sqrt(v))
                val txt = "√${fmtNum(v)} = $fRes"
                return OfflineBrainReply("🧮 Offline Calculator", txt, "${fmtNum(v)} ka square root $fRes hota hai.")
            }
        }

        SQUARE_RX.find(l)?.let { m ->
            val v = m.groupValues[1].toDoubleOrNull()
            if (v != null) {
                val fRes = fmtNum(v * v)
                val txt = "${fmtNum(v)}² = $fRes"
                return OfflineBrainReply("🧮 Offline Calculator", txt, "${fmtNum(v)} ka square $fRes hota hai.")
            }
        }

        tryUnitConversion(l)?.let { return it }

        if (MATH_OP_HINT_RX.containsMatchIn(l) && Regex("\\d").containsMatchIn(l)) {
            val normalizedExpr = normalizeMathWords(l)
            val result = evalSafeArithmetic(normalizedExpr)
            if (result != null && result.isFinite()) {
                val fRes = fmtNum(result)
                val displayExpr = normalizedExpr.replace(" ", "")
                return OfflineBrainReply("🧮 Offline Calculator", "$displayExpr = $fRes", "Jawab hai $fRes Boss.")
            }
        }

        return null
    }

    private fun tryUnitConversion(raw: String): OfflineBrainReply? {
        val m = UNIT_RX.find(raw) ?: return null
        val valNum = m.groupValues[1].toDoubleOrNull() ?: return null
        val fromU = normUnit(m.groupValues[2])
        var toU = normUnit(m.groupValues[3])
        if (fromU.isEmpty()) return null
        if (toU.isEmpty()) {
            toU = when (fromU) {
                "km" -> "m"
                "m" -> "cm"
                "kg" -> "g"
                "g" -> "kg"
                "c" -> "f"
                "f" -> "c"
                "gb" -> "mb"
                "hr" -> "min"
                "min" -> "sec"
                else -> ""
            }
        }
        if (toU.isEmpty() || fromU == toU) return null

        val converted: Double? = when {
            fromU == "km" && toU == "m" -> valNum * 1000.0
            fromU == "m" && toU == "km" -> valNum / 1000.0
            fromU == "km" && toU == "mile" -> valNum * 0.621371
            fromU == "mile" && toU == "km" -> valNum * 1.60934
            fromU == "m" && toU == "cm" -> valNum * 100.0
            fromU == "cm" && toU == "m" -> valNum / 100.0
            fromU == "ft" && toU == "m" -> valNum * 0.3048
            fromU == "m" && toU == "ft" -> valNum / 0.3048
            fromU == "inch" && toU == "cm" -> valNum * 2.54
            fromU == "cm" && toU == "inch" -> valNum / 2.54
            fromU == "kg" && toU == "g" -> valNum * 1000.0
            fromU == "g" && toU == "kg" -> valNum / 1000.0
            fromU == "kg" && toU == "lb" -> valNum * 2.20462
            fromU == "lb" && toU == "kg" -> valNum / 2.20462
            fromU == "c" && toU == "f" -> (valNum * 9.0 / 5.0) + 32.0
            fromU == "f" && toU == "c" -> (valNum - 32.0) * 5.0 / 9.0
            fromU == "c" && toU == "k" -> valNum + 273.15
            fromU == "k" && toU == "c" -> valNum - 273.15
            fromU == "gb" && toU == "mb" -> valNum * 1024.0
            fromU == "mb" && toU == "gb" -> valNum / 1024.0
            fromU == "hr" && toU == "min" -> valNum * 60.0
            fromU == "min" && toU == "hr" -> valNum / 60.0
            fromU == "min" && toU == "sec" -> valNum * 60.0
            fromU == "sec" && toU == "min" -> valNum / 60.0
            else -> null
        } ?: return null

        val outNum = fmtNum(converted)
        val txt = "${fmtNum(valNum)} $fromU = $outNum $toU"
        return OfflineBrainReply("📐 Unit Converter", txt, "${fmtNum(valNum)} $fromU barabar $outNum $toU hota hai.")
    }

    private fun normUnit(uRaw: String): String {
        return when (uRaw.trim().lowercase(Locale.ROOT)) {
            "km", "kilometer", "kilometers", "kilometre" -> "km"
            "m", "meter", "meters", "metre" -> "m"
            "cm", "centimeter" -> "cm"
            "mm" -> "mm"
            "mile", "miles" -> "mile"
            "ft", "foot", "feet" -> "ft"
            "inch", "inches" -> "inch"
            "kg", "kilogram", "kilograms" -> "kg"
            "g", "gram", "grams" -> "g"
            "lb", "lbs", "pound", "pounds" -> "lb"
            "c", "celsius", "centigrade" -> "c"
            "f", "fahrenheit" -> "f"
            "k", "kelvin" -> "k"
            "gb" -> "gb"
            "mb" -> "mb"
            "hr", "hrs", "hour", "hours", "ghanta", "ghante" -> "hr"
            "min", "mins", "minute", "minutes" -> "min"
            "sec", "secs", "second", "seconds" -> "sec"
            else -> ""
        }
    }

    private fun normalizeMathWords(src: String): String {
        var s = src.lowercase(Locale.ROOT)
            .replace("×", "*")
            .replace("÷", "/")
            .replace(Regex("\\b(?:guna|gunna|into|multiply\\s+by|multiplied\\s+by|multiply|गुना|गुणा)\\b"), "*")
            .replace(Regex("\\b(?:bhag|bhaag|divide\\s+by|divided\\s+by|divide|भाग)\\b"), "/")
            .replace(Regex("\\b(?:jod|jodo|plus|add|जोड़)\\b"), "+")
            .replace(Regex("\\b(?:ghatao|minus|subtract|घटा)\\b"), "-")
            .replace(Regex("(?<=\\d)\\s*x\\s*(?=\\d)"), "*")
        s = s.replace(Regex("[^0-9.+\\-*/()]"), " ").replace(Regex("\\s+"), " ").trim()
        return s
    }

    private class ExprParser(private val compact: String) {
        private var pos = 0

        fun parse(): Double? {
            return try {
                val res = parseExpression()
                if (pos != compact.length || res.isNaN() || res.isInfinite()) null else res
            } catch (_: Exception) {
                null
            }
        }

        private fun peek(): Char = if (pos < compact.length) compact[pos] else '\u0000'

        private fun eat(c: Char): Boolean {
            if (peek() == c) {
                pos++
                return true
            }
            return false
        }

        private fun parseExpression(): Double {
            var x = parseTerm()
            while (true) {
                x = when {
                    eat('+') -> x + parseTerm()
                    eat('-') -> x - parseTerm()
                    else -> return x
                }
            }
        }

        private fun parseTerm(): Double {
            var x = parseFactor()
            while (true) {
                x = when {
                    eat('*') -> x * parseFactor()
                    eat('/') -> {
                        val d = parseFactor()
                        if (d == 0.0) return Double.NaN else x / d
                    }
                    else -> return x
                }
            }
        }

        private fun parseFactor(): Double {
            if (eat('+')) return parseFactor()
            if (eat('-')) return -parseFactor()
            if (eat('(')) {
                val inner = parseExpression()
                if (!eat(')')) return Double.NaN
                return inner
            }
            val start = pos
            while (pos < compact.length && (compact[pos] in '0'..'9' || compact[pos] == '.')) pos++
            if (start == pos) return Double.NaN
            return compact.substring(start, pos).toDoubleOrNull() ?: Double.NaN
        }
    }

    private fun evalSafeArithmetic(expr: String): Double? {
        if (expr.isEmpty()) return null
        val compact = expr.replace(" ", "")
        if (!compact.any { it in "+-*/" }) return null
        return ExprParser(compact).parse()
    }

    private fun fmtNum(d: Double): String {
        val roundedLong = d.toLong()
        return if (kotlin.math.abs(d - roundedLong.toDouble()) < 1e-6 && kotlin.math.abs(d) < 1e14) {
            roundedLong.toString()
        } else {
            String.format(Locale.US, "%.2f", d).trimEnd('0').trimEnd('.')
        }
    }
}
