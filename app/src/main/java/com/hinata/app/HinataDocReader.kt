package com.hinata.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Hinata v31.0 PDF & Notes Audio Reader + One-Tap Screen Translator/Summarizer.
 * Uses Android's built-in PdfRenderer (zero extra dependencies) + self-healing HinataAiRouter
 * on a background executor with bounded bitmap allocation.
 */
object HinataDocReader {

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun translateOrSummarizeScreenAsync(
        apiKey: String,
        screenText: String,
        isOwner: Boolean,
        onResult: (String) -> Unit
    ) {
        val cleanScreen = screenText.trim().take(3500)
        if (!HinataAccessibilityService.hasReadableScreenText(cleanScreen)) {
            mainHandler.post { onResult("Abhi screen par padhne layak koi text nahi dikh raha.") }
            return
        }
        val key = apiKey.trim()
        if (key.isEmpty()) {
            mainHandler.post { onResult(cleanScreen.take(280)) }
            return
        }
        bgExecutor.execute {
            val prompt = "Translate and summarize ONLY the key content on this screen into 3 crisp, direct Roman Hinglish lines (plain text, ZERO filler intros like 'Ji sir...', NO markdown stars or bullets). Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9), never Devanagari numerals.\n\nScreen Text:\n$cleanScreen"
            val out = CommandParser.normalizeDigitsToEnglish(callGeminiTextBlocking(key, prompt) ?: cleanScreen.take(280))
            mainHandler.post { onResult(out) }
        }
    }

    fun readDocumentAsync(
        context: Context,
        uri: Uri,
        apiKey: String,
        onStatus: (String) -> Unit,
        onComplete: (Boolean, String, String) -> Unit
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val docName = queryDisplayName(appCtx, uri)
            val mime = appCtx.contentResolver.getType(uri).orEmpty().lowercase()
            val isPdf = mime.contains("pdf") || docName.lowercase().endsWith(".pdf")

            mainHandler.post { onStatus("Padh rahi hoon: $docName...") }

            if (!isPdf) {
                val txt = readPlainTextBlocking(appCtx, uri)
                if (txt.isBlank()) {
                    mainHandler.post {
                        onComplete(false, docName, "Is file mein padhne layak text nahi mila.")
                    }
                } else {
                    mainHandler.post {
                        onComplete(true, docName, txt.take(6400))
                    }
                }
                return@execute
            }

            val key = apiKey.trim()
            if (key.isEmpty()) {
                mainHandler.post {
                    onComplete(false, docName, "PDF padhne ke liye Settings mein Gemini API Key save karein.")
                }
                return@execute
            }

            val pageBase64List = renderPdfPagesToBase64(appCtx, uri, maxPages = 6)
            if (pageBase64List.isEmpty()) {
                mainHandler.post {
                    onComplete(false, docName, "Yeh PDF open ya render nahi ho saki.")
                }
                return@execute
            }

            val extracted = extractPdfTextWithGemini(appCtx, key, docName, pageBase64List)
            if (extracted.isNullOrBlank()) {
                mainHandler.post {
                    onComplete(false, docName, "Network slow hai ya PDF text saaf nahi padha gaya — ek baar aur try karein.")
                }
            } else {
                mainHandler.post {
                    onComplete(true, docName, extracted.take(6400))
                }
            }
        }
    }

    fun queryDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)?.trim().orEmpty()
                    if (n.isNotEmpty()) return n
                }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "Document" } ?: "Document"
    }

    private fun readPlainTextBlocking(context: Context, uri: Uri): String {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.bufferedReader(Charsets.UTF_8).readText().trim()
            }.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun renderPdfPagesToBase64(context: Context, uri: Uri, maxPages: Int): List<String> {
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
                    val targetW = 1080
                    val scale = (targetW.toFloat() / page.width.coerceAtLeast(1)).coerceIn(0.6f, 2.2f)
                    val w = (page.width * scale).toInt().coerceIn(1, 1440)
                    val h = (page.height * scale).toInt().coerceIn(1, 1920)
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    Canvas(bmp).drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 78, baos)
                    out.add(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                } finally {
                    try { page?.close() } catch (_: Exception) {}
                    try { bmp?.recycle() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            return emptyList()
        } finally {
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
        return out
    }

    private fun extractPdfTextWithGemini(
        context: Context,
        apiKey: String,
        docName: String,
        pagesBase64: List<String>
    ): String? {
        val prompt = "Read these PDF pages ('$docName') cleanly in order for voice narration. " +
            "Output ONLY the readable content/explanation in clear natural Hindi or English (matching the document) without markdown symbols, page numbers, or decorative headers. " +
            "Keep it clear and continuous for audio listening."
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            for (b64 in pagesBase64) {
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().apply {
                            put("mime_type", "image/jpeg")
                            put("data", b64)
                        }
                    )
                )
            }
        }
        val contents = JSONArray().put(JSONObject().put("parts", parts))
        val res = HinataAiRouter.generateContentWithFallback(
            context = context,
            apiKey = apiKey,
            contents = contents,
            connectTimeoutMs = 5000,
            readTimeoutMs = 9500,
            overallBudgetMs = 18000L
        )
        return if (res.ok) CommandParser.normalizeDigitsToEnglish(res.text) else null
    }

    private fun callGeminiTextBlocking(apiKey: String, prompt: String): String? {
        val contents = JSONArray().put(
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
        )
        val res = HinataAiRouter.generateContentWithFallback(
            context = null,
            apiKey = apiKey,
            contents = contents,
            connectTimeoutMs = 4500,
            readTimeoutMs = 7500,
            overallBudgetMs = 12000L
        )
        return if (res.ok) res.text else null
    }
}
