package com.hinata.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Persistent Versioned Local Knowledge Base & Memory Graph (v62.1).
 * Stored atomically in internal app storage (`lucy_memory_graph_v1.json`) with 4 compact sections:
 * - people: relational aliases ("cousin", "ammi", "best friend") -> contact name/context
 * - preferences: music taste, likes, dislikes, habits
 * - personal_shortcuts: learned recurring Hinglish phrases -> preferred intents/targets
 * - active_topics: ongoing life threads across days
 */
object LucyMemoryGraph {

    private const val FILE_NAME = "lucy_memory_graph_v1.json"
    private const val TMP_FILE_NAME = "lucy_memory_graph_v1.tmp"
    private const val SCHEMA_VERSION = 1
    private const val MAX_PEOPLE = 40
    private const val MAX_PREFS = 40
    private const val MAX_SHORTCUTS = 35
    private const val MAX_TOPICS = 20

    private val PRIVACY_BLOCK_RX = Regex(
        "(upi|otp|cvv|mpin|\\bpin\\b|password|bank|ifsc|account\\s*no|\\b\\d{10,}\\b)",
        RegexOption.IGNORE_CASE
    )
    private val WHITESPACE_RX = Regex("\\s+")
    private val LOCK = Any()

    @Volatile
    private var cachedRoot: JSONObject? = null

    private fun defaultRoot(): JSONObject = JSONObject().apply {
        put("version", SCHEMA_VERSION)
        put("people", JSONArray())
        put("preferences", JSONArray())
        put("personal_shortcuts", JSONArray())
        put("active_topics", JSONArray())
    }

    private fun ensureLoaded(context: Context): JSONObject {
        cachedRoot?.let { return it }
        synchronized(LOCK) {
            cachedRoot?.let { return it }
            val f = File(context.applicationContext.filesDir, FILE_NAME)
            val loaded = if (f.exists()) {
                try {
                    val obj = JSONObject(f.readText(Charsets.UTF_8))
                    if (!obj.has("people")) obj.put("people", JSONArray())
                    if (!obj.has("preferences")) obj.put("preferences", JSONArray())
                    if (!obj.has("personal_shortcuts")) obj.put("personal_shortcuts", JSONArray())
                    if (!obj.has("active_topics")) obj.put("active_topics", JSONArray())
                    obj.put("version", SCHEMA_VERSION)
                    obj
                } catch (_: Exception) {
                    defaultRoot()
                }
            } else {
                defaultRoot()
            }
            cachedRoot = loaded
            return loaded
        }
    }

    private fun persistLocked(context: Context, root: JSONObject) {
        try {
            val dir = context.applicationContext.filesDir
            val tmp = File(dir, TMP_FILE_NAME)
            val target = File(dir, FILE_NAME)
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {}
    }

    fun exportJson(context: Context): String {
        synchronized(LOCK) {
            return ensureLoaded(context).toString()
        }
    }

    fun importOrMergeJson(context: Context, rawJson: String): Boolean {
        return try {
            val incoming = JSONObject(rawJson)
            synchronized(LOCK) {
                val root = ensureLoaded(context)
                for (section in listOf("people", "preferences", "personal_shortcuts", "active_topics")) {
                    val arr = incoming.optJSONArray(section) ?: continue
                    val target = root.optJSONArray(section) ?: JSONArray().also { root.put(section, it) }
                    if (target.length() == 0 && arr.length() > 0) {
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { target.put(it) }
                        }
                    }
                }
                persistLocked(context, root)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun upsertPerson(
        context: Context,
        name: String,
        aliasOrRelation: String = "",
        note: String = ""
    ) {
        val cleanName = name.replace(WHITESPACE_RX, " ").trim().take(60)
        if (cleanName.length < 2 || PRIVACY_BLOCK_RX.containsMatchIn(cleanName)) return
        val cleanAlias = aliasOrRelation.replace(WHITESPACE_RX, " ").trim().lowercase(Locale.ROOT).take(40)
        val cleanNote = note.replace(WHITESPACE_RX, " ").trim().take(140)
        if (PRIVACY_BLOCK_RX.containsMatchIn(cleanNote)) return

        synchronized(LOCK) {
            val root = ensureLoaded(context)
            val arr = root.optJSONArray("people") ?: JSONArray().also { root.put("people", it) }
            val now = System.currentTimeMillis()
            val list = mutableListOf<JSONObject>()
            var updated = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("name", "").equals(cleanName, ignoreCase = true)) {
                    val aliases = obj.optJSONArray("aliases") ?: JSONArray()
                    if (cleanAlias.isNotEmpty()) {
                        var exists = false
                        for (j in 0 until aliases.length()) {
                            if (aliases.optString(j, "").equals(cleanAlias, ignoreCase = true)) {
                                exists = true
                                break
                            }
                        }
                        if (!exists) aliases.put(cleanAlias)
                    }
                    obj.put("aliases", aliases)
                    if (cleanNote.isNotEmpty()) obj.put("context", cleanNote)
                    obj.put("ts", now)
                    updated = true
                }
                list.add(obj)
            }
            if (!updated) {
                val aliases = JSONArray()
                if (cleanAlias.isNotEmpty()) aliases.put(cleanAlias)
                list.add(0, JSONObject().apply {
                    put("name", cleanName)
                    put("aliases", aliases)
                    put("context", cleanNote)
                    put("ts", now)
                })
            }
            list.sortByDescending { it.optLong("ts", 0L) }
            val trimmed = JSONArray()
            for (item in list.take(MAX_PEOPLE)) trimmed.put(item)
            root.put("people", trimmed)
            persistLocked(context, root)
        }
    }

    /**
     * Resolves relational terms ("mere cousin", "ammi", "best friend") -> saved person's name even offline.
     */
    fun resolvePersonAlias(context: Context, query: String): String? {
        val qLow = query.lowercase(Locale.ROOT)
            .replace(Regex("^(?:my|mera|meri|mere|अपने|मेरा|मेरी|मेरे)\\s+"), "")
            .trim()
        if (qLow.length < 2) return null
        synchronized(LOCK) {
            val root = ensureLoaded(context)
            val arr = root.optJSONArray("people") ?: return null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                if (name.equals(qLow, ignoreCase = true)) return name
                val aliases = obj.optJSONArray("aliases") ?: continue
                for (j in 0 until aliases.length()) {
                    val al = aliases.optString(j, "").trim().lowercase(Locale.ROOT)
                    if (al.isNotEmpty() && (qLow == al || qLow.contains(al))) {
                        return name
                    }
                }
            }
        }
        return null
    }

