package com.hinata.app

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Real Verified Direct File / PDF Download Link Finder.
 * Queries free, keyless public HTTPS endpoints (GitHub API, Internet Archive API, DuckDuckGo Lite),
 * verifies candidate URLs via fast HTTP HEAD/range probe (2s timeout, max 3 candidates, 7s total budget),
 * and returns ONLY verified HTTPS direct file URLs — never invented/guessed links.
 */
object HinataDirectLinkFinder {

    data class VerifiedLink(
        val title: String,
        val url: String,
        val fileName: String,
        val source: String,
        val sizeLabel: String,
        val httpCode: Int
    )

    private const val TOTAL_BUDGET_MS = 7000L
    private const val HEAD_TIMEOUT_MS = 2000

    private val FILLER_RX = Regex(
        "\\b(hinata|heena|please|mujhe|mere|liye|ek|koi|bhi|direct|download|downloading|link|links|url|urls|de|do|bhejo|chahiye|dhundho|dhoondho|find|search|karo|kar|laao|dikhao|ka|ki|ke|for|get|give|me|a|the)\\b",
        RegexOption.IGNORE_CASE
    )
    private val FILLER_HI_RX = Regex("(हिनाता|हीनता|मेरे|लिए|मुझे|डायरेक्ट|डाउनलोड|लिंक|दो|चाहिए|भेजो|ढूंढो|लाओ|का|की|के)")
    private val EXT_TOKEN_RX = Regex("\\.(pdf|vrm|zip|epub|apk|txt|csv|json)\\b", RegexOption.IGNORE_CASE)
    private val REPO_HINT_RX = Regex("\\b([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)\\b")
    private val DDG_URL_RX = Regex("href=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val SPACE_RX = Regex("\\s+")

    private val GITHUB_HINT_RX = Regex("(github|\\.vrm\\b|\\bvrm\\b|3d\\s*avatar|model\\s*download|release|\\.zip\\b|\\bapk\\b)", RegexOption.IGNORE_CASE)
    private val ALLOWED_EXTS = setOf("pdf", "vrm", "zip", "epub", "apk", "txt", "csv", "json", "glb")

    fun detectRequestedExtension(rawQuery: String): String {
        val extMatch = EXT_TOKEN_RX.find(rawQuery)
        if (extMatch != null) return extMatch.groupValues[1].lowercase(Locale.ROOT)
        val low = rawQuery.lowercase(Locale.ROOT)
        return when {
            low.contains("vrm") -> "vrm"
            low.contains("zip") -> "zip"
            low.contains("epub") -> "epub"
            low.contains("apk") -> "apk"
            else -> "pdf"
        }
    }

    fun extractCleanTopic(rawQuery: String): String {
        val cleaned = rawQuery
            .replace(EXT_TOKEN_RX, " ")
            .replace(FILLER_RX, " ")
            .replace(FILLER_HI_RX, " ")
            .replace(SPACE_RX, " ")
            .trim()
        return cleaned.ifEmpty { rawQuery.trim() }
    }

    fun findDirectLinksBlocking(context: Context?, rawQuery: String): JSONObject {
        val startedAt = SystemClock.elapsedRealtime()
        val deadlineAt = startedAt + TOTAL_BUDGET_MS
        val targetExt = detectRequestedExtension(rawQuery)
        val cleanTopic = extractCleanTopic(rawQuery)

        val candidates = ArrayList<Candidate>()
        val seenUrls = HashSet<String>()

        fun addCandidate(title: String, url: String, fileName: String, source: String) {
            val u = url.trim()
            if (!u.startsWith("https://")) return
            if (!seenUrls.add(u)) return
            candidates.add(Candidate(title.ifBlank { fileName }, u, fileName, source))
        }

        // 1. GitHub Public API for code/releases/.vrm/.zip/open-source PDFs
        val prefersGitHub = GITHUB_HINT_RX.containsMatchIn(rawQuery) || REPO_HINT_RX.containsMatchIn(rawQuery)
        if (prefersGitHub && SystemClock.elapsedRealtime() < deadlineAt - 1800L) {
            queryGitHubPublic(rawQuery, cleanTopic, targetExt, deadlineAt, ::addCandidate)
        }

        // 2. Internet Archive Public API (free public domain books, NCERT/docs, PDFs, ZIPs)
        if (targetExt in listOf("pdf", "epub", "zip") &&
            candidates.size < 4 &&
            SystemClock.elapsedRealtime() < deadlineAt - 1800L
        ) {
            queryInternetArchive(context, cleanTopic, targetExt, deadlineAt, ::addCandidate)
        }

        // 3. Secondary GitHub check if query still has zero candidates
        if (!prefersGitHub && candidates.size < 2 && SystemClock.elapsedRealtime() < deadlineAt - 2200L) {
            queryGitHubPublic(rawQuery, cleanTopic, targetExt, deadlineAt, ::addCandidate)
        }

        // 4. Public DuckDuckGo HTML filetype fallback
        if (candidates.size < 3 && SystemClock.elapsedRealtime() < deadlineAt - 1800L) {
            queryDuckDuckGoFiletype(context, cleanTopic, targetExt, deadlineAt, ::addCandidate)
        }

        // Mandatory HTTP HEAD probe on top candidates (max 3 verified)
        val verified = ArrayList<VerifiedLink>()
        for (cand in candidates.take(6)) {
            if (verified.size >= 3 || SystemClock.elapsedRealtime() >= deadlineAt - 250L) break
            val probe = probeHttpsDirectFile(cand.url, targetExt)
            if (probe.ok) {
                verified.add(
                    VerifiedLink(
                        title = cand.title,
                        url = probe.finalUrl.ifEmpty { cand.url },
                        fileName = deriveSafeFileName(probe.finalUrl.ifEmpty { cand.url }, cand.fileName, targetExt),
                        source = cand.source,
                        sizeLabel = probe.sizeLabel,
                        httpCode = probe.httpCode
                    )
                )
            }
        }

        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
        val googleFileQuery = "filetype:$targetExt $cleanTopic"
        val fallbackSearchUrl = "https://www.google.com/search?q=" + Uri.encode(googleFileQuery)

        val arr = JSONArray()
        for (v in verified) {
            arr.put(JSONObject().apply {
                put("title", v.title)
                put("url", v.url)
                put("fileName", v.fileName)
                put("source", v.source)
                put("sizeLabel", v.sizeLabel)
                put("httpCode", v.httpCode)
            })
        }

        return JSONObject().apply {
            put("ok", verified.isNotEmpty())
            put("query", rawQuery.trim())
            put("cleanTopic", cleanTopic)
            put("extension", targetExt)
            put("elapsedMs", elapsed)
            put("links", arr)
            put("fallbackSearchUrl", fallbackSearchUrl)
            put("fallbackLabel", "Google Search (filetype:$targetExt)")
        }
    }

    private data class Candidate(
        val title: String,
        val url: String,
        val fileName: String,
        val source: String
    )

    private data class ProbeResult(
        val ok: Boolean,
        val httpCode: Int = 0,
        val finalUrl: String = "",
        val sizeLabel: String = ""
    )

    private fun queryGitHubPublic(
        rawQuery: String,
        cleanTopic: String,
        targetExt: String,
        deadlineAt: Long,
        onCandidate: (String, String, String, String) -> Unit
    ) {
        val explicitRepo = REPO_HINT_RX.find(rawQuery)?.groupValues?.getOrNull(1)
        val repos = ArrayList<Triple<String, String, String>>() // fullName, defaultBranch, desc

        if (!explicitRepo.isNullOrBlank()) {
            repos.add(Triple(explicitRepo, "main", explicitRepo))
        } else {
            val qStr = "$cleanTopic $targetExt".trim()
            val searchUrl = "https://api.github.com/search/repositories?q=" + Uri.encode(qStr) + "&per_page=3"
            val body = httpGetText(searchUrl, "application/vnd.github+json", remainingMs(deadlineAt, 2200))
            if (body.isNotBlank()) {
                try {
                    val items = JSONObject(body).optJSONArray("items") ?: JSONArray()
                    for (i in 0 until items.length()) {
                        val o = items.optJSONObject(i) ?: continue
                        val full = o.optString("full_name", "").trim()
                        val br = o.optString("default_branch", "main").trim().ifEmpty { "main" }
                        val desc = o.optString("description", "").trim().ifEmpty { full }
                        if (full.contains("/")) repos.add(Triple(full, br, desc))
                    }
                } catch (_: Exception) {}
            }
        }

        for ((fullName, branch, desc) in repos.take(2)) {
            if (SystemClock.elapsedRealtime() >= deadlineAt - 1500L) break
            // Check latest release assets
            val relBody = httpGetText(
                "https://api.github.com/repos/$fullName/releases/latest",
                "application/vnd.github+json",
                remainingMs(deadlineAt, 1600)
            )
            if (relBody.isNotBlank()) {
                try {
                    val assets = JSONObject(relBody).optJSONArray("assets") ?: JSONArray()
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "").trim()
                        val dlUrl = a.optString("browser_download_url", "").trim()
                        if (dlUrl.startsWith("https://") && matchesDesiredExt(name, targetExt)) {
                            onCandidate("$fullName • $name", dlUrl, name, "github.com")
                        }
                    }
                } catch (_: Exception) {}
            }

            // Check root contents for matching file (.pdf, .vrm, .zip)
            if (SystemClock.elapsedRealtime() >= deadlineAt - 1400L) continue
            val rootBody = httpGetText(
                "https://api.github.com/repos/$fullName/contents",
                "application/vnd.github+json",
                remainingMs(deadlineAt, 1600)
            )
            if (rootBody.startsWith("[")) {
                try {
                    val arr = JSONArray(rootBody)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val type = item.optString("type", "")
                        val name = item.optString("name", "").trim()
                        val dlUrl = item.optString("download_url", "").trim()
                        if (type == "file" && dlUrl.startsWith("https://") && matchesDesiredExt(name, targetExt)) {
                            onCandidate(desc.take(64).ifBlank { name }, dlUrl, name, "github.com")
                        }
                    }
                    // Optional shallow check into common folders (samples/vrm/models/docs/pdfs)
                    for (i in 0 until arr.length()) {
                        if (SystemClock.elapsedRealtime() >= deadlineAt - 1400L) break
                        val item = arr.optJSONObject(i) ?: continue
                        if (item.optString("type", "") != "dir") continue
                        val dirName = item.optString("name", "").lowercase(Locale.ROOT)
                        if (dirName in listOf("vrm", "models", "avatar", "avatars", "docs", "pdf", "pdfs", "assets", "releases", "sample", "samples")) {
                            val subPath = Uri.encode(item.optString("path", ""))
                            val subBody = httpGetText(
                                "https://api.github.com/repos/$fullName/contents/$subPath",
                                "application/vnd.github+json",
                                remainingMs(deadlineAt, 1400)
                            )
                            if (subBody.startsWith("[")) {
                                val subArr = JSONArray(subBody)
                                for (j in 0 until subArr.length()) {
                                    val sub = subArr.optJSONObject(j) ?: continue
                                    val sName = sub.optString("name", "").trim()
                                    val sUrl = sub.optString("download_url", "").trim()
                                    if (sUrl.startsWith("https://") && matchesDesiredExt(sName, targetExt)) {
                                        onCandidate("$fullName • $sName", sUrl, sName, "github.com")
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            if (!explicitRepo.isNullOrBlank()) {
                val archiveUrl = "https://github.com/$fullName/archive/refs/heads/$branch.zip"
                if (targetExt == "zip") {
                    onCandidate("$fullName ($branch source zip)", archiveUrl, "${fullName.substringAfter('/')}.zip", "github.com")
                }
            }
        }
    }

    private fun queryInternetArchive(
        context: Context?,
        cleanTopic: String,
        targetExt: String,
        deadlineAt: Long,
        onCandidate: (String, String, String, String) -> Unit
    ) {
        val searchQ = "(${cleanTopic}) AND mediatype:(texts)"
        val url = "https://archive.org/advancedsearch.php?q=" + Uri.encode(searchQ) +
            "&fl[]=identifier&fl[]=title&rows=4&output=json"
        val body = httpGetText(url, "application/json", remainingMs(deadlineAt, 2400))
        if (body.isBlank()) {
            HinataBlackBoxLogger.record(context, "DIRECT_LINK", "ARCHIVE_EMPTY", "archive.org search timeout/empty")
            return
        }
        try {
            val docs = JSONObject(body)
                .optJSONObject("response")
                ?.optJSONArray("docs") ?: return
            for (i in 0 until minOf(3, docs.length())) {
                if (SystemClock.elapsedRealtime() >= deadlineAt - 1400L) break
                val d = docs.optJSONObject(i) ?: continue
                val id = d.optString("identifier", "").trim()
                val title = d.optString("title", id).trim()
                if (id.isEmpty()) continue
                val metaBody = httpGetText(
                    "https://archive.org/metadata/" + Uri.encode(id) + "/files",
                    "application/json",
                    remainingMs(deadlineAt, 1600)
                )
                if (metaBody.isBlank()) continue
                val filesArr = JSONObject(metaBody).optJSONArray("result") ?: continue
                for (j in 0 until filesArr.length()) {
                    val f = filesArr.optJSONObject(j) ?: continue
                    val fname = f.optString("name", "").trim()
                    if (fname.endsWith(".$targetExt", ignoreCase = true) && !fname.contains("_jp2.", ignoreCase = true)) {
                        val encName = Uri.encode(fname, "/")
                        val dl = "https://archive.org/download/" + Uri.encode(id) + "/$encName"
                        onCandidate(title.take(72), dl, fname, "archive.org")
                        break
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun queryDuckDuckGoFiletype(
        context: Context?,
        cleanTopic: String,
        targetExt: String,
        deadlineAt: Long,
        onCandidate: (String, String, String, String) -> Unit
    ) {
        val q = "filetype:$targetExt $cleanTopic"
        val searchUrl = "https://html.duckduckgo.com/html/?q=" + Uri.encode(q)
        val html = httpGetText(searchUrl, "text/html", remainingMs(deadlineAt, 2200))
        if (html.isBlank()) {
            HinataBlackBoxLogger.record(context, "DIRECT_LINK", "DDG_EMPTY", "duckduckgo html fetch failed")
            return
        }
        val found = DDG_URL_RX.findAll(html)
        var added = 0
        for (m in found) {
            var href = m.groupValues[1].replace("&amp;", "&").trim()
            if (href.contains("uddg=")) {
                val parsed = Uri.parse(if (href.startsWith("//")) "https:$href" else href)
                href = parsed.getQueryParameter("uddg")?.trim().orEmpty()
            }
            if (!href.startsWith("https://")) continue
            val lowPath = href.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            if (!lowPath.endsWith(".$targetExt")) continue
            val host = try { Uri.parse(href).host.orEmpty().removePrefix("www.") } catch (_: Exception) { "web" }
            val fname = lowPath.substringAfterLast('/')
            onCandidate("$cleanTopic ($fname)".take(72), href, fname, host)
            added++
            if (added >= 4) break
        }
    }

    private fun matchesDesiredExt(fileName: String, desiredExt: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty()) return false
        if (ext == desiredExt) return true
        return desiredExt == "vrm" && ext in setOf("vrm", "glb", "zip")
    }

    private fun probeHttpsDirectFile(rawUrl: String, targetExt: String): ProbeResult {
        if (!rawUrl.startsWith("https://")) return ProbeResult(ok = false)
        val headRes = runSingleProbe(rawUrl, method = "HEAD", targetExt = targetExt)
        if (headRes.ok) return headRes
        if (headRes.httpCode == 405 || headRes.httpCode == 403 || headRes.httpCode == 0) {
            return runSingleProbe(rawUrl, method = "GET", targetExt = targetExt)
        }
        return ProbeResult(ok = false, httpCode = headRes.httpCode)
    }

    private fun runSingleProbe(rawUrl: String, method: String, targetExt: String): ProbeResult {
        var conn: HttpURLConnection? = null
        return try {
            val active = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = true
                connectTimeout = HEAD_TIMEOUT_MS
                readTimeout = HEAD_TIMEOUT_MS
                setRequestProperty("User-Agent", "HinataAI/44.0 (Android)")
                if (method == "GET") setRequestProperty("Range", "bytes=0-1023")
            }
            conn = active
            val code = active.responseCode
            val finalUrl = active.url?.toString()?.trim().orEmpty()
            if (finalUrl.isNotEmpty() && !finalUrl.startsWith("https://")) {
                return ProbeResult(ok = false, httpCode = code)
            }
            val contentType = active.contentType.orEmpty().lowercase(Locale.ROOT)
            val isHtmlPage = contentType.contains("text/html") && !targetExt.equals("html", true)
            if (code !in 200..299 || isHtmlPage) {
                return ProbeResult(ok = false, httpCode = code)
            }
            val len = active.contentLengthLong
            val sizeStr = formatByteSize(len)
            ProbeResult(ok = true, httpCode = code, finalUrl = finalUrl.ifEmpty { rawUrl }, sizeLabel = sizeStr)
        } catch (_: Exception) {
            ProbeResult(ok = false, httpCode = 0)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun httpGetText(urlStr: String, accept: String, timeoutMs: Int): String {
        if (!urlStr.startsWith("https://") || timeoutMs <= 300) return ""
        var conn: HttpURLConnection? = null
        return try {
            val active = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = minOf(timeoutMs, 2500)
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "HinataAI/44.0 (Android)")
                setRequestProperty("Accept", accept)
            }
            conn = active
            if (active.responseCode !in 200..299) return ""
            active.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(131072)
                val n = reader.read(buf)
                if (n > 0) String(buf, 0, n) else ""
            }
        } catch (_: Exception) {
            ""
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun remainingMs(deadlineAt: Long, capMs: Int): Int {
        val rem = (deadlineAt - SystemClock.elapsedRealtime()).toInt()
        return rem.coerceIn(0, capMs)
    }

    private fun deriveSafeFileName(url: String, fallbackName: String, ext: String): String {
        val fromUrl = url.substringBefore('?').substringBefore('#').substringAfterLast('/', "").trim()
        val chosen = if (fromUrl.contains('.') && fromUrl.substringAfterLast('.').lowercase(Locale.ROOT) in ALLOWED_EXTS) {
            fromUrl
        } else {
            fallbackName.ifBlank { "hinata_download.$ext" }
        }
        return chosen.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)
    }

    private fun formatByteSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }
    }
}
