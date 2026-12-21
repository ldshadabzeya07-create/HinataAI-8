package com.hinata.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.text.Html
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

data class FinanceHeadline(
    val title: String,
    val source: String,
    val pubDate: String,
    val link: String,
    val region: String
)

/**
 * Live Free Public Finance RSS Engine (v43.0).
 * - Uses free public India + Global business/markets RSS feeds (no paid news API needed).
 * - Strict 6-7s network timeout + 2-hour local SharedPreferences cache.
 * - Never runs on casual small talk; runs strictly on-demand for finance queries or morning brief.
 */
object HinataFinanceNewsManager {

    private const val PREFS = "hinata_finance_prefs"
    private const val KEY_HEADLINES_JSON = "cached_headlines_v1"
    private const val KEY_HEADLINES_TS = "cached_headlines_ts_v1"
    private const val KEY_LAST_BRIEF_TEXT = "last_brief_text_v1"
    private const val KEY_LAST_BRIEF_AT = "last_brief_at_v1"
    private const val KEY_LAST_BRIEF_DATE = "last_brief_date_v1"
    private const val CACHE_TTL_MS = 2L * 3600L * 1000L

    private val bgExecutor = Executors.newSingleThreadExecutor()

    private data class FeedSpec(val url: String, val defaultSource: String, val region: String)

    private val FEEDS = listOf(
        FeedSpec(
            url = "https://news.google.com/rss/headlines/section/topic/BUSINESS?hl=en-IN&gl=IN&ceid=IN:en",
            defaultSource = "India Business",
            region = "India"
        ),
        FeedSpec(
            url = "https://economictimes.indiatimes.com/markets/rssfeeds/1977021501.cms",
            defaultSource = "Economic Times",
            region = "India"
        ),
        FeedSpec(
            url = "https://www.moneycontrol.com/rss/business.xml",
            defaultSource = "Moneycontrol",
            region = "India"
        ),
        FeedSpec(
            url = "https://news.google.com/rss/headlines/section/topic/BUSINESS?hl=en-US&gl=US&ceid=US:en",
            defaultSource = "Global Markets",
            region = "Global"
        )
    )

