package com.hinata.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.Inflater

/**
 * Pure-Kotlin PDF Text Extractor & Study Q&A Splitter (zero third-party PDF libraries).
 * 1) Extracts uncompressed & FlateDecode text streams directly via java.util.zip.Inflater.
 * 2) Falls back seamlessly to PdfRenderer + Gemini Vision OCR when a PDF is scanned/CID-encoded.
 * 3) Splits extracted material into structured Q&A pairs for HinataExamCoachDb.
 */
object HinataPdfTextExtractor {

    private const val MAX_PDF_BYTES = 16 * 1024 * 1024
    private const val MAX_DECOMPRESSED_STREAM_BYTES = 2 * 1024 * 1024
    private const val MAX_TOTAL_TEXT_CHARS = 36_000
    private const val VISION_MAX_PAGES = 15
    private const val VISION_CHUNK_SIZE = 3
    private const val VISION_MAX_WIDTH = 900
    private const val VISION_JPEG_QUALITY = 70
    private const val VISION_CHUNK_PAUSE_MS = 1500L

    data class QaPair(
        val question: String,
        val answer: String
    )

    data class PdfImportResult(
        val ok: Boolean,
        val method: String,
        val rawText: String,
        val qaPairs: List<QaPair>,
        val error: String = ""
    )

    fun extractPdfToQaBlocking(
        context: Context,
        uri: Uri,
        apiKey: String,
        docName: String,
        subjectName: String
    ): PdfImportResult {
        val localText = extractTextPureKotlin(context, uri)
        val localReadable = isReadableStudyText(localText)

        if (localReadable) {
            val parsedLocal = splitTextIntoQaPairs(localText, subjectName)
            if (parsedLocal.size >= 2) {
                return PdfImportResult(
                    ok = true,
                    method = "Pure-Kotlin PDF Stream",
                    rawText = localText,
                    qaPairs = parsedLocal
                )
            }
            if (apiKey.isNotBlank() && isNetworkAvailable(context)) {
                val aiQa = convertNotesTextToQaWithGemini(context, apiKey, localText, docName, subjectName)
                if (aiQa.isNotEmpty()) {
                    return PdfImportResult(
                        ok = true,
                        method = "Pure-Kotlin PDF + AI Q&A",
                        rawText = localText,
                        qaPairs = aiQa
                    )
                }
            }
            if (parsedLocal.isNotEmpty()) {
                return PdfImportResult(
                    ok = true,
                    method = "Pure-Kotlin PDF Chunk",
                    rawText = localText,
                    qaPairs = parsedLocal
                )
            }
        }

        // Scanned / image-based / custom-CID PDF -> PdfRenderer + Chunked Gemini Vision OCR
        if (apiKey.isBlank() || !isNetworkAvailable(context)) {
            return PdfImportResult(
                ok = false,
                method = "Vision OCR Blocked",
                rawText = "",
                qaPairs = emptyList(),
                error = "Vision OCR ke liye internet aur Gemini API Key zaroori hai"
            )
        }

        val pages = renderPdfPagesChunkedBase64(context, uri, maxPages = VISION_MAX_PAGES)
        if (pages.isEmpty()) {
            return PdfImportResult(
                ok = false,
                method = "Render Failed",
                rawText = "",
                qaPairs = emptyList(),
                error = "Yeh PDF open ya render nahi ho saki."
            )
        }

        val (visionQa, visionErr) = extractQaViaGeminiVision(context, apiKey, pages, docName, subjectName)
        if (visionQa.isNotEmpty()) {
            val joined = visionQa.joinToString("\n\n") { "Q: ${it.question}\nAns: ${it.answer}" }
            return PdfImportResult(
                ok = true,
                method = "PdfRenderer + Vision OCR",
                rawText = joined,
                qaPairs = visionQa
            )
        }

        return PdfImportResult(
            ok = false,
            method = "Failed",
            rawText = "",
            qaPairs = emptyList(),
            error = visionErr.ifEmpty { "Is PDF se readable text ya questions nahi nikal sake." }
        )
    }

