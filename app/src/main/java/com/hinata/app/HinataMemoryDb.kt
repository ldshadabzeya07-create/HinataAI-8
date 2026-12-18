package com.hinata.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class MemoryEntry(
    val id: Long,
    val category: String,
    val content: String,
    val createdAt: Long
)

class HinataMemoryDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "hinata_memory.db"
        private const val DB_VERSION = 1
        private const val TABLE = "memories"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "category TEXT NOT NULL, " +
                "content TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun remember(category: String, content: String): Long {
        val clean = content.trim()
        if (clean.isEmpty()) return -1L
        return try {
            val db = writableDatabase
            val cv = ContentValues().apply {
                put("category", category.trim().ifEmpty { "general" })
                put("content", clean)
                put("created_at", System.currentTimeMillis())
            }
            db.insert(TABLE, null, cv)
        } catch (_: Exception) {
            -1L
        }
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

    fun formatMemorySummary(limit: Int = 5): String {
        val items = getRecentMemories(limit)
        if (items.isEmpty()) return ""
        return items.joinToString(" | ") { it.content }
    }
}
