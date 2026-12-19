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
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Hinata v31.0 PDF & Notes Audio Reader + One-Tap Screen Translator/Summarizer.
 * Uses Android's built-in PdfRenderer (zero extra dependencies) + Gemini Vision / UTF-8 text reading
 * on a background executor so the UI stays 60fps.
 */
object HinataDocReader {

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-3.1-flash-lite",
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash"
    )

    fun translateOrSummarizeScreenAsync(
        apiKey: String,
        screenText: String,
        isOwner: Boolean,
        onResult: (String) -> Unit
    ) {
        val cleanScreen = screenText.trim().take(3500)
        if (cleanScreen.isEmpty()) {
            mainHandler.post { onResult("Screen par padhne layak text nahi mila.") }
            return
        }
        val key = apiKey.trim()
        if (key.isEmpty()) {
            mainHandler.post { onResult(cleanScreen.take(280)) }
            return
        }
        bgExecutor.execute {
            val prefix = if (isOwner) "Ji LD Sir," else "Ji Sir,"
            val prompt = "$prefix translate and summarize the key content of this screen into EXACTLY 3 short, crisp Roman Hinglish lines (plain text, NO markdown stars or bullets). Explain clearly what is written on the screen.\n\nScreen Text:\n$cleanScreen"
            val out = callGeminiTextBlocking(key, prompt) ?: cleanScreen.take(280)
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

            val extracted = extractPdfTextWithGemini(key, docName, pageBase64List)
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

    private fun queryDisplayName(context: Context, uri: Uri): String {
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

    private fun renderPdfPagesToBase64(context: Context, uri: Uri, maxPages: Int): List<String> {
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
                    val w = (page.width * scale).toInt().coerceAtLeast(1)
                    val h = (page.height * scale).toInt().coerceAtLeast(1)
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

    private fun extractPdfTextWithGemini(apiKey: String, docName: String, pagesBase64: List<String>): String? {
        val prompt = "Read these PDF pages ('$docName') cleanly in order for voice narration. " +
            "Output ONLY the readable content/explanation in clear natural Hindi or English (matching the document) without markdown symbols, page numbers, or decorative headers. " +
            "Keep it clear and continuous for audio listening."

        for (model in MODELS) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 5000
                    readTimeout = 8000
                    doOutput = true
                }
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
                    val body = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                        put("generationConfig", JSONObject().apply {
                            when {
                                model.contains("gemini-3") || model.contains("gemini-4") -> {
                                    put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                                }
                                model.contains("2.5") -> {
                                    put("temperature", 0.2)
                                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                                }
                                else -> {
                                    put("temperature", 0.2)
                                }
                            }
                        })
                    }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                val code = conn.responseCode
                if (code in 200..299) {
                    val resp = conn.inputStream.bufferedReader().readText()
                    val txt = JSONObject(resp)
                        .optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text", "")
                        ?.trim()
                        .orEmpty()
                    if (txt.isNotEmpty()) return txt
                } else if (code == 401 || code == 403 || code == 429) {
                    break
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun callGeminiTextBlocking(apiKey: String, prompt: String): String? {
        for (model in MODELS) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 5000
                    readTimeout = 8000
                    doOutput = true
                }
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", prompt)
                        }))
                    }))
                    put("generationConfig", JSONObject().apply {
                        when {
                            model.contains("gemini-3") || model.contains("gemini-4") -> {
                                put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                            }
                            model.contains("2.5") -> {
                                put("temperature", 0.25)
                                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                            }
                            else -> {
                                put("temperature", 0.25)
                            }
                        }
                    })
                }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                val code = conn.responseCode
                if (code in 200..299) {
                    val resp = conn.inputStream.bufferedReader().readText()
                    val txt = JSONObject(resp)
                        .optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text", "")
                        ?.trim()
                        .orEmpty()
                    if (txt.isNotEmpty()) return txt
                } else if (code == 401 || code == 403 || code == 429) {
                    break
                }
            } catch (_: Exception) {}
        }
        return null
    }
}
