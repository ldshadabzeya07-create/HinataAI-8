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

    private fun downloadFeedXml(context: Context?, feedUrl: String): String {
        var conn: HttpURLConnection? = null
        val host = feedUrl.substringAfter("://", "").substringBefore("/").ifEmpty { "rss" }
        return try {
            val url = URL(feedUrl)
            val activeConn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "HinataAI/44.0 (Android)")
                setRequestProperty("Accept", "application/rss+xml, application/xml, text/xml")
                connectTimeout = 6000
                readTimeout = 7000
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
