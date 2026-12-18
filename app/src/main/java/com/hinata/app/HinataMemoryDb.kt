package com.hinata.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MemoryEntry(
    val id: Long,
    val category: String,
    val content: String,
    val createdAt: Long
)

class HinataMemoryDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "hinata_memory.db"
        private const val DB_VERSION = 2
        private const val TABLE = "memories"
        private const val LOGS_TABLE = "daily_logs"

        private val STOP_WORDS = setOf(
            "hinata", "heena", "mere", "mera", "meri", "baare", "mein", "me", "kya",
            "yaad", "hai", "memory", "memories", "se", "ko", "ka", "ki", "ke", "wala",
            "wali", "hata", "hatao", "delete", "remove", "search", "dhoondho", "dhundho",
            "batao", "dikhao", "do", "karo", "please", "the", "about", "what", "from"
        )
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "category TEXT NOT NULL, " +
                "content TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $LOGS_TABLE (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "day_key TEXT NOT NULL, " +
                "user_text TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    private fun todayKey(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun normalize(text: String): String {
        return text.lowercase().replace(Regex("\\s+"), " ").trim()
    }

    fun logDailyInteraction(userText: String) {
        val clean = userText.replace(Regex("\\s+"), " ").trim()
        if (clean.length < 3) return
        try {
            val db = writableDatabase
            val cv = ContentValues().apply {
                put("day_key", todayKey())
                put("user_text", clean.take(280))
                put("created_at", System.currentTimeMillis())
            }
            db.insert(LOGS_TABLE, null, cv)
        } catch (_: Exception) {}
    }

    fun getTodayLogs(limit: Int = 15): List<String> {
        val out = mutableListOf<String>()
        return try {
            val db = readableDatabase
            db.rawQuery(
                "SELECT user_text FROM $LOGS_TABLE WHERE day_key = ? ORDER BY created_at ASC LIMIT ?",
                arrayOf(todayKey(), limit.coerceIn(1, 50).toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val t = c.getString(0)?.trim().orEmpty()
                    if (t.isNotEmpty()) out.add(t)
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun buildTodayJournalText(): String {
        val logs = getTodayLogs(12)
        val dateLabel = SimpleDateFormat("dd MMM yyyy", Locale.US).format(Date())
        if (logs.isEmpty()) {
            return "Daily Note ($dateLabel): Aaj koi khaas baat log nahi hui."
        }
        val unique = logs.distinct().takeLast(6)
        return "Daily Note ($dateLabel): " + unique.joinToString("; ")
    }

    fun analyzeRecentMood(): String {
        val logs = getTodayLogs(10).joinToString(" ").lowercase()
        return when {
            Regex("(thak|tired|tension|stress|gussa|angry|sad|udaas|bura|pareshan|dukhi|थक|टेंशन|गुस्सा|उदास|परेशान)").containsMatchIn(logs) ->
                "Thoda thaka ya stressed lag raha hai — thoda break aur paani le lijiye."
            Regex("(love|romantic|happy|khush|maza|mast|awesome|great|jeet|booyah|प्यार|खुश|मस्त|बढ़िया)").containsMatchIn(logs) ->
                "Aaj aapka mood kaafi chill, positive aur romantic lag raha hai!"
            Regex("(free\\s*fire|game|match|rank|khel|गेम|मैच)").containsMatchIn(logs) ->
                "Aaj full gaming aur focused mode mein hain aap!"
            else ->
                "Aaj aapka mood bilkul calm aur balanced lag raha hai!"
        }
    }

    private fun findDuplicateId(db: SQLiteDatabase, cleanContent: String): Long? {
        val normTarget = normalize(cleanContent)
        if (normTarget.isEmpty()) return null
        return try {
            db.rawQuery(
                "SELECT id, content FROM $TABLE ORDER BY created_at DESC LIMIT 100",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val existing = normalize(c.getString(1) ?: "")
                    if (existing == normTarget) {
                        return id
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun rememberWithStatus(category: String, content: String): Pair<Long, Boolean> {
        val clean = content.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return -1L to false
        return try {
            val db = writableDatabase
            val now = System.currentTimeMillis()
            val dupId = findDuplicateId(db, clean)
            if (dupId != null) {
                val cv = ContentValues().apply {
                    put("created_at", now)
                    if (category.isNotBlank()) put("category", category.trim())
                }
                db.update(TABLE, cv, "id = ?", arrayOf(dupId.toString()))
                dupId to false
            } else {
                val cv = ContentValues().apply {
                    put("category", category.trim().ifEmpty { "general" })
                    put("content", clean)
                    put("created_at", now)
                }
                val id = db.insert(TABLE, null, cv)
                id to (id >= 0L)
            }
        } catch (_: Exception) {
            -1L to false
        }
    }

    fun remember(category: String, content: String): Long {
        return rememberWithStatus(category, content).first
    }

    fun getRecentMemories(limit: Int = 8): List<MemoryEntry> {
        val out = mutableListOf<MemoryEntry>()
        return try {
            val db = readableDatabase
            db.rawQuery(
                "SELECT id, category, content, created_at FROM $TABLE ORDER BY created_at DESC LIMIT ?",
                arrayOf(limit.coerceIn(1, 50).toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        MemoryEntry(
                            id = c.getLong(0),
                            category = c.getString(1) ?: "general",
                            content = c.getString(2) ?: "",
                            createdAt = c.getLong(3)
                        )
                    )
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun searchMemories(keyword: String, limit: Int = 8): List<MemoryEntry> {
        val clean = normalize(keyword)
        if (clean.isEmpty()) return getRecentMemories(limit)
        val tokens = clean.split(" ")
            .map { it.trim(' ', ',', '.', ':', ';', '-', '?', '!') }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
            .take(5)
        if (tokens.isEmpty()) return getRecentMemories(limit)

        val out = mutableListOf<MemoryEntry>()
        return try {
            val db = readableDatabase
            val whereClause = tokens.joinToString(" OR ") { "LOWER(content) LIKE ? OR LOWER(category) LIKE ?" }
            val args = mutableListOf<String>()
            for (tk in tokens) {
                args.add("%$tk%")
                args.add("%$tk%")
            }
            args.add(limit.coerceIn(1, 30).toString())

            db.rawQuery(
                "SELECT id, category, content, created_at FROM $TABLE WHERE $whereClause ORDER BY created_at DESC LIMIT ?",
                args.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        MemoryEntry(
                            id = c.getLong(0),
                            category = c.getString(1) ?: "general",
                            content = c.getString(2) ?: "",
                            createdAt = c.getLong(3)
                        )
                    )
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun deleteMatchingMemory(keyword: String): MemoryEntry? {
        val matches = searchMemories(keyword, 1)
        val target = matches.firstOrNull() ?: return null
        return try {
            val db = writableDatabase
            val deleted = db.delete(TABLE, "id = ?", arrayOf(target.id.toString()))
            if (deleted > 0) target else null
        } catch (_: Exception) {
            null
        }
    }

    fun clearAllMemories(): Int {
        return try {
            val db = writableDatabase
            db.delete(TABLE, null, null)
        } catch (_: Exception) {
            0
        }
    }

    fun formatMemorySummary(limit: Int = 5): String {
        val items = getRecentMemories(limit)
        if (items.isEmpty()) return ""
        return items.joinToString(" | ") { it.content }
    }
}