    private fun isNetworkAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun renderPdfPagesChunkedBase64(
        context: Context,
        uri: Uri,
        maxPages: Int = VISION_MAX_PAGES
    ): List<String> {
        val out = mutableListOf<String>()
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        try {
            pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return emptyList()
            renderer = PdfRenderer(pfd)
            val count = renderer.pageCount.coerceAtMost(maxPages)
            for (i in 0 until count) {
                var page: PdfRenderer.Page? = null
                var bmp: Bitmap? = null
                try {
                    page = renderer.openPage(i)
                    val srcW = page.width.coerceAtLeast(1)
                    val srcH = page.height.coerceAtLeast(1)
                    val scale = (VISION_MAX_WIDTH.toFloat() / srcW.toFloat()).coerceAtMost(1.5f)
                    val w = (srcW * scale).toInt().coerceIn(1, VISION_MAX_WIDTH)
                    val h = ((srcH.toFloat() / srcW.toFloat()) * w).toInt().coerceIn(1, 1400)
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    Canvas(bmp).drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, VISION_JPEG_QUALITY, baos)
                    out.add(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                } finally {
                    try { page?.close() } catch (_: Exception) {}
                    try { bmp?.recycle() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            return out
        } finally {
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
        return out
    }

    /**
     * Scans PDF byte streams (`stream ... endstream`), inflates compressed FlateDecode streams,
     * and extracts readable BT..ET text blocks (`Tj`, `TJ`, `'`, `"`).
     */
    fun extractTextPureKotlin(context: Context, uri: Uri): String {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { inp ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                while (total < MAX_PDF_BYTES) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    val keep = minOf(n, MAX_PDF_BYTES - total)
                    out.write(buf, 0, keep)
                    total += keep
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        } ?: return ""

        if (bytes.size < 16) return ""
        val latinRaw = String(bytes, Charsets.ISO_8859_1)
        val outSb = StringBuilder()

        // Always scan direct uncompressed text operators first as a safety net
        extractOperatorsFromLatinStream(latinRaw, outSb)

        var searchPos = 0
        while (searchPos < latinRaw.length && outSb.length < MAX_TOTAL_TEXT_CHARS) {
            val stIdx = latinRaw.indexOf("stream", searchPos)
            if (stIdx < 0) break
            // Verify word boundary before "stream"
            val validPrev = stIdx == 0 || (latinRaw[stIdx - 1] !in 'a'..'z' && latinRaw[stIdx - 1] !in 'A'..'Z')
            var dataStart = stIdx + 6
            if (!validPrev || dataStart >= latinRaw.length) {
                searchPos = stIdx + 6
                continue
            }
            if (latinRaw[dataStart] == '\r' && dataStart + 1 < latinRaw.length && latinRaw[dataStart + 1] == '\n') {
                dataStart += 2
            } else if (latinRaw[dataStart] == '\n' || latinRaw[dataStart] == '\r') {
                dataStart += 1
            } else {
                searchPos = stIdx + 6
                continue
            }

            val endIdx = latinRaw.indexOf("endstream", dataStart)
            if (endIdx < 0) break

            var dataEnd = endIdx
            while (dataEnd > dataStart && (latinRaw[dataEnd - 1] == '\n' || latinRaw[dataEnd - 1] == '\r')) {
                dataEnd--
            }
            val len = dataEnd - dataStart
            if (len in 8..(MAX_PDF_BYTES / 2)) {
                val dictStart = (stIdx - 280).coerceAtLeast(0)
                val dictSlice = latinRaw.substring(dictStart, stIdx)
                val isImage = dictSlice.contains("/Image") || dictSlice.contains("/DCTDecode") || dictSlice.contains("/JPXDecode")
                if (!isImage) {
                    val isFlate = dictSlice.contains("/FlateDecode")
                    val inflated = if (isFlate) {
                        tryInflate(bytes, dataStart, len)
                    } else {
                        null
                    }
                    val streamStr = if (inflated != null) {
                        String(inflated, Charsets.ISO_8859_1)
                    } else {
                        latinRaw.substring(dataStart, dataEnd)
                    }
                    if (streamStr.contains("Tj") || streamStr.contains("TJ") || streamStr.contains("BT")) {
                        extractOperatorsFromLatinStream(streamStr, outSb)
                    }
                }
            }
            searchPos = endIdx + 9
        }

        return outSb.toString()
            .replace(Regex("[ \\t\\x0B\\f]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
            .take(MAX_TOTAL_TEXT_CHARS)
    }

    private fun tryInflate(src: ByteArray, offset: Int, length: Int): ByteArray? {
        for (nowrap in listOf(false, true)) {
            val inf = Inflater(nowrap)
            try {
                inf.setInput(src, offset, length)
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var totalOut = 0
                while (!inf.finished() && totalOut < MAX_DECOMPRESSED_STREAM_BYTES) {
                    val count = inf.inflate(buf)
                    if (count == 0) {
                        if (inf.needsInput() || inf.needsDictionary()) break
                        break
                    }
                    baos.write(buf, 0, count)
                    totalOut += count
                }
                if (totalOut > 0) return baos.toByteArray()
            } catch (_: Exception) {
            } finally {
                try { inf.end() } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun extractOperatorsFromLatinStream(stream: String, out: StringBuilder) {
        var i = 0
        val n = stream.length
        while (i < n && out.length < MAX_TOTAL_TEXT_CHARS) {
            val ch = stream[i]
            if (ch == '(') {
                val decoded = StringBuilder()
                i++
                var depth = 1
                while (i < n && depth > 0) {
                    val c = stream[i]
                    if (c == '\\' && i + 1 < n) {
                        val next = stream[i + 1]
                        when (next) {
                            'n' -> { decoded.append('\n'); i += 2 }
                            'r' -> { decoded.append('\n'); i += 2 }
                            't' -> { decoded.append(' '); i += 2 }
                            '(', ')', '\\' -> { decoded.append(next); i += 2 }
                            in '0'..'7' -> {
                                var endOct = i + 2
                                while (endOct < n && endOct < i + 4 && stream[endOct] in '0'..'7') {
                                    endOct++
                                }
                                val octVal = stream.substring(i + 1, endOct).toIntOrNull(8) ?: 32
                                decoded.append(octVal.toChar())
                                i = endOct
                            }
                            else -> { decoded.append(next); i += 2 }
                        }
                    } else if (c == '(') {
                        depth++
                        decoded.append('(')
                        i++
                    } else if (c == ')') {
                        depth--
                        if (depth > 0) decoded.append(')')
                        i++
                    } else {
                        decoded.append(c)
                        i++
                    }
                }
                // Check nearby PDF text operator (`Tj`, `'`, `"`, or array before `TJ`)
                val lookAheadEnd = (i + 36).coerceAtMost(n)
                val ahead = stream.substring(i, lookAheadEnd)
                val isTextOp = ahead.trimStart().let {
                    it.startsWith("Tj") || it.startsWith("'") || it.startsWith("\"") || ahead.contains("TJ")
                }
                val chunk = decoded.toString()
                if (isTextOp && chunk.isNotEmpty()) {
                    out.append(chunk)
                    if (!chunk.endsWith('\n') && !chunk.endsWith(' ')) {
                        out.append(' ')
                    }
                }
                continue
            }
            if (ch == '<' && i + 1 < n && stream[i + 1] != '<') {
                val close = stream.indexOf('>', i + 1)
                if (close > i + 1 && close - i < 2048) {
                    val hexRaw = stream.substring(i + 1, close).replace(Regex("\\s+"), "")
                    val lookAheadEnd = (close + 1 + 24).coerceAtMost(n)
                    val ahead = stream.substring(close + 1, lookAheadEnd)
                    if (hexRaw.matches(Regex("[0-9A-Fa-f]{4,}")) &&
                        (ahead.trimStart().startsWith("Tj") || ahead.contains("TJ"))
                    ) {
                        val decodedHex = decodePdfHexString(hexRaw)
                        if (decodedHex.isNotBlank()) {
                            out.append(decodedHex).append(' ')
                        }
                    }
                    i = close + 1
                    continue
                }
            }
            if (ch == 'T' && i + 1 < n && (stream[i + 1] == 'd' || stream[i + 1] == 'D' || stream[i + 1] == '*')) {
                if (out.isNotEmpty() && out[out.length - 1] != '\n') {
                    out.append('\n')
                }
            }
            i++
        }
    }

    private fun decodePdfHexString(hex: String): String {
        val even = if (hex.length % 2 == 1) "${hex}0" else hex
        val byteList = ByteArray(even.length / 2)
        for (idx in byteList.indices) {
            byteList[idx] = even.substring(idx * 2, idx * 2 + 2).toIntOrNull(16)?.toByte() ?: 32
        }
        // Check UTF-16BE BOM (FE FF)
        if (byteList.size >= 4 && (byteList[0].toInt() and 0xFF) == 0xFE && (byteList[1].toInt() and 0xFF) == 0xFF) {
            val rawUtf = String(byteList, 2, byteList.size - 2, Charsets.UTF_16BE)
            return rawUtf.filter { !it.isISOControl() || it == '\n' || it == ' ' }
        }
        val ascii = String(byteList, Charsets.ISO_8859_1)
        val printable = ascii.count { it in ' '..'~' }
        return if (printable >= (ascii.length * 0.8)) ascii else ""
    }

    fun isReadableStudyText(text: String): Boolean {
        val clean = text.trim()
        if (clean.length < 70) return false
        var goodChars = 0
        var weirdChars = 0
        for (c in clean) {
            when {
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in '\u0900'..'\u097F' -> goodChars++
                c.isWhitespace() || c in ".,;:?!()-/+*='\"%\n" -> {}
                else -> weirdChars++
            }
        }
        val ratio = goodChars.toFloat() / clean.length.toFloat()
        return goodChars >= 65 && ratio >= 0.45f && weirdChars <= (goodChars * 0.25f)
    }

    private val QUESTION_START_RX = Regex(
        "^(?:Q(?:uestion)?\\s*\\.?\\s*\\d+\\s*[\\).:\\-]?|\\d{1,3}\\s*[\\).]\\s+|(?:Que|Ques)\\s*\\.?\\s*\\d*\\s*[:.\\-]?|प्रश्न\\s*\\d+\\s*[\\).:\\-]?)",
        RegexOption.IGNORE_CASE
    )
    private val ANSWER_PREFIX_RX = Regex(
        "^(?:Ans(?:wer)?|Sol(?:ution)?|उत्तर|हल)\\s*[:.\\-]\\s*",
        RegexOption.IGNORE_CASE
    )

    fun splitTextIntoQaPairs(rawText: String, subjectName: String): List<QaPair> {
        val lines = rawText.replace("\r\n", "\n")
            .split('\n')
            .map { it.trim() }
            .filter { it.length >= 3 }

        if (lines.isEmpty()) return emptyList()
        val pairs = mutableListOf<QaPair>()
        var curQ = StringBuilder()
        var curA = StringBuilder()
        var readingAnswer = false

        fun flushCurrent() {
            val q = curQ.toString().replace(Regex("\\s+"), " ").trim()
            val a = curA.toString().replace(Regex("\\s+"), " ").trim()
            if (q.length >= 8) {
                pairs.add(
                    QaPair(
                        question = q.take(420),
                        answer = a.ifEmpty { "Step-by-step concept revision for $subjectName." }.take(700)
                    )
                )
            }
            curQ = StringBuilder()
            curA = StringBuilder()
            readingAnswer = false
        }

        for (line in lines) {
            if (QUESTION_START_RX.containsMatchIn(line)) {
                flushCurrent()
                val stripped = line.replace(QUESTION_START_RX, "").trim()
                curQ.append(stripped.ifEmpty { line })
                readingAnswer = line.contains('?')
            } else if (ANSWER_PREFIX_RX.containsMatchIn(line)) {
                readingAnswer = true
                val ansBody = line.replace(ANSWER_PREFIX_RX, "").trim()
                if (ansBody.isNotEmpty()) {
                    if (curA.isNotEmpty()) curA.append(' ')
                    curA.append(ansBody)
                }
            } else if (curQ.isNotEmpty() && !readingAnswer && line.endsWith('?') && line.length <= 220) {
                curQ.append(' ').append(line)
                readingAnswer = true
            } else if (curQ.isNotEmpty()) {
                readingAnswer = true
                if (curA.isNotEmpty()) curA.append(' ')
                curA.append(line)
            } else if (line.endsWith('?') && line.length >= 12) {
                flushCurrent()
                curQ.append(line)
                readingAnswer = true
            }
            if (pairs.size >= 40) break
        }
        flushCurrent()

        if (pairs.isNotEmpty()) return pairs.take(35)

        // Fallback: split study notes cleanly into digestible concept revision cards
        val joined = lines.joinToString("\n").trim()
        val blocks = joined.split(Regex("(?<=\\.)\\s+(?=[A-Z0-9\\u0900-\\u097F])"))
        val chunked = mutableListOf<QaPair>()
        val buf = StringBuilder()
        for (sent in blocks) {
            if (buf.length + sent.length > 340 && buf.isNotEmpty()) {
                val txt = buf.toString().trim()
                val firstTopic = txt.split(Regex("\\s+")).take(7).joinToString(" ")
                chunked.add(QaPair("$subjectName Concept: $firstTopic?", txt))
                buf.clear()
                if (chunked.size >= 20) break
            }
            if (buf.isNotEmpty()) buf.append(' ')
            buf.append(sent)
        }
        if (buf.isNotEmpty() && chunked.size < 20) {
            val txt = buf.toString().trim()
            val firstTopic = txt.split(Regex("\\s+")).take(7).joinToString(" ")
            chunked.add(QaPair("$subjectName Concept: $firstTopic?", txt))
        }
        return chunked
    }

    private fun extractQaViaGeminiVision(
        context: Context,
        apiKey: String,
        pagesBase64: List<String>,
        docName: String,
        subjectName: String
    ): Pair<List<QaPair>, String> {
        val chunks = pagesBase64.take(VISION_MAX_PAGES).chunked(VISION_CHUNK_SIZE)
        val accumulated = mutableListOf<QaPair>()
        val seenQuestions = HashSet<String>()
        var lastError = ""

        for ((chunkIdx, chunkPages) in chunks.withIndex()) {
            if (chunkIdx > 0) {
                try {
                    Thread.sleep(VISION_CHUNK_PAUSE_MS)
                } catch (_: Exception) {}
            }
            val startPage = (chunkIdx * VISION_CHUNK_SIZE) + 1
            val endPage = startPage + chunkPages.size - 1
            val parts = JSONArray().apply {
                put(
                    JSONObject().put(
                        "text",
                        "You are Board Exam 2027 study extractor for subject '$subjectName' (file: $docName, pages $startPage-$endPage). " +
                            "Extract all high-yield Questions and concise step-by-step Answers from these PDF pages. " +
                            "If pages contain notes instead of numbered questions, turn each key concept/formula into a clear Exam Question + concise Answer. " +
                            "Reply STRICTLY as a JSON object with NO markdown: {\"items\":[{\"question\":\"...\",\"answer\":\"...\"}]}"
                    )
                )
                for (b64 in chunkPages) {
                    put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", b64)
                    }))
                }
            }
            val contents = JSONArray().put(JSONObject().put("parts", parts))
            val res = HinataAiRouter.generateContentWithFallback(
                context = context,
                apiKey = apiKey,
                contents = contents,
                responseMimeType = "application/json",
                connectTimeoutMs = 6000,
                readTimeoutMs = 15000,
                overallBudgetMs = 24000L
            )
            if (!res.ok) {
                lastError = res.errorMessage.ifEmpty { "Vision OCR request failed" }
                break
            }
            val parsedChunk = parseQaJsonArray(res.text)
            for (qa in parsedChunk) {
                val key = qa.question.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()
                if (key.isNotEmpty() && seenQuestions.add(key)) {
                    accumulated.add(qa)
                }
            }
        }
        return accumulated to lastError
    }

    private fun convertNotesTextToQaWithGemini(
        context: Context,
        apiKey: String,
        notesText: String,
        docName: String,
        subjectName: String
    ): List<QaPair> {
        val parts = JSONArray().put(
            JSONObject().put(
                "text",
                "Convert these $subjectName Board Exam 2027 notes ($docName) into up to 18 crisp Q&A items for active recall mastery. " +
                    "Reply ONLY as JSON: {\"items\":[{\"question\":\"...\",\"answer\":\"...\"}]}\n\nNotes:\n${notesText.take(9000)}"
            )
        )
        val contents = JSONArray().put(JSONObject().put("parts", parts))
        val res = HinataAiRouter.generateContentWithFallback(
            context = context,
            apiKey = apiKey,
            contents = contents,
            responseMimeType = "application/json",
            connectTimeoutMs = 4500,
            readTimeoutMs = 9000,
            overallBudgetMs = 14000L
        )
        if (!res.ok) return emptyList()
        return parseQaJsonArray(res.text)
    }

    private fun parseQaJsonArray(rawText: String): List<QaPair> {
        val clean = rawText
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return try {
            val arr = if (clean.startsWith("[")) {
                JSONArray(clean)
            } else {
                JSONObject(clean).optJSONArray("items") ?: JSONArray()
            }
            val out = mutableListOf<QaPair>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val q = obj.optString("question", "").trim()
                val a = obj.optString("answer", "").trim()
                if (q.length >= 6) {
                    out.add(QaPair(q.take(420), a.ifEmpty { "Concept revision." }.take(700)))
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