    fun upsertPreference(context: Context, kind: String, text: String) {
        val cleanText = text.replace(WHITESPACE_RX, " ").trim().take(160)
        if (cleanText.length < 4 || PRIVACY_BLOCK_RX.containsMatchIn(cleanText)) return
        val cleanKind = kind.trim().lowercase(Locale.ROOT).ifEmpty { "preference" }.take(24)
        synchronized(LOCK) {
            val root = ensureLoaded(context)
            val arr = root.optJSONArray("preferences") ?: JSONArray().also { root.put("preferences", it) }
            val list = mutableListOf<JSONObject>()
            var updated = false
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("text", "").equals(cleanText, ignoreCase = true)) {
                    obj.put("kind", cleanKind)
                    obj.put("ts", now)
                    updated = true
                }
                list.add(obj)
            }
            if (!updated) {
                list.add(0, JSONObject().apply {
                    put("kind", cleanKind)
                    put("text", cleanText)
                    put("ts", now)
                })
            }
            list.sortByDescending { it.optLong("ts", 0L) }
            val trimmed = JSONArray()
            for (item in list.take(MAX_PREFS)) trimmed.put(item)
            root.put("preferences", trimmed)
            persistLocked(context, root)
        }
    }

    fun recordPersonalShortcut(
        context: Context,
        rawPhrase: String,
        intent: String,
        target: String = "",
        value: String = ""
    ) {
        val norm = rawPhrase.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\u0900-\\u097f\\s]"), " ")
            .replace(WHITESPACE_RX, " ")
            .trim()
            .take(64)
        if (norm.length < 3 || intent.isBlank() || intent == "chat") return
        if (PRIVACY_BLOCK_RX.containsMatchIn(norm)) return

        synchronized(LOCK) {
            val root = ensureLoaded(context)
            val arr = root.optJSONArray("personal_shortcuts") ?: JSONArray().also { root.put("personal_shortcuts", it) }
            val list = mutableListOf<JSONObject>()
            var found = false
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("phrase", "") == norm) {
                    obj.put("intent", intent)
                    obj.put("target", target)
                    obj.put("value", value)
                    obj.put("count", obj.optInt("count", 1) + 1)
                    obj.put("ts", now)
                    found = true
                }
                list.add(obj)
            }
            if (!found) {
                list.add(0, JSONObject().apply {
                    put("phrase", norm)
                    put("intent", intent)
                    put("target", target)
                    put("value", value)
                    put("count", 1)
                    put("ts", now)
                })
            }
            list.sortWith(compareByDescending<JSONObject> { it.optInt("count", 1) }.thenByDescending { it.optLong("ts", 0L) })
            val trimmed = JSONArray()
            for (item in list.take(MAX_SHORTCUTS)) trimmed.put(item)
            root.put("personal_shortcuts", trimmed)
            persistLocked(context, root)
        }
    }

    fun findPersonalShortcut(context: Context, rawPhrase: String): JSONObject? {
        val norm = rawPhrase.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\u0900-\\u097f\\s]"), " ")
            .replace(WHITESPACE_RX, " ")
            .trim()
        if (norm.length < 3) return null
        synchronized(LOCK) {
            val root = ensureLoaded(context)
            val arr = root.optJSONArray("personal_shortcuts") ?: return null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optInt("count", 0) >= 2 && obj.optString("phrase", "") == norm) {
                    return JSONObject(obj.toString())
                }
            }
        }
        return null
    }

    fun recordActiveTopic(context: Context, topic: String, summary: String) {
        val cleanTopic = topic.replace(WHITESPACE_RX, " ").trim().take(60)
        val cleanSum = summary.replace(WHITESPACE_RX, " ").trim().take(160)
        if (cleanTopic.length < 3 || PRIVACY_BLOCK_RX.containsMatchIn("$cleanTopic $cleanSum")) return
        synchronized(LOCK) {
            val root = ensureLoaded(context)
            val arr = root.optJSONArray("active_topics") ?: JSONArray().also { root.put("active_topics", it) }
            val list = mutableListOf<JSONObject>()
            var updated = false
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("topic", "").equals(cleanTopic, ignoreCase = true)) {
                    if (cleanSum.isNotEmpty()) obj.put("summary", cleanSum)
                    obj.put("ts", now)
                    updated = true
                }
                list.add(obj)
            }
            if (!updated) {
                list.add(0, JSONObject().apply {
                    put("topic", cleanTopic)
                    put("summary", cleanSum)
                    put("ts", now)
                })
            }
            list.sortByDescending { it.optLong("ts", 0L) }
            val trimmed = JSONArray()
            for (item in list.take(MAX_TOPICS)) trimmed.put(item)
            root.put("active_topics", trimmed)
            persistLocked(context, root)
        }
    }

    /**
     * Compact prompt injection (~500-700 chars max) containing only top relevant nodes so latency stays ~2s.
     */
    fun buildCompactPromptContext(context: Context, query: String): String {
        val qWords = query.lowercase(Locale.ROOT)
            .split(WHITESPACE_RX)
            .filter { it.length >= 3 }
        synchronized(LOCK) {
            val root = ensureLoaded(context)
            val lines = mutableListOf<String>()

            val people = root.optJSONArray("people")
            if (people != null && people.length() > 0) {
                val picked = mutableListOf<String>()
                for (i in 0 until minOf(people.length(), 12)) {
                    val p = people.optJSONObject(i) ?: continue
                    val name = p.optString("name", "")
                    val aliases = p.optJSONArray("aliases")?.let { a ->
                        (0 until a.length()).mapNotNull { idx -> a.optString(idx, "").takeIf { it.isNotEmpty() } }
                    }.orEmpty()
                    val ctx = p.optString("context", "")
                    val hay = "$name ${aliases.joinToString(" ")} $ctx".lowercase(Locale.ROOT)
                    if (picked.size < 4 || qWords.any { hay.contains(it) }) {
                        val aTag = if (aliases.isNotEmpty()) " (${aliases.joinToString("/")})" else ""
                        val cTag = if (ctx.isNotEmpty()) ": $ctx" else ""
                        picked.add("$name$aTag$cTag")
                    }
                    if (picked.size >= 5) break
                }
                if (picked.isNotEmpty()) lines.add("PEOPLE GRAPH: ${picked.joinToString("; ")}")
            }

            val prefs = root.optJSONArray("preferences")
            if (prefs != null && prefs.length() > 0) {
                val picked = mutableListOf<String>()
                for (i in 0 until minOf(prefs.length(), 10)) {
                    val pr = prefs.optJSONObject(i) ?: continue
                    val txt = pr.optString("text", "")
                    if (txt.isNotEmpty()) picked.add(txt)
                    if (picked.size >= 4) break
                }
                if (picked.isNotEmpty()) lines.add("USER PREFERENCES: ${picked.joinToString(" | ")}")
            }

            val topics = root.optJSONArray("active_topics")
            if (topics != null && topics.length() > 0) {
                val picked = mutableListOf<String>()
                for (i in 0 until minOf(topics.length(), 6)) {
                    val tp = topics.optJSONObject(i) ?: continue
                    val tName = tp.optString("topic", "")
                    val tSum = tp.optString("summary", "")
                    if (tName.isNotEmpty()) {
                        picked.add(if (tSum.isNotEmpty()) "$tName ($tSum)" else tName)
                    }
                    if (picked.size >= 3) break
                }
                if (picked.isNotEmpty()) lines.add("ACTIVE TOPICS: ${picked.joinToString("; ")}")
            }

            val shortcuts = root.optJSONArray("personal_shortcuts")
            if (shortcuts != null && shortcuts.length() > 0) {
                val picked = mutableListOf<String>()
                for (i in 0 until minOf(shortcuts.length(), 6)) {
                    val sc = shortcuts.optJSONObject(i) ?: continue
                    if (sc.optInt("count", 0) >= 2) {
                        picked.add("\"${sc.optString("phrase")}\"->${sc.optString("intent")}(${sc.optString("target")})")
                    }
                    if (picked.size >= 3) break
                }
                if (picked.isNotEmpty()) lines.add("USER SHORTCUTS: ${picked.joinToString(", ")}")
            }

            return lines.joinToString("\n").take(700)
        }
    }
}
