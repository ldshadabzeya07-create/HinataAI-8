package com.hinata.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class ExamSubjectRecord(
    val id: Long,
    val name: String,
    val scheduleHour: Int,
    val scheduleMinute: Int,
    val scheduleEnabled: Boolean,
    val totalCount: Int,
    val pendingCount: Int,
    val learningCount: Int,
    val masteredCount: Int
)

data class ExamQuestionRecord(
    val id: Long,
    val subjectId: Long,
    val subjectName: String,
    val sourceDoc: String,
    val question: String,
    val answer: String,
    val status: String,
    val reviewCount: Int
)

/**
 * Persistent SQLite store (`hinata_exam_coach.db`) for Board Exam 2027 Subject-Wise PDF Mastery Coach.
 * Shared across MainActivity WebView UI and BubbleService hands-free voice commands.
 * Scheduling is 100% opt-in per subject (zero unsolicited studying nagging).
 */
class HinataExamCoachDb(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {

    companion object {
        private const val DB_NAME = "hinata_exam_coach.db"
        private const val DB_VERSION = 1
        private const val PREF_NAME = "hinata_prefs"
        private const val KEY_ACTIVE_SUBJ_ID = "exam_active_subject_id"
        private const val KEY_ACTIVE_Q_ID = "exam_active_question_id"

        const val STATUS_PENDING = "PENDING"
        const val STATUS_LEARNING = "LEARNING"
        const val STATUS_MASTERED = "MASTERED"

        private val dbLock = Any()

        fun scheduleSubjectAlarm(context: Context, subjectId: Long, subjectName: String, hour: Int, minute: Int) {
            val appCtx = context.applicationContext
            if (hour !in 0..23 || minute !in 0..59) return
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis() + 20_000L) {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            val pi = buildSubjectPendingIntent(appCtx, subjectId, subjectName)
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            } catch (_: Exception) {
                try { am.set(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi) } catch (_: Exception) {}
            }
        }

        fun cancelSubjectAlarm(context: Context, subjectId: Long, subjectName: String = "") {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            try {
                am.cancel(buildSubjectPendingIntent(appCtx, subjectId, subjectName))
            } catch (_: Exception) {}
        }

        fun restoreAllSchedules(context: Context) {
            val db = HinataExamCoachDb(context)
            try {
                for (sub in db.listSubjects()) {
                    if (sub.scheduleEnabled && sub.scheduleHour in 0..23) {
                        scheduleSubjectAlarm(context, sub.id, sub.name, sub.scheduleHour, sub.scheduleMinute)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { db.close() } catch (_: Exception) {}
            }
        }

        private fun buildSubjectPendingIntent(context: Context, subjectId: Long, subjectName: String): PendingIntent {
            val intent = Intent(context, ExamCoachReceiver::class.java).apply {
                action = ExamCoachReceiver.ACTION_EXAM_SUBJECT_REMINDER
                putExtra("subject_id", subjectId)
                putExtra("subject_name", subjectName)
            }
            val reqCode = 9300 + ((subjectId % 500).toInt())
            return PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun formatTime12h(h24: Int, min: Int): String {
            if (h24 !in 0..23) return "Off"
            val m = min.coerceIn(0, 59)
            val ampm = if (h24 >= 12) "PM" else "AM"
            val h12 = if (h24 % 12 == 0) 12 else h24 % 12
            return "${h12}:${"%02d".format(Locale.US, m)} $ampm"
        }

        fun clearActiveQuestionPrefs(context: Context) {
            context.applicationContext
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ACTIVE_Q_ID)
                .apply()
        }
    }

    private val appCtx = context.applicationContext

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try { db.enableWriteAheadLogging() } catch (_: Exception) {}
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS subjects (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE COLLATE NOCASE,
                schedule_hour INTEGER NOT NULL DEFAULT -1,
                schedule_minute INTEGER NOT NULL DEFAULT 0,
                schedule_enabled INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS questions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                subject_id INTEGER NOT NULL,
                source_doc TEXT NOT NULL DEFAULT '',
                question_text TEXT NOT NULL,
                answer_text TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'PENDING',
                review_count INTEGER NOT NULL DEFAULT 0,
                last_reviewed_at INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_exam_q_sub_status ON questions(subject_id, status)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun createOrGetSubject(rawName: String): ExamSubjectRecord? {
        val cleanName = rawName.trim().replace(Regex("\\s+"), " ").take(48)
        if (cleanName.isEmpty()) return null
        synchronized(dbLock) {
            val db = writableDatabase
            val existing = findSubjectByNameInternal(db, cleanName)
            if (existing != null) return existing
            val cv = ContentValues().apply {
                put("name", cleanName)
                put("created_at", System.currentTimeMillis())
            }
            val id = db.insert("subjects", null, cv)
            return if (id > 0L) findSubjectByIdInternal(db, id) else findSubjectByNameInternal(db, cleanName)
        }
    }

    fun saveImportedQaItems(
        subjectName: String,
        sourceDoc: String,
        qaPairs: List<HinataPdfTextExtractor.QaPair>
    ): Int {
        if (qaPairs.isEmpty()) return 0
        val subj = createOrGetSubject(subjectName) ?: return 0
        val now = System.currentTimeMillis()
        var inserted = 0
        synchronized(dbLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                for (pair in qaPairs) {
                    val q = pair.question.trim()
                    if (q.length < 6) continue
                    val dupCheck = db.rawQuery(
                        "SELECT id FROM questions WHERE subject_id = ? AND LOWER(question_text) = LOWER(?) LIMIT 1",
                        arrayOf(subj.id.toString(), q)
                    )
                    val exists = dupCheck.use { it.moveToFirst() }
                    if (exists) continue

                    val cv = ContentValues().apply {
                        put("subject_id", subj.id)
                        put("source_doc", sourceDoc.take(80))
                        put("question_text", q)
                        put("answer_text", pair.answer.trim())
                        put("status", STATUS_PENDING)
                        put("review_count", 0)
                        put("last_reviewed_at", 0L)
                        put("created_at", now)
                    }
                    if (db.insert("questions", null, cv) > 0L) inserted++
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return inserted
    }

    fun addManualQuestion(subjectName: String, question: String, answer: String): Boolean {
        return saveImportedQaItems(
            subjectName = subjectName,
            sourceDoc = "Quick Note",
            qaPairs = listOf(HinataPdfTextExtractor.QaPair(question, answer))
        ) > 0
    }

    fun setSubjectSchedule(
        subjectName: String,
        hour: Int,
        minute: Int,
        enabled: Boolean
    ): Pair<Boolean, String> {
        val subj = createOrGetSubject(subjectName) ?: return false to "Subject naam clear bolein Sir."
        val safeH = if (enabled) hour.coerceIn(0, 23) else subj.scheduleHour
        val safeM = if (enabled) minute.coerceIn(0, 59) else subj.scheduleMinute
        synchronized(dbLock) {
            val db = writableDatabase
            val cv = ContentValues().apply {
                put("schedule_hour", safeH)
                put("schedule_minute", safeM)
                put("schedule_enabled", if (enabled) 1 else 0)
            }
            db.update("subjects", cv, "id = ?", arrayOf(subj.id.toString()))
        }
        if (enabled && safeH in 0..23) {
            scheduleSubjectAlarm(appCtx, subj.id, subj.name, safeH, safeM)
            val tStr = formatTime12h(safeH, safeM)
            return true to "${subj.name} daily set to $tStr"
        } else {
            cancelSubjectAlarm(appCtx, subj.id, subj.name)
            return true to "${subj.name} daily schedule off."
        }
    }

    fun deleteSubject(subjectId: Long): Boolean {
        synchronized(dbLock) {
            cancelSubjectAlarm(appCtx, subjectId)
            val db = writableDatabase
            db.delete("questions", "subject_id = ?", arrayOf(subjectId.toString()))
            val rows = db.delete("subjects", "id = ?", arrayOf(subjectId.toString()))
            return rows > 0
        }
    }

    fun listSubjects(): List<ExamSubjectRecord> {
        synchronized(dbLock) {
            val db = readableDatabase
            val out = mutableListOf<ExamSubjectRecord>()
            val c = db.rawQuery("SELECT id FROM subjects ORDER BY id ASC", null)
            c.use {
                while (it.moveToNext()) {
                    findSubjectByIdInternal(db, it.getLong(0))?.let { rec -> out.add(rec) }
                }
            }
            return out
        }
    }

    fun findSubject(nameHint: String): ExamSubjectRecord? {
        val needle = nameHint.trim()
        if (needle.isEmpty()) return null
        val all = listSubjects()
        return all.firstOrNull { it.name.equals(needle, ignoreCase = true) }
            ?: all.firstOrNull { it.name.contains(needle, ignoreCase = true) || needle.contains(it.name, ignoreCase = true) }
    }

    fun clearActiveQuestion() {
        clearActiveQuestionPrefs(appCtx)
    }

    /**
     * Fetches a question for revision.
     * - When [advanceToNext] is false ("Quiz Me"): returns active LEARNING question without inflating reviewCount;
     *   only increments reviewCount when promoting a fresh PENDING card or switching to a new question.
     * - When [advanceToNext] is true ("Next / Revise"): advances to another unmastered question (if any)
     *   and increments reviewCount cleanly once per advance.
     */
    fun getNextQuestionForSubject(subjectNameHint: String = "", advanceToNext: Boolean = false): ExamQuestionRecord? {
        synchronized(dbLock) {
            val db = writableDatabase
            val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val targetSubj = if (subjectNameHint.isNotBlank()) {
                findSubject(subjectNameHint)
            } else {
                val activeId = prefs.getLong(KEY_ACTIVE_SUBJ_ID, -1L)
                (if (activeId > 0L) findSubjectByIdInternal(db, activeId) else null)
                    ?: listSubjects().firstOrNull { it.pendingCount + it.learningCount > 0 }
            } ?: return null

            val currentActiveId = prefs.getLong(KEY_ACTIVE_Q_ID, -1L)
            val q: ExamQuestionRecord? = if (advanceToNext && currentActiveId > 0L) {
                queryNextExcludingInternal(db, targetSubj.id, currentActiveId)
                    ?: queryQuestionByIdInternal(db, currentActiveId)?.takeIf {
                        it.subjectId == targetSubj.id && it.status != STATUS_MASTERED
                    }
                    ?: queryNextQuestionInternal(db, targetSubj.id, STATUS_LEARNING)
                    ?: queryNextQuestionInternal(db, targetSubj.id, STATUS_PENDING)
            } else {
                val activeSame = if (currentActiveId > 0L) {
                    queryQuestionByIdInternal(db, currentActiveId)?.takeIf {
                        it.subjectId == targetSubj.id && it.status != STATUS_MASTERED
                    }
                } else null
                activeSame
                    ?: queryNextQuestionInternal(db, targetSubj.id, STATUS_LEARNING)
                    ?: queryNextQuestionInternal(db, targetSubj.id, STATUS_PENDING)
            }
            if (q == null) return null

            val shouldIncrementRev = advanceToNext || q.status != STATUS_LEARNING || q.id != currentActiveId
            val nextRev = if (shouldIncrementRev) q.reviewCount + 1 else maxOf(1, q.reviewCount)

            if (shouldIncrementRev) {
                val cv = ContentValues().apply {
                    put("status", STATUS_LEARNING)
                    put("review_count", nextRev)
                    put("last_reviewed_at", System.currentTimeMillis())
                }
                db.update("questions", cv, "id = ?", arrayOf(q.id.toString()))
            }

            prefs.edit()
                .putLong(KEY_ACTIVE_SUBJ_ID, targetSubj.id)
                .putLong(KEY_ACTIVE_Q_ID, q.id)
                .apply()

            return q.copy(status = STATUS_LEARNING, reviewCount = nextRev)
        }
    }

    private fun queryNextExcludingInternal(db: SQLiteDatabase, subjectId: Long, excludeId: Long): ExamQuestionRecord? {
        val cAfter = db.rawQuery(
            "SELECT id FROM questions WHERE subject_id = ? AND status != ? AND id > ? ORDER BY id ASC LIMIT 1",
            arrayOf(subjectId.toString(), STATUS_MASTERED, excludeId.toString())
        )
        val afterId = cAfter.use { if (it.moveToFirst()) it.getLong(0) else -1L }
        if (afterId > 0L) return queryQuestionByIdInternal(db, afterId)

        val cWrap = db.rawQuery(
            "SELECT id FROM questions WHERE subject_id = ? AND status != ? AND id != ? ORDER BY id ASC LIMIT 1",
            arrayOf(subjectId.toString(), STATUS_MASTERED, excludeId.toString())
        )
        val wrapId = cWrap.use { if (it.moveToFirst()) it.getLong(0) else -1L }
        return if (wrapId > 0L) queryQuestionByIdInternal(db, wrapId) else null
    }

    fun getActiveQuestion(): ExamQuestionRecord? {
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val qId = prefs.getLong(KEY_ACTIVE_Q_ID, -1L)
        if (qId <= 0L) return null
        synchronized(dbLock) {
            return queryQuestionByIdInternal(readableDatabase, qId)
        }
    }

    /**
     * Marks ONLY the currently active LEARNING question as MASTERED when the user explicitly confirms
     * they have mastered it ("haan mujhe 100% yaad ho gaya, main khud likh sakta hoon").
     */
    fun confirmActiveQuestionMastered(): Triple<Boolean, ExamSubjectRecord?, ExamQuestionRecord?> {
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        var qId = prefs.getLong(KEY_ACTIVE_Q_ID, -1L)
        synchronized(dbLock) {
            val db = writableDatabase
            var activeQ = if (qId > 0L) queryQuestionByIdInternal(db, qId) else null
            if (activeQ == null || activeQ.status == STATUS_MASTERED) {
                // Check if any subject has a currently LEARNING question
                val c = db.rawQuery(
                    "SELECT id FROM questions WHERE status = ? ORDER BY last_reviewed_at DESC LIMIT 1",
                    arrayOf(STATUS_LEARNING)
                )
                val fallbackId = c.use { if (it.moveToFirst()) it.getLong(0) else -1L }
                if (fallbackId > 0L) {
                    qId = fallbackId
                    activeQ = queryQuestionByIdInternal(db, fallbackId)
                }
            }
            if (activeQ == null) return Triple(false, null, null)

            val cv = ContentValues().apply {
                put("status", STATUS_MASTERED)
                put("last_reviewed_at", System.currentTimeMillis())
            }
            db.update("questions", cv, "id = ?", arrayOf(activeQ.id.toString()))
            prefs.edit().remove(KEY_ACTIVE_Q_ID).putLong(KEY_ACTIVE_SUBJ_ID, activeQ.subjectId).apply()
            val updatedSubj = findSubjectByIdInternal(db, activeQ.subjectId)
            val nextQ = queryNextQuestionInternal(db, activeQ.subjectId, STATUS_LEARNING)
                ?: queryNextQuestionInternal(db, activeQ.subjectId, STATUS_PENDING)
            return Triple(true, updatedSubj, nextQ)
        }
    }

    fun getTodayMasteredCount(): Int {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val dayStart = cal.timeInMillis
        synchronized(dbLock) {
            val c = readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM questions WHERE status = ? AND last_reviewed_at >= ?",
                arrayOf(STATUS_MASTERED, dayStart.toString())
            )
            return c.use { if (it.moveToFirst()) it.getInt(0) else 0 }
        }
    }

    fun getOverallCounts(): Triple<Int, Int, Int> {
        synchronized(dbLock) {
            val c = readableDatabase.rawQuery(
                "SELECT COUNT(*), COALESCE(SUM(CASE WHEN status = 'MASTERED' THEN 1 ELSE 0 END), 0), COALESCE(SUM(CASE WHEN status != 'MASTERED' THEN 1 ELSE 0 END), 0) FROM questions",
                null
            )
            return c.use {
                if (it.moveToFirst()) {
                    Triple(it.getInt(0), it.getInt(1), it.getInt(2))
                } else Triple(0, 0, 0)
            }
        }
    }

    fun buildProgressSummary(subjectNameHint: String = ""): String {
        val all = listSubjects()
        if (all.isEmpty()) {
            return "Abhi Exam Coach mein koi subject PDF add nahi hua hai Boss. Settings -> Exam Coach 2027 mein subject add karke PDF import kar sakte hain."
        }
        if (subjectNameHint.isNotBlank()) {
            val s = findSubject(subjectNameHint)
            if (s != null) {
                val pct = if (s.totalCount > 0) (s.masteredCount * 100) / s.totalCount else 0
                val rem = s.pendingCount + s.learningCount
                val sched = if (s.scheduleEnabled) formatTime12h(s.scheduleHour, s.scheduleMinute) else "Not set"
                return "${s.name} Progress: ${s.masteredCount}/${s.totalCount} questions 100% mastered ($pct%), $rem bache hain. Daily schedule: $sched."
            }
        }
        val (tot, mast, rem) = getOverallCounts()
        val todayM = getTodayMasteredCount()
        val breakdown = all.take(4).joinToString(", ") { "${it.name} ${it.masteredCount}/${it.totalCount}" }
        return "Board Exam 2027 Progress: Total $mast/$tot mastered (aaj $todayM mastered), $rem revision ke liye pending. Subjects: $breakdown."
    }

    fun getDashboardJson(): String {
        val root = JSONObject()
        val arr = JSONArray()
        val subjects = listSubjects()
        val activeSubjId = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getLong(KEY_ACTIVE_SUBJ_ID, -1L)
        val activeQ = getActiveQuestion()
        for (s in subjects) {
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("scheduleHour", s.scheduleHour)
                put("scheduleMinute", s.scheduleMinute)
                put("scheduleEnabled", s.scheduleEnabled)
                put("scheduleText", if (s.scheduleEnabled) formatTime12h(s.scheduleHour, s.scheduleMinute) else "Off")
                put("totalCount", s.totalCount)
                put("pendingCount", s.pendingCount)
                put("learningCount", s.learningCount)
                put("masteredCount", s.masteredCount)
            })
        }
        val (tot, mast, rem) = getOverallCounts()
        root.put("ok", true)
        root.put("subjects", arr)
        root.put("totalCount", tot)
        root.put("masteredCount", mast)
        root.put("remainingCount", rem)
        root.put("todayMasteredCount", getTodayMasteredCount())
        root.put("activeSubjectId", activeSubjId)
        if (activeQ != null) {
            root.put("activeQuestion", JSONObject().apply {
                put("id", activeQ.id)
                put("subjectId", activeQ.subjectId)
                put("subjectName", activeQ.subjectName)
                put("sourceDoc", activeQ.sourceDoc)
                put("question", activeQ.question)
                put("answer", activeQ.answer)
                put("status", activeQ.status)
                put("reviewCount", activeQ.reviewCount)
            })
        }
        return root.toString()
    }

    private fun findSubjectByNameInternal(db: SQLiteDatabase, name: String): ExamSubjectRecord? {
        val c = db.rawQuery("SELECT id FROM subjects WHERE LOWER(name) = LOWER(?) LIMIT 1", arrayOf(name))
        val id = c.use { if (it.moveToFirst()) it.getLong(0) else -1L }
        return if (id > 0L) findSubjectByIdInternal(db, id) else null
    }

    private fun findSubjectByIdInternal(db: SQLiteDatabase, id: Long): ExamSubjectRecord? {
        val sc = db.rawQuery(
            "SELECT id, name, schedule_hour, schedule_minute, schedule_enabled FROM subjects WHERE id = ? LIMIT 1",
            arrayOf(id.toString())
        )
        return sc.use {
            if (!it.moveToFirst()) return@use null
            val sid = it.getLong(0)
            val sname = it.getString(1)
            val sh = it.getInt(2)
            val sm = it.getInt(3)
            val se = it.getInt(4) == 1
            val qc = db.rawQuery(
                "SELECT COUNT(*), COALESCE(SUM(CASE WHEN status='PENDING' THEN 1 ELSE 0 END), 0), COALESCE(SUM(CASE WHEN status='LEARNING' THEN 1 ELSE 0 END), 0), COALESCE(SUM(CASE WHEN status='MASTERED' THEN 1 ELSE 0 END), 0) FROM questions WHERE subject_id = ?",
                arrayOf(sid.toString())
            )
            var tot = 0
            var pend = 0
            var learn = 0
            var mast = 0
            qc.use { qcur ->
                if (qcur.moveToFirst()) {
                    tot = qcur.getInt(0)
                    pend = qcur.getInt(1)
                    learn = qcur.getInt(2)
                    mast = qcur.getInt(3)
                }
            }
            ExamSubjectRecord(sid, sname, sh, sm, se, tot, pend, learn, mast)
        }
    }

    private fun queryNextQuestionInternal(db: SQLiteDatabase, subjectId: Long, targetStatus: String): ExamQuestionRecord? {
        val sql = """
            SELECT q.id, q.subject_id, s.name, q.source_doc, q.question_text, q.answer_text, q.status, q.review_count
            FROM questions q
            JOIN subjects s ON s.id = q.subject_id
            WHERE q.subject_id = ? AND q.status = ?
            ORDER BY q.review_count ASC, q.id ASC
            LIMIT 1
        """.trimIndent()
        val c = db.rawQuery(sql, arrayOf(subjectId.toString(), targetStatus))
        return c.use {
            if (!it.moveToFirst()) null else ExamQuestionRecord(
                id = it.getLong(0),
                subjectId = it.getLong(1),
                subjectName = it.getString(2),
                sourceDoc = it.getString(3),
                question = it.getString(4),
                answer = it.getString(5),
                status = it.getString(6),
                reviewCount = it.getInt(7)
            )
        }
    }

    private fun queryQuestionByIdInternal(db: SQLiteDatabase, qId: Long): ExamQuestionRecord? {
        val sql = """
            SELECT q.id, q.subject_id, s.name, q.source_doc, q.question_text, q.answer_text, q.status, q.review_count
            FROM questions q
            JOIN subjects s ON s.id = q.subject_id
            WHERE q.id = ?
            LIMIT 1
        """.trimIndent()
        val c = db.rawQuery(sql, arrayOf(qId.toString()))
        return c.use {
            if (!it.moveToFirst()) null else ExamQuestionRecord(
                id = it.getLong(0),
                subjectId = it.getLong(1),
                subjectName = it.getString(2),
                sourceDoc = it.getString(3),
                question = it.getString(4),
                answer = it.getString(5),
                status = it.getString(6),
                reviewCount = it.getInt(7)
            )
        }
    }

    fun exportBackupJsonArray(): JSONArray {
        val arr = JSONArray()
        synchronized(dbLock) {
            val db = readableDatabase
            for (s in listSubjects()) {
                val qArr = JSONArray()
                val c = db.rawQuery(
                    "SELECT source_doc, question_text, answer_text, status, review_count, last_reviewed_at, created_at FROM questions WHERE subject_id = ? ORDER BY id ASC",
                    arrayOf(s.id.toString())
                )
                c.use {
                    while (it.moveToNext()) {
                        qArr.put(JSONObject().apply {
                            put("sourceDoc", it.getString(0))
                            put("question", it.getString(1))
                            put("answer", it.getString(2))
                            put("status", it.getString(3))
                            put("reviewCount", it.getInt(4))
                            put("lastReviewedAt", it.getLong(5))
                            put("createdAt", it.getLong(6))
                        })
                    }
                }
                arr.put(JSONObject().apply {
                    put("name", s.name)
                    put("scheduleHour", s.scheduleHour)
                    put("scheduleMinute", s.scheduleMinute)
                    put("scheduleEnabled", s.scheduleEnabled)
                    put("questions", qArr)
                })
            }
        }
        return arr
    }

    fun importBackupJsonArray(subjectsArr: JSONArray): Pair<Int, Int> {
        var restoredSubj = 0
        var restoredQ = 0
        synchronized(dbLock) {
            val db = writableDatabase
            for (i in 0 until subjectsArr.length()) {
                val sObj = subjectsArr.optJSONObject(i) ?: continue
                val name = sObj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val subj = createOrGetSubject(name) ?: continue
                restoredSubj++
                val sh = sObj.optInt("scheduleHour", -1)
                val sm = sObj.optInt("scheduleMinute", 0)
                val se = sObj.optBoolean("scheduleEnabled", false)
                if (sh in 0..23) {
                    setSubjectSchedule(subj.name, sh, sm, se)
                }
                val qArr = sObj.optJSONArray("questions") ?: JSONArray()
                db.beginTransaction()
                try {
                    for (qi in 0 until qArr.length()) {
                        val qObj = qArr.optJSONObject(qi) ?: continue
                        val qTxt = qObj.optString("question", "").trim()
                        if (qTxt.length < 6) continue
                        val exists = db.rawQuery(
                            "SELECT id FROM questions WHERE subject_id = ? AND LOWER(question_text) = LOWER(?) LIMIT 1",
                            arrayOf(subj.id.toString(), qTxt)
                        ).use { it.moveToFirst() }
                        if (exists) continue
                        val stRaw = qObj.optString("status", STATUS_PENDING).uppercase(Locale.US)
                        val safeSt = if (stRaw == STATUS_MASTERED || stRaw == STATUS_LEARNING) stRaw else STATUS_PENDING
                        val cv = ContentValues().apply {
                            put("subject_id", subj.id)
                            put("source_doc", qObj.optString("sourceDoc", "Backup").take(80))
                            put("question_text", qTxt)
                            put("answer_text", qObj.optString("answer", ""))
                            put("status", safeSt)
                            put("review_count", qObj.optInt("reviewCount", 0).coerceAtLeast(0))
                            put("last_reviewed_at", qObj.optLong("lastReviewedAt", 0L))
                            put("created_at", qObj.optLong("createdAt", System.currentTimeMillis()))
                        }
                        if (db.insert("questions", null, cv) > 0L) restoredQ++
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }
        return restoredSubj to restoredQ
    }
}
