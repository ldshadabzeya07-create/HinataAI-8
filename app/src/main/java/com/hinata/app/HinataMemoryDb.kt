package com.hinata.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class MemoryEntry(
    val id: Long,
    val category: String,
    val content: String,
    val createdAt: Long,
    val title: String = "",
    val eventDate: String? = null,
    val keywords: String = "",
    val importance: Int = 3,
    val isPrivate: Boolean = false,
    val lastRecalledAt: Long = 0L
)

/**
 * Persistent Two-Tier Memory & Moments SQLite Database (`hinata_memories.db`, v38.0).
 * - Standard Mode (default): caps at 50 rows, pruning oldest low-importance items while protecting birthdays/dates.
 * - Creator VIP Mode (SHA-256 unlocked): zero row limit, Private Vault (`is_private=1`), deep recall,
 *   3-day upcoming date/deadline radar, On-This-Day flashbacks, and JSON backup export/import.
 */
class HinataMemoryDb(context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext

    companion object {
        const val DB_NAME = "hinata_memories.db"
        private const val LEGACY_DB_NAME = "hinata_memory.db"
        private const val DB_VERSION = 3
        private const val TABLE = "memories"
        private const val LOGS_TABLE = "daily_logs"

        const val STANDARD_LIMIT = 50
        private const val PREF_NAME = "hinata_prefs"
        private const val KEY_CREATOR_UNLOCKED = "creator_vip_unlocked"
        private const val KEY_OWNER_MODE = "owner_mode"
        private const val CREATOR_CODE_SHA256 = "5d929a02cd3c6506198007d9025c369c4905411023aa3a520c2d91ee3a1d7196"

        private val dbExecutor = Executors.newSingleThreadExecutor()
        private val mainHandler = Handler(Looper.getMainLooper())

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val MOOD_STRESS_REGEX = Regex("(thak|tired|tension|stress|gussa|angry|sad|udaas|bura|pareshan|dukhi|थक|टेंशन|गुस्सा|उदास|परेशान)")
        private val MOOD_HAPPY_REGEX = Regex("(love|romantic|happy|khush|maza|mast|awesome|great|jeet|booyah|प्यार|खुश|मस्त|बढ़िया)")
        private val MOOD_GAME_REGEX = Regex("(free\\s*fire|game|match|rank|khel|गेम|मैच)")

        private val STOP_WORDS = setOf(
            "hinata", "heena", "mere", "mera", "meri", "baare", "mein", "me", "kya",
            "yaad", "hai", "memory", "memories", "se", "ko", "ka", "ki", "ke", "wala",
            "wali", "hata", "hatao", "delete", "remove", "search", "dhoondho", "dhundho",
            "batao", "dikhao", "do", "karo", "please", "the", "about", "what", "from"
        )

        fun sha256Hex(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format(Locale.US, "%02x", b))
            }
            return sb.toString()
        }

        fun verifyAndUnlockCreator(context: Context, codeInput: String): Boolean {
            val clean = codeInput.trim().uppercase(Locale.US)
            if (clean.isEmpty()) return false
            val matches = sha256Hex(clean) == CREATOR_CODE_SHA256
            if (matches) {
                context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_CREATOR_UNLOCKED, true)
                    .putBoolean(KEY_OWNER_MODE, true)
                    .apply()
            }
            return matches
        }

        fun lockCreatorMode(context: Context) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_CREATOR_UNLOCKED, false)
                .putBoolean(KEY_OWNER_MODE, false)
                .apply()
        }

        fun isCreatorUnlocked(context: Context): Boolean {
            val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            return p.getBoolean(KEY_CREATOR_UNLOCKED, false) || p.getBoolean(KEY_OWNER_MODE, false)
        }
    }

    init {
        migrateLegacyDbIfNeeded()
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try {
            db.enableWriteAheadLogging()
        } catch (_: Exception) {}
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "category TEXT NOT NULL, " +
                "title TEXT NOT NULL DEFAULT '', " +
                "content TEXT NOT NULL, " +
                "event_date TEXT, " +
                "keywords TEXT NOT NULL DEFAULT '', " +
                "importance INTEGER NOT NULL DEFAULT 3, " +
                "is_private INTEGER NOT NULL DEFAULT 0, " +
                "created_at INTEGER NOT NULL, " +
                "last_recalled_at INTEGER NOT NULL DEFAULT 0)"
        )
        ensureIndexes(db)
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
        val existingCols = mutableSetOf<String>()
        try {
            db.rawQuery("PRAGMA table_info($TABLE)", null).use { c ->
                while (c.moveToNext()) existingCols.add(c.getString(1) ?: "")
            }
            if ("title" !in existingCols) db.execSQL("ALTER TABLE $TABLE ADD COLUMN title TEXT NOT NULL DEFAULT ''")
            if ("event_date" !in existingCols) db.execSQL("ALTER TABLE $TABLE ADD COLUMN event_date TEXT")
            if ("keywords" !in existingCols) db.execSQL("ALTER TABLE $TABLE ADD COLUMN keywords TEXT NOT NULL DEFAULT ''")
            if ("importance" !in existingCols) db.execSQL("ALTER TABLE $TABLE ADD COLUMN importance INTEGER NOT NULL DEFAULT 3")
            if ("is_private" !in existingCols) db.execSQL("ALTER TABLE $TABLE ADD COLUMN is_private INTEGER NOT NULL DEFAULT 0")
            if ("last_recalled_at" !in existingCols) db.execSQL("ALTER TABLE $TABLE ADD COLUMN last_recalled_at INTEGER NOT NULL DEFAULT 0")
        } catch (_: Exception) {}
        ensureIndexes(db)
    }

    private fun ensureIndexes(db: SQLiteDatabase) {
        try {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_category ON $TABLE(category)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_event_date ON $TABLE(event_date)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_private ON $TABLE(is_private)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_created ON $TABLE(created_at)")
        } catch (_: Exception) {}
    }

    private fun migrateLegacyDbIfNeeded() {
        val prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean("legacy_memory_migrated_v3", false)) return
        prefs.edit().putBoolean("legacy_memory_migrated_v3", true).apply()
        val legacyFile: File = appContext.getDatabasePath(LEGACY_DB_NAME)
        if (!legacyFile.exists()) return
        try {
            val curCount = getTotalMemoryCount(includePrivate = true)
            if (curCount > 0) return
            val oldDb = SQLiteDatabase.openDatabase(legacyFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            oldDb.use { odb ->
                odb.rawQuery("SELECT category, content, created_at FROM memories ORDER BY created_at ASC LIMIT 200", null).use { c ->
                    val wdb = writableDatabase
                    while (c.moveToNext()) {
                        val rawCat = c.getString(0) ?: "PERSONAL_FACT"
                        val content = c.getString(1)?.trim().orEmpty()
                        val ts = c.getLong(2)
                        if (content.isNotEmpty()) {
                            val cv = ContentValues().apply {
                                put("category", mapCategory(rawCat))
                                put("title", content.take(40))
                                put("content", content)
                                put("keywords", buildKeywords(content))
                                put("importance", 3)
                                put("is_private", 0)
                                put("created_at", if (ts > 0L) ts else System.currentTimeMillis())
                                put("last_recalled_at", 0L)
                            }
                            wdb.insert(TABLE, null, cv)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun mapCategory(raw: String): String {
        return when (raw.trim().uppercase(Locale.US)) {
            "HAPPY_MOMENT", "MOMENT", "HAPPY" -> "HAPPY_MOMENT"
            "IMPORTANT_DATE", "BIRTHDAY", "ANNIVERSARY", "DATE" -> "IMPORTANT_DATE"
            "WORK_TASK", "TASK", "TODO", "NOTE", "DAILY_JOURNAL" -> "WORK_TASK"
            "PEOPLE_PREF", "PREFERENCE", "PREF" -> "PEOPLE_PREF"
            "VIBE_STYLE", "VIBE", "JOKE" -> "VIBE_STYLE"
            else -> "PERSONAL_FACT"
        }
    }

    private fun expandBilingualTokens(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        val rawTokens = raw.lowercase(Locale.US)
            .split(Regex("[^a-z0-9\\u0900-\\u097f]+"))
            .filter { it.length >= 2 }
        for (tk in rawTokens) {
            out.add(tk)
            val mapped = when (tk) {
                "pasandida", "\u092A\u0938\u0902\u0926\u0940\u0926\u093E", "fav", "favourite", "favorite" -> "favorite"
                "rang", "ranj", "\u0930\u0902\u0917", "color", "colour", "kalar", "\u0915\u0932\u0930" -> "color"
                "naam", "\u0928\u093E\u092E", "name" -> "name"
                "janamdin", "\u091C\u0928\u094D\u092E\u0926\u093F\u0928", "bday", "birthday" -> "birthday"
                "shahar", "\u0936\u0939\u0930", "city" -> "city"
                "gaon", "\u0917\u093E\u0902\u0935", "village" -> "village"
                "khana", "\u0916\u093E\u0928\u093E", "food" -> "food"
                "neela", "\u0928\u0940\u0932\u093E", "blue" -> "blue"
                "laal", "\u0932\u093E\u0932", "red" -> "red"
                "hara", "\u0939\u0930\u093E", "green" -> "green"
                "kaala", "kala", "\u0915\u093E\u0932\u093E", "black" -> "black"
                "safed", "\u0938\u092B\u0947\u0926", "white" -> "white"
                "peela", "pila", "\u092A\u0940\u0932\u093E", "yellow" -> "yellow"
                else -> ""
            }
            if (mapped.isNotEmpty()) out.add(mapped)
        }
        return out.toList()
    }

    private fun buildKeywords(text: String, explicit: String = ""): String {
        val combined = "$explicit $text"
        return expandBilingualTokens(combined)
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
            .take(16)
            .joinToString(",")
    }

    private fun todayKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun normalize(text: String): String = text.lowercase(Locale.US).replace(WHITESPACE_REGEX, " ").trim()

    fun logDailyInteractionAsync(userText: String) {
        dbExecutor.execute { logDailyInteraction(userText) }
    }

    fun rememberWithStatusAsync(category: String, content: String, onDone: ((Pair<Long, Boolean>) -> Unit)? = null) {
        dbExecutor.execute {
            val res = rememberWithStatus(category, content)
            if (onDone != null) mainHandler.post { onDone(res) }
        }
    }

    fun saveTodayJournalAsync(onDone: (String) -> Unit) {
        dbExecutor.execute {
            val journal = buildTodayJournalText()
            saveMemory("WORK_TASK", "Daily Note", journal, todayKey(), "journal,daily", importance = 2, isPrivate = false)
            mainHandler.post { onDone(journal) }
        }
    }

    fun clearAllMemoriesAsync(onDone: (Int) -> Unit) {
        dbExecutor.execute {
            val cnt = clearAllMemories()
            mainHandler.post { onDone(cnt) }
        }
    }

    fun deleteMatchingMemoryAsync(keyword: String, onDone: (MemoryEntry?) -> Unit) {
        dbExecutor.execute {
            val removed = deleteMatchingMemory(keyword)
            mainHandler.post { onDone(removed) }
        }
    }

    fun searchOrRecentAsync(query: String, limit: Int = 5, onDone: (List<MemoryEntry>) -> Unit) {
        dbExecutor.execute {
            val list = if (query.length >= 2) searchMemories(query, limit) else getRecentMemories(limit)
            mainHandler.post { onDone(list) }
        }
    }

    fun formatMemorySummaryAsync(limit: Int = 5, onDone: (String) -> Unit) {
        dbExecutor.execute {
            val summary = formatMemorySummary(limit)
            mainHandler.post { onDone(summary) }
        }
    }

    fun logDailyInteraction(userText: String) {
        val clean = userText.replace(WHITESPACE_REGEX, " ").trim()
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
        val logs = getTodayLogs(10).joinToString(" ").lowercase(Locale.US)
        return when {
            MOOD_STRESS_REGEX.containsMatchIn(logs) ->
                "Thoda thaka ya stressed lag raha hai — thoda break aur paani le lijiye."
            MOOD_HAPPY_REGEX.containsMatchIn(logs) ->
                "Aaj aapka mood kaafi chill, positive aur energetic lag raha hai!"
            MOOD_GAME_REGEX.containsMatchIn(logs) ->
                "Aaj full gaming aur focused mode mein hain aap!"
            else ->
                "Aaj aapka mood bilkul calm aur balanced lag raha hai!"
        }
    }

    private fun findDedupeMatchId(
        db: SQLiteDatabase,
        category: String,
        title: String,
        cleanContent: String
    ): Long? {
        val normContent = normalize(cleanContent)
        val normTitle = normalize(title)
        if (normContent.isEmpty()) return null
        return try {
            db.rawQuery(
                "SELECT id, category, title, content FROM $TABLE ORDER BY created_at DESC LIMIT 150",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val exCat = c.getString(1) ?: ""
                    val exTitle = normalize(c.getString(2) ?: "")
                    val exContent = normalize(c.getString(3) ?: "")
                    if (exContent == normContent) return id
                    // Update existing non-HappyMoment facts with matching title instead of duplicating
                    if (category != "HAPPY_MOMENT" && exCat == category && normTitle.length >= 4 && exTitle == normTitle) {
                        return id
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun enforceStandardCapIfNeeded(db: SQLiteDatabase) {
        if (isCreatorUnlocked(appContext)) return
        try {
            var total = 0
            db.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
                if (c.moveToFirst()) total = c.getInt(0)
            }
            while (total > STANDARD_LIMIT) {
                var victimId = -1L
                // Protect birthdays/important dates (event_date set) & higher importance first; prune oldest importance<=2
                db.rawQuery(
                    "SELECT id FROM $TABLE ORDER BY " +
                        "CASE WHEN event_date IS NOT NULL AND event_date != '' THEN 1 ELSE 0 END ASC, " +
                        "CASE WHEN importance <= 2 THEN 0 ELSE 1 END ASC, " +
                        "importance ASC, created_at ASC LIMIT 1",
                    null
                ).use { c ->
                    if (c.moveToFirst()) victimId = c.getLong(0)
                }
                if (victimId <= 0L) break
                val del = db.delete(TABLE, "id = ?", arrayOf(victimId.toString()))
                if (del <= 0) break
                total--
            }
        } catch (_: Exception) {}
    }

    fun saveMemory(
        category: String,
        title: String = "",
        content: String,
        eventDate: String? = null,
        keywords: String = "",
        importance: Int = 3,
        isPrivate: Boolean = false
    ): Pair<Long, Boolean> {
        val cleanContent = content.replace(WHITESPACE_REGEX, " ").trim()
        if (cleanContent.isEmpty()) return -1L to false
        val mappedCat = mapCategory(category)
        val cleanTitle = title.replace(WHITESPACE_REGEX, " ").trim().ifEmpty { cleanContent.take(48) }
        val cleanDate = eventDate?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val clampedImp = importance.coerceIn(1, 5)
        val safePrivate = if (isPrivate && isCreatorUnlocked(appContext)) 1 else 0
        val cleanKeywords = buildKeywords(cleanContent, "$cleanTitle $keywords")

        return try {
            val db = writableDatabase
            val now = System.currentTimeMillis()
            val dupId = findDedupeMatchId(db, mappedCat, cleanTitle, cleanContent)
            if (dupId != null) {
                val cv = ContentValues().apply {
                    put("category", mappedCat)
                    put("title", cleanTitle)
                    put("content", cleanContent)
                    if (cleanDate != null) put("event_date", cleanDate)
                    put("keywords", cleanKeywords)
                    put("importance", clampedImp)
                    put("is_private", safePrivate)
                    put("created_at", now)
                }
                db.update(TABLE, cv, "id = ?", arrayOf(dupId.toString()))
                dupId to false
            } else {
                val cv = ContentValues().apply {
                    put("category", mappedCat)
                    put("title", cleanTitle)
                    put("content", cleanContent)
                    if (cleanDate != null) put("event_date", cleanDate)
                    put("keywords", cleanKeywords)
                    put("importance", clampedImp)
                    put("is_private", safePrivate)
                    put("created_at", now)
                    put("last_recalled_at", 0L)
                }
                val id = db.insert(TABLE, null, cv)
                enforceStandardCapIfNeeded(db)
                id to (id >= 0L)
            }
        } catch (_: Exception) {
            -1L to false
        }
    }

    fun rememberWithStatus(category: String, content: String): Pair<Long, Boolean> {
        val imp = if (category.contains("date", ignoreCase = true) || category.contains("birth", ignoreCase = true)) 5 else 3
        return saveMemory(category = category, title = "", content = content, importance = imp, isPrivate = false)
    }

    fun remember(category: String, content: String): Long = rememberWithStatus(category, content).first

    private fun cursorToEntry(c: android.database.Cursor): MemoryEntry {
        return MemoryEntry(
            id = c.getLong(0),
            category = c.getString(1) ?: "PERSONAL_FACT",
            title = c.getString(2) ?: "",
            content = c.getString(3) ?: "",
            eventDate = c.getString(4),
            keywords = c.getString(5) ?: "",
            importance = c.getInt(6),
            isPrivate = c.getInt(7) == 1,
            createdAt = c.getLong(8),
            lastRecalledAt = c.getLong(9)
        )
    }

    private val SELECT_COLS = "id, category, title, content, event_date, keywords, importance, is_private, created_at, last_recalled_at"

    fun getTotalMemoryCount(includePrivate: Boolean = isCreatorUnlocked(appContext)): Int {
        return try {
            val db = readableDatabase
            val sql = if (includePrivate) "SELECT COUNT(*) FROM $TABLE" else "SELECT COUNT(*) FROM $TABLE WHERE is_private = 0"
            db.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Exception) {
            0
        }
    }

    fun getDbSizeKb(): Long {
        return try {
            val f = appContext.getDatabasePath(DB_NAME)
            if (f.exists()) (f.length() + 1023L) / 1024L else 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun runMaintenanceHygiene() {
        dbExecutor.execute {
            try {
                val db = writableDatabase
                val cutoffMs = System.currentTimeMillis() - (30L * 24L * 3600L * 1000L)
                db.delete(LOGS_TABLE, "created_at < ?", arrayOf(cutoffMs.toString()))
                db.rawQuery("PRAGMA optimize", null).use { }
            } catch (_: Exception) {}
        }
    }

    fun getHealthStatsJson(): JSONObject {
        val out = JSONObject()
        return try {
            val db = readableDatabase
            var quickOk = false
            try {
                db.rawQuery("PRAGMA quick_check(1)", null).use { c ->
                    if (c.moveToFirst()) {
                        quickOk = c.getString(0).equals("ok", ignoreCase = true)
                    }
                }
            } catch (_: Exception) {}
            val logCount = try {
                db.rawQuery("SELECT COUNT(*) FROM $LOGS_TABLE", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            } catch (_: Exception) { 0 }
            out.put("ok", quickOk)
            out.put("walEnabled", db.isWriteAheadLoggingEnabled)
            out.put("memoriesCount", getTotalMemoryCount(isCreatorUnlocked(appContext)))
            out.put("dailyLogsCount", logCount)
            out.put("dbSizeKb", getDbSizeKb())
            out
        } catch (ex: Exception) {
            out.put("ok", false).put("error", ex.message ?: "DB check failed")
        }
    }

    fun getRecentMemories(limit: Int = 8, includePrivate: Boolean = isCreatorUnlocked(appContext)): List<MemoryEntry> {
        val out = mutableListOf<MemoryEntry>()
        val maxCap = if (includePrivate) limit.coerceIn(1, 500) else limit.coerceIn(1, STANDARD_LIMIT)
        return try {
            val db = readableDatabase
            val where = if (includePrivate) "" else "WHERE is_private = 0 "
            db.rawQuery(
                "SELECT $SELECT_COLS FROM $TABLE ${where}ORDER BY created_at DESC LIMIT ?",
                arrayOf(maxCap.toString())
            ).use { c ->
                while (c.moveToNext()) out.add(cursorToEntry(c))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun queryFilteredMemories(
        categoryFilter: String = "ALL",
        searchQuery: String = "",
        limit: Int = 150
    ): List<MemoryEntry> {
        val creator = isCreatorUnlocked(appContext)
        val out = mutableListOf<MemoryEntry>()
        return try {
            val db = readableDatabase
            val clauses = mutableListOf<String>()
            val args = mutableListOf<String>()

            if (!creator) {
                clauses.add("is_private = 0")
            }
            when (categoryFilter.uppercase(Locale.US)) {
                "HAPPY", "HAPPY_MOMENT" -> clauses.add("category = 'HAPPY_MOMENT'")
                "DATES", "IMPORTANT_DATE" -> clauses.add("category = 'IMPORTANT_DATE'")
                "PERSONAL_WORK" -> clauses.add("category IN ('PERSONAL_FACT', 'WORK_TASK', 'PEOPLE_PREF', 'VIBE_STYLE')")
                "PRIVATE", "VAULT" -> {
                    if (!creator) return emptyList()
                    clauses.add("is_private = 1")
                }
            }
            val cleanQ = searchQuery.trim().lowercase(Locale.US)
            if (cleanQ.isNotEmpty()) {
                clauses.add("(LOWER(title) LIKE ? OR LOWER(content) LIKE ? OR LOWER(keywords) LIKE ?)")
                args.add("%$cleanQ%")
                args.add("%$cleanQ%")
                args.add("%$cleanQ%")
            }
            val whereSql = if (clauses.isNotEmpty()) "WHERE " + clauses.joinToString(" AND ") + " " else ""
            val effLimit = if (creator) limit.coerceIn(1, 1000) else limit.coerceIn(1, STANDARD_LIMIT)
            args.add(effLimit.toString())

            db.rawQuery(
                "SELECT $SELECT_COLS FROM $TABLE ${whereSql}ORDER BY importance DESC, created_at DESC LIMIT ?",
                args.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) out.add(cursorToEntry(c))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun searchMemories(keyword: String, limit: Int = 8, includePrivate: Boolean = isCreatorUnlocked(appContext)): List<MemoryEntry> {
        val clean = normalize(keyword)
        if (clean.isEmpty()) return getRecentMemories(limit, includePrivate)
        val tokens = expandBilingualTokens("$keyword $clean")
            .map { it.trim(' ', ',', '.', ':', ';', '-', '?', '!') }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
            .take(8)
        if (tokens.isEmpty()) return getRecentMemories(limit, includePrivate)

        val out = mutableListOf<MemoryEntry>()
        return try {
            val db = readableDatabase
            val tokenClause = tokens.joinToString(" OR ") { "(LOWER(content) LIKE ? OR LOWER(title) LIKE ? OR LOWER(keywords) LIKE ?)" }
            val privClause = if (includePrivate) "" else "is_private = 0 AND "
            val args = mutableListOf<String>()
            for (tk in tokens) {
                args.add("%$tk%")
                args.add("%$tk%")
                args.add("%$tk%")
            }
            args.add(limit.coerceIn(1, 50).toString())

            db.rawQuery(
                "SELECT $SELECT_COLS FROM $TABLE WHERE $privClause($tokenClause) ORDER BY importance DESC, created_at DESC LIMIT ?",
                args.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) out.add(cursorToEntry(c))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun deleteById(id: Long): Boolean {
        return try {
            writableDatabase.delete(TABLE, "id = ?", arrayOf(id.toString())) > 0
        } catch (_: Exception) {
            false
        }
    }

    fun deleteMatchingMemory(keyword: String): MemoryEntry? {
        val matches = searchMemories(keyword, 1)
        val target = matches.firstOrNull() ?: return null
        return if (deleteById(target.id)) target else null
    }

    fun clearAllMemories(): Int {
        return try {
            writableDatabase.delete(TABLE, null, null)
        } catch (_: Exception) {
            0
        }
    }

    fun formatMemorySummary(limit: Int = 5): String {
        val items = getRecentMemories(limit)
        if (items.isEmpty()) return ""
        return items.joinToString(" | ") { it.content }
    }

    /**
     * Builds intelligent AI recall block respecting Standard (top 5 + today date) vs
     * Creator VIP Mode (top 15 + core profile + 3-day date radar + On-This-Day flashbacks + Private Vault).
     */
    fun buildAiRecallContext(userQuery: String): String {
        val creator = isCreatorUnlocked(appContext)
        val db = readableDatabase
        val privVal = if (creator) 1 else 0
        val recalledIds = mutableSetOf<Long>()
        val sb = StringBuilder()

        try {
            // 1. Date matching keys: Today + next 3 days (radar)
            val cal = Calendar.getInstance()
            val todayMmDd = SimpleDateFormat("MM-dd", Locale.US).format(cal.time)
            val todayYyyyMmDd = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
            val upcomingMmDd = mutableListOf<String>()
            val upcomingFull = mutableListOf<String>()
            for (d in 0..3) {
                val c2 = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, d) }
                upcomingMmDd.add(SimpleDateFormat("MM-dd", Locale.US).format(c2.time))
                upcomingFull.add(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c2.time))
            }

            val dateAlerts = mutableListOf<MemoryEntry>()
            val targetMmList = if (creator) upcomingMmDd else listOf(todayMmDd)
            val targetFullList = if (creator) upcomingFull else listOf(todayYyyyMmDd)
            val dateArgs = mutableListOf<String>()
            dateArgs.add(privVal.toString())
            val mmQ = targetMmList.joinToString(",") { "?" }
            val fullQ = targetFullList.joinToString(",") { "?" }
            dateArgs.addAll(targetMmList)
            dateArgs.addAll(targetFullList)
            db.rawQuery(
                "SELECT $SELECT_COLS FROM $TABLE WHERE (is_private = 0 OR ? = 1) AND (event_date IN ($mmQ) OR event_date IN ($fullQ)) ORDER BY importance DESC",
                dateArgs.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    val e = cursorToEntry(c)
                    dateAlerts.add(e)
                    recalledIds.add(e.id)
                }
            }
            if (dateAlerts.isNotEmpty()) {
                val label = if (creator) "Upcoming Dates & Deadlines (3-Day Radar)" else "Today's Special Dates"
                sb.append("$label: ").append(dateAlerts.joinToString(" | ") { "[${it.eventDate}] ${it.title}: ${it.content}" }).append("\n")
            }

            // 2. Relevant memories by query (Standard = top 5, Creator = top 15)
            val relLimit = if (creator) 15 else 5
            val relevant = searchMemories(userQuery, relLimit, includePrivate = creator)
            for (r in relevant) recalledIds.add(r.id)
            if (relevant.isNotEmpty()) {
                sb.append("Relevant Memories: ").append(
                    relevant.joinToString(" | ") { e ->
                        val pTag = if (e.isPrivate) "[SECRET] " else ""
                        "$pTag(${e.category}) ${e.content}"
                    }
                ).append("\n")
            }

            // 3. Creator Mode deep intelligence: Core Profile (importance >= 4), Vibe Style, & On-This-Day Flashbacks
            if (creator) {
                val core = mutableListOf<MemoryEntry>()
                db.rawQuery(
                    "SELECT $SELECT_COLS FROM $TABLE WHERE importance >= 4 ORDER BY importance DESC, created_at DESC LIMIT 12",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val e = cursorToEntry(c)
                        if (recalledIds.add(e.id)) core.add(e)
                    }
                }
                if (core.isNotEmpty()) {
                    sb.append("Core Profile & Priorities: ").append(core.joinToString(" | ") { it.content }).append("\n")
                }

                val vibeNotes = mutableListOf<String>()
                db.rawQuery(
                    "SELECT content FROM $TABLE WHERE category = 'VIBE_STYLE' ORDER BY created_at DESC LIMIT 5",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        c.getString(0)?.takeIf { it.isNotBlank() }?.let { vibeNotes.add(it) }
                    }
                }
                if (vibeNotes.isNotEmpty()) {
                    sb.append("Creator Inside Jokes & Vibe Style: ").append(vibeNotes.joinToString(" | ")).append("\n")
                }

                // On This Day monthly/yearly flashbacks for Happy Moments (>= 25 days old matching today's day of month)
                val todayDom = cal.get(Calendar.DAY_OF_MONTH)
                val todayYear = cal.get(Calendar.YEAR)
                val todayMonth = cal.get(Calendar.MONTH)
                val flashbacks = mutableListOf<String>()
                db.rawQuery(
                    "SELECT $SELECT_COLS FROM $TABLE WHERE category = 'HAPPY_MOMENT' ORDER BY created_at DESC LIMIT 80",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val e = cursorToEntry(c)
                        val cPast = Calendar.getInstance().apply { timeInMillis = e.createdAt }
                        val sameDom = cPast.get(Calendar.DAY_OF_MONTH) == todayDom
                        val isPastMonthOrYear = cPast.get(Calendar.YEAR) < todayYear ||
                            (cPast.get(Calendar.YEAR) == todayYear && cPast.get(Calendar.MONTH) < todayMonth)
                        if (sameDom && isPastMonthOrYear) {
                            val dStr = SimpleDateFormat("dd MMM yyyy", Locale.US).format(Date(e.createdAt))
                            flashbacks.add("[$dStr] ${e.content}")
                            recalledIds.add(e.id)
                            if (flashbacks.size >= 3) break
                        }
                    }
                }
                if (flashbacks.isNotEmpty()) {
                    sb.append("On This Day Flashbacks (mention naturally if relevant): ").append(flashbacks.joinToString(" | ")).append("\n")
                }
            }

            if (recalledIds.isNotEmpty()) {
                markRecalledAsync(recalledIds.toList())
            }
        } catch (_: Exception) {}
        return sb.toString().trim()
    }

    private fun markRecalledAsync(ids: List<Long>) {
        if (ids.isEmpty()) return
        dbExecutor.execute {
            try {
                val now = System.currentTimeMillis()
                val db = writableDatabase
                val cv = ContentValues().apply { put("last_recalled_at", now) }
                for (id in ids) {
                    db.update(TABLE, cv, "id = ?", arrayOf(id.toString()))
                }
            } catch (_: Exception) {}
        }
    }

    fun exportBackupJson(): String {
        val creator = isCreatorUnlocked(appContext)
        val arr = JSONArray()
        val items = queryFilteredMemories(categoryFilter = "ALL", searchQuery = "", limit = if (creator) 2000 else STANDARD_LIMIT)
        for (m in items) {
            arr.put(JSONObject().apply {
                put("category", m.category)
                put("title", m.title)
                put("content", m.content)
                put("event_date", m.eventDate ?: JSONObject.NULL)
                put("keywords", m.keywords)
                put("importance", m.importance)
                put("is_private", if (m.isPrivate) 1 else 0)
                put("created_at", m.createdAt)
            })
        }
        return JSONObject().apply {
            put("version", DB_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("count", arr.length())
            put("memories", arr)
        }.toString(2)
    }

    fun importBackupJson(rawJson: String): JSONObject {
        return try {
            val root = JSONObject(rawJson)
            val arr = root.optJSONArray("memories") ?: JSONArray()
            var imported = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val content = obj.optString("content", "").trim()
                if (content.isEmpty()) continue
                val res = saveMemory(
                    category = obj.optString("category", "PERSONAL_FACT"),
                    title = obj.optString("title", ""),
                    content = content,
                    eventDate = if (obj.isNull("event_date")) null else obj.optString("event_date", ""),
                    keywords = obj.optString("keywords", ""),
                    importance = obj.optInt("importance", 3),
                    isPrivate = obj.optInt("is_private", 0) == 1
                )
                if (res.first > 0L) imported++
            }
            JSONObject().apply {
                put("ok", true)
                put("imported", imported)
                put("total", getTotalMemoryCount())
            }
        } catch (ex: Exception) {
            JSONObject().apply {
                put("ok", false)
                put("error", ex.message ?: "Invalid backup JSON")
            }
        }
    }
}