    fun getLastSavedBrief(context: Context): Pair<String, Long> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val txt = prefs.getString(KEY_LAST_BRIEF_TEXT, "")?.trim().orEmpty()
        val ts = prefs.getLong(KEY_LAST_BRIEF_AT, 0L)
        return txt to ts
    }

    fun getCachedHeadlines(context: Context, allowStale: Boolean = false): List<FinanceHeadline> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ts = prefs.getLong(KEY_HEADLINES_TS, 0L)
        if (!allowStale && (System.currentTimeMillis() - ts) > CACHE_TTL_MS) {
            return emptyList()
        }
        val raw = prefs.getString(KEY_HEADLINES_JSON, "[]") ?: "[]"
        return parseCachedJson(raw)
    }

    fun getCachedCount(context: Context): Int = getCachedHeadlines(context, allowStale = true).size

    fun fetchHeadlinesBlocking(context: Context, forceRefresh: Boolean = false, maxWallMs: Long = 8000L): List<FinanceHeadline> {
        val appCtx = context.applicationContext
        if (!forceRefresh) {
            val fresh = getCachedHeadlines(appCtx, allowStale = false)
            if (fresh.isNotEmpty()) return fresh
        }

        val collected = mutableListOf<FinanceHeadline>()
        val seenNorm = HashSet<String>()
        val started = SystemClock.elapsedRealtime()

        for (feed in FEEDS) {
            if ((SystemClock.elapsedRealtime() - started) >= maxWallMs) break
            val xml = downloadFeedXml(appCtx, feed.url)
            if (xml.isBlank()) continue
            val parsed = parseRssXml(xml, feed.defaultSource, feed.region, maxItems = 5)
            for (item in parsed) {
                val norm = item.title.lowercase().replace(Regex("[^a-z0-9]"), "").take(38)
                if (norm.length >= 8 && seenNorm.add(norm)) {
                    collected.add(item)
                }
            }
            if (collected.size >= 10) break
        }

        if (collected.isNotEmpty()) {
            saveCachedHeadlines(appCtx, collected.take(10))
            return collected.take(10)
        }
        return getCachedHeadlines(appCtx, allowStale = true)
    }

    private val PUBLIC_NEWS_CUE_RX = Regex(
        "(news|khabar|khabre|samachar|sach|jhooth|jhoot|rumor|rumour|afwah|latest|aaj|today|ipl|cricket|match|virat|kohli|rohit|dhoni|chhod|chhoda|retire|retirement|ban|banned|update|updates|kab|election|modi|govt|sarkar|launch|scam|headline|न्यूज|न्यूज़|खबर|खबरें|समाचार|सच|झूठ|अफवाह|आईपीएल|मैच|अपडेट|कब|चुनाव|क्या\\s+.{3,}\\s+हो\\s+रहा)",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_FILLER_TOKENS = setOf(
        "kya", "hai", "hain", "ke", "liye", "rahe", "rahi", "raha", "ho", "sach", "mein", "me",
        "jhooth", "jhoot", "batao", "bataiye", "sunao", "news", "khabar", "khabre", "rumor",
        "rumour", "afwah", "ka", "ki", "ko", "se", "pe", "par", "aur", "ya", "please", "pls",
        "hinata", "lucy", "jarvis", "mary", "ld", "sir", "aaj", "today", "latest", "update",
        "saal", "bar", "baare", "bare", "ye", "yeh", "wo", "woh", "is", "are", "the", "for", "of", "in", "on", "to"
    )
    private val NON_LATIN_OR_WORD_RX = Regex("[^a-zA-Z0-9\\u0900-\\u097F]+")

    fun isPublicNewsOrFactCheckQuery(query: String): Boolean {
        val q = query.trim()
        if (q.length < 4) return false
        return PUBLIC_NEWS_CUE_RX.containsMatchIn(q)
    }

    private fun extractCleanSearchQuery(rawQuery: String): Pair<String, String> {
        val words = rawQuery.trim()
            .split(NON_LATIN_OR_WORD_RX)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !SEARCH_FILLER_TOKENS.contains(it.lowercase(Locale.ROOT)) }
        val primary = words.take(6).joinToString(" ").ifBlank { rawQuery.trim().take(80) }
        val asciiEntities = words
            .filter { w -> w.all { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' } && w.length >= 2 }
            .take(4)
            .joinToString(" ")
        return primary to asciiEntities
    }

    fun fetchPublicNewsSearchBlocking(
        context: Context?,
        rawQuery: String,
        maxWallMs: Long = 4000L
    ): Pair<Boolean, List<FinanceHeadline>> {
        val started = SystemClock.elapsedRealtime()
        val (primaryQ, entityQ) = extractCleanSearchQuery(rawQuery)
        val queries = listOf(primaryQ, entityQ).filter { it.isNotBlank() }.distinct()
        var anyFeedSuccess = false
        val collected = mutableListOf<FinanceHeadline>()
        val seen = HashSet<String>()

        for (q in queries) {
            val rem = (maxWallMs - (SystemClock.elapsedRealtime() - started)).toInt()
            if (rem < 500) break
            val encoded = try { URLEncoder.encode(q, "UTF-8") } catch (_: Exception) { q.replace(" ", "+") }
            val url = "https://news.google.com/rss/search?q=$encoded&hl=en-IN&gl=IN&ceid=IN:en"
            val perTimeout = rem.coerceIn(1000, 3800)
            val xml = downloadFeedXml(context, url, connectTimeoutMs = perTimeout, readTimeoutMs = perTimeout)
            if (xml.isNotBlank()) {
                anyFeedSuccess = true
                val parsed = parseRssXml(xml, defaultSource = "Google News", region = "Public News", maxItems = 5)
                for (item in parsed) {
                    val norm = item.title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "").take(38)
                    if (norm.length >= 6 && seen.add(norm)) {
                        collected.add(item)
                        if (collected.size >= 5) return true to collected
                    }
                }
            }
            if (collected.size >= 3) break
        }
        return anyFeedSuccess to collected.take(5)
    }

    fun buildPublicNewsSearchContextBlocking(
        context: Context?,
        rawQuery: String,
        maxWallMs: Long = 4000L
    ): String {
        val (onlineOk, items) = fetchPublicNewsSearchBlocking(context, rawQuery, maxWallMs)
        val sb = StringBuilder("[LIVE PUBLIC NEWS CONTEXT]\n")
        sb.append("User Query: ").append(rawQuery.trim().take(120)).append('\n')
        if (items.isNotEmpty()) {
            items.forEachIndexed { idx, h ->
                val datePart = h.pubDate.take(22)
                sb.append("${idx + 1}. ${h.title} — Source: ${h.source}")
                if (datePart.isNotEmpty()) sb.append(" ($datePart)")
                sb.append('\n')
            }
            sb.append("RULE: Answer the user's question DIRECTLY first using the headlines above (citing source & date naturally). NEVER ask 'aapne kahan dekha?'.")
        } else if (onlineOk) {
            sb.append("Status: Google News India RSS returned 0 confirming news reports for this exact claim.\n")
            sb.append("RULE: Answer directly — state clearly that no credible official news report confirms this rumor/claim. NEVER deflect by asking 'aapne kahan dekha?'.")
        } else {
            return ""
        }
        return sb.toString().trim()
    }

    fun fetchPublicNewsSearchAsync(
        context: Context?,
        rawQuery: String,
        onComplete: (String) -> Unit
    ) {
        val appCtx = context?.applicationContext
        bgExecutor.execute {
            val ctxStr = try {
                buildPublicNewsSearchContextBlocking(appCtx, rawQuery, maxWallMs = 4000L)
            } catch (_: Exception) {
                ""
            }
            onComplete(ctxStr)
        }
    }

    fun buildPromptHeadlineContextBlocking(context: Context): String {
        val items = fetchHeadlinesBlocking(context, forceRefresh = false, maxWallMs = 3500L).take(6)
        if (items.isEmpty()) return ""
        val sb = StringBuilder("[LIVE PUBLIC FINANCE RSS HEADLINES (use ONLY these factual headlines if asked about today's news; do NOT invent prices/numbers)]:\n")
        for ((idx, item) in items.withIndex()) {
            val dateShort = item.pubDate.take(22)
            sb.append("${idx + 1}. [${item.region} | ${item.source}")
            if (dateShort.isNotEmpty()) sb.append(" | $dateShort")
            sb.append("] ${item.title}\n")
        }
        return sb.toString().trim()
    }

    fun buildDailyBriefBlocking(context: Context, forceRefresh: Boolean = true, aiBudgetMs: Long = 12000L): String {
        val appCtx = context.applicationContext
        val headlines = fetchHeadlinesBlocking(appCtx, forceRefresh = forceRefresh).take(8)
        if (headlines.isEmpty()) {
            return "Abhi live finance headlines fetch nahi ho sakin (internet ya feed check karein). Offline finance concepts ke liye poochhein!"
        }

        val rawList = StringBuilder()
        headlines.forEachIndexed { idx, h ->
            rawList.append("${idx + 1}. (${h.region} • ${h.source}${if (h.pubDate.isNotEmpty()) " • ${h.pubDate.take(16)}" else ""}) ${h.title}\n")
        }

        val apiKey = appCtx.getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
            .getString("gemini_api_key", "")?.trim().orEmpty()

        var summary = ""
        if (apiKey.isNotEmpty()) {
            val prompt = "You are Hinata AI, India & Global Personal Finance Brief specialist. " +
                "Summarize ONLY the factual headlines listed below into a crisp 5-point morning finance briefing in clear, natural conversational Roman Hinglish (easy Hindi-English in Latin script).\n" +
                "Cover whichever themes appear in the headlines (Market Mood, Gold/Rupee, RBI/Banking, Business/Tech, Personal Finance/Tax).\n" +
                "STRICT RULES:\n" +
                "- Output numbered 1 to 5 points (max 1-2 short sentences each, mention the source naturally inside the sentence like 'Economic Times ke mutabik...' without parentheses).\n" +
                "- Strictly rely on the provided headlines; NEVER fabricate stock levels, exact NIFTY/Sensex points, or prices not present below.\n" +
                "- Add 1 short educational takeaway line at the end (no guaranteed returns or stock tips).\n\n" +
                "Headlines:\n$rawList"

            val contents = JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            )
            val aiRes = HinataAiRouter.generateContentWithFallback(
                context = appCtx,
                apiKey = apiKey,
                contents = contents,
                connectTimeoutMs = 4500,
                readTimeoutMs = 7500,
                overallBudgetMs = aiBudgetMs
            )
            if (aiRes.ok && aiRes.text.isNotBlank()) {
                summary = aiRes.text.trim()
            }
        }

        if (summary.isEmpty()) {
            val fb = StringBuilder("Aaj ki Top 5 Finance Headlines:\n")
            headlines.take(5).forEachIndexed { i, h ->
                val dateNote = if (h.pubDate.isNotEmpty()) " • ${h.pubDate.take(16)}" else ""
                fb.append("${i + 1}. ${h.title} (${h.source}$dateNote)\n")
            }
            summary = fb.toString().trim()
        }

        val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_LAST_BRIEF_TEXT, summary)
            .putLong(KEY_LAST_BRIEF_AT, System.currentTimeMillis())
            .apply()

        return summary
    }

    fun fetchAndSummarizeBriefAsync(
        context: Context,
        forceRefresh: Boolean = true,
        aiBudgetMs: Long = 12000L,
        onComplete: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val brief = try {
                buildDailyBriefBlocking(appCtx, forceRefresh, aiBudgetMs)
            } catch (_: Exception) {
                "Finance news fetch karne mein network error aaya — thodi der baad try karein."
            }
            onComplete(brief)
        }
    }

    fun getLastBriefDateKey(context: Context): String {
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_BRIEF_DATE, "")?.trim().orEmpty()
    }

    fun markBriefPostedForDate(context: Context, dateKey: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_BRIEF_DATE, dateKey).apply()
    }

    private fun downloadFeedXml(
        context: Context?,
        feedUrl: String,
        connectTimeoutMs: Int = 6000,
        readTimeoutMs: Int = 7000
    ): String {
        var conn: HttpURLConnection? = null
        val host = feedUrl.substringAfter("://", "").substringBefore("/").ifEmpty { "rss" }
        return try {
            val url = URL(feedUrl)
            val activeConn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "HinataAI/53.0 (Android)")
                setRequestProperty("Accept", "application/rss+xml, application/xml, text/xml")
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
            }
            conn = activeConn
            val code = activeConn.responseCode
            if (code !in 200..299) {
                HinataBlackBoxLogger.record(context, "RSS_FEED", "HTTP_$code", "Feed error: $host")
                return ""
            }
            activeConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (ex: Exception) {
            HinataBlackBoxLogger.record(context, "RSS_FEED", "FETCH_ERR", "$host: ${ex.message ?: "timeout"}")
            ""
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun parseRssXml(
        xml: String,
        defaultSource: String,
        region: String,
        maxItems: Int
    ): List<FinanceHeadline> {
        val out = mutableListOf<FinanceHeadline>()
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            var inItem = false
            var tag = ""
            var curTitle = ""
            var curSource = ""
            var curDate = ""
            var curLink = ""

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT && out.size < maxItems) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.lowercase().orEmpty()
                        if (name == "item" || name == "entry") {
                            inItem = true
                            curTitle = ""
                            curSource = ""
                            curDate = ""
                            curLink = ""
                        } else if (inItem) {
                            tag = name
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inItem) {
                            val txt = parser.text.orEmpty()
                            when (tag) {
                                "title" -> curTitle += txt
                                "source" -> curSource += txt
                                "pubdate", "published", "updated" -> curDate += txt
                                "link" -> if (curLink.isEmpty()) curLink += txt
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.lowercase().orEmpty()
                        if (name == "item" || name == "entry") {
                            inItem = false
                            val decodedTitle = decodeHtmlClean(curTitle)
                            if (decodedTitle.length >= 10) {
                                val srcFinal = decodeHtmlClean(curSource).ifEmpty {
                                    decodedTitle.substringAfterLast(" - ", "").trim().takeIf { it.length in 2..32 }
                                        ?: defaultSource
                                }
                                val cleanHeadline = if (decodedTitle.endsWith(" - $srcFinal")) {
                                    decodedTitle.removeSuffix(" - $srcFinal").trim()
                                } else {
                                    decodedTitle
                                }
                                out.add(
                                    FinanceHeadline(
                                        title = cleanHeadline.take(180),
                                        source = srcFinal.take(36),
                                        pubDate = decodeHtmlClean(curDate).take(32),
                                        link = curLink.trim(),
                                        region = region
                                    )
                                )
                            }
                        }
                        tag = ""
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) {}
        return out
    }

    private fun decodeHtmlClean(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val sp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                Html.fromHtml(trimmed, Html.FROM_HTML_MODE_LEGACY).toString()
            } else {
                @Suppress("DEPRECATION")
                Html.fromHtml(trimmed).toString()
            }
            sp.replace(Regex("\\s+"), " ").trim()
        } catch (_: Exception) {
            trimmed.replace(Regex("\\s+"), " ").trim()
        }
    }

    private fun saveCachedHeadlines(context: Context, list: List<FinanceHeadline>) {
        try {
            val arr = JSONArray()
            for (item in list) {
                arr.put(JSONObject().apply {
                    put("title", item.title)
                    put("source", item.source)
                    put("pubDate", item.pubDate)
                    put("link", item.link)
                    put("region", item.region)
                })
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_HEADLINES_JSON, arr.toString())
                .putLong(KEY_HEADLINES_TS, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {}
    }

    private fun parseCachedJson(raw: String): List<FinanceHeadline> {
        val out = mutableListOf<FinanceHeadline>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val title = o.optString("title", "").trim()
                if (title.isEmpty()) continue
                out.add(
                    FinanceHeadline(
                        title = title,
                        source = o.optString("source", "Finance"),
                        pubDate = o.optString("pubDate", ""),
                        link = o.optString("link", ""),
                        region = o.optString("region", "India")
                    )
                )
            }
        } catch (_: Exception) {}
        return out
    }
}
