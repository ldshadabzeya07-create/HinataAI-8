package com.hinata.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 1-Tap JSON Backup & Restore for Hinata AI (SAF `Hinata_Backup.json`).
 * Exports & restores: Memories (HinataMemoryDb), Exam Coach 2027 subjects/questions/schedules/mastery,
 * Boss Habit patterns, and safe non-secret preferences.
 * STRICT PRIVACY: Never exports raw Gemini/ElevenLabs keys, Anti-Theft passphrases, or Creator passcodes.
 */
object BackupManager {

    private const val BACKUP_SCHEMA_VERSION = 1
    private const val HINATA_PREFS = "hinata_prefs"
    private const val HABIT_PREFS = "hinata_habit_brain"

    private val SAFE_STRING_PREFS = listOf("wake_word_name", "voice_mode", "hinata_mood")
    private val SAFE_FLOAT_PREFS = listOf("tts_pitch", "tts_rate")
    private val SAFE_BOOL_PREFS = listOf(
        "air_wave_wake_enabled",
        "yt_auto_skip_ad_enabled",
        "floating_bubble_enabled",
        "finance_brief_enabled",
        "warm_companion_mode"
    )
    private val SAFE_INT_PREFS = listOf(
        "finance_brief_hour",
        "finance_brief_minute",
        "default_morning_alarm_hour",
        "default_morning_alarm_minute"
    )

    fun buildFullBackupJson(context: Context): String {
        val appCtx = context.applicationContext
        val memDb = HinataMemoryDb(appCtx)
        val memRoot = try {
            JSONObject(memDb.exportBackupJson())
        } catch (_: Exception) {
            JSONObject()
        } finally {
            try { memDb.close() } catch (_: Exception) {}
        }

        val examDb = HinataExamCoachDb(appCtx)
        val examArr = try {
            examDb.exportBackupJsonArray()
        } catch (_: Exception) {
            JSONArray()
        } finally {
            try { examDb.close() } catch (_: Exception) {}
        }

        val prefs = appCtx.getSharedPreferences(HINATA_PREFS, Context.MODE_PRIVATE)
        val safePrefs = JSONObject()
        for (k in SAFE_STRING_PREFS) {
            if (prefs.contains(k)) safePrefs.put(k, prefs.getString(k, "") ?: "")
        }
        for (k in SAFE_FLOAT_PREFS) {
            if (prefs.contains(k)) safePrefs.put(k, prefs.getFloat(k, 1.0f).toDouble())
        }
        for (k in SAFE_BOOL_PREFS) {
            if (prefs.contains(k)) safePrefs.put(k, prefs.getBoolean(k, false))
        }
        for (k in SAFE_INT_PREFS) {
            if (prefs.contains(k)) safePrefs.put(k, prefs.getInt(k, 0))
        }

        val habitPrefs = appCtx.getSharedPreferences(HABIT_PREFS, Context.MODE_PRIVATE)
        val habitJson = JSONObject()
        for ((k, v) in habitPrefs.all) {
            when (v) {
                is String -> habitJson.put(k, v)
                is Int -> habitJson.put(k, v)
                is Long -> habitJson.put(k, v)
                is Boolean -> habitJson.put(k, v)
                is Float -> habitJson.put(k, v.toDouble())
            }
        }

        return JSONObject().apply {
            put("app", "Lucy")
            put("schemaVersion", BACKUP_SCHEMA_VERSION)
            put("appVersion", "60.0")
            put("exportedAt", System.currentTimeMillis())
            put("memories", memRoot.optJSONArray("memories") ?: JSONArray())
            put("examCoach", examArr)
            put("habitBrain", habitJson)
            put("preferences", safePrefs)
        }.toString(2)
    }

    fun restoreFromBackupJson(context: Context, rawJson: String): JSONObject {
        val appCtx = context.applicationContext
        return try {
            val root = JSONObject(rawJson.trim())
            val hasValidSection = root.has("memories") || root.has("examCoach") || root.has("preferences") || root.has("habitBrain")
            if (!hasValidSection) {
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "Valid Lucy / Hinata backup sections nahi mile.")
                }
            }

            var memCount = 0
            val memArr = root.optJSONArray("memories")
            if (memArr != null && memArr.length() > 0) {
                val memDb = HinataMemoryDb(appCtx)
                try {
                    val memPayload = JSONObject().put("memories", memArr).toString()
                    val res = memDb.importBackupJson(memPayload)
                    memCount = res.optInt("imported", 0)
                } finally {
                    try { memDb.close() } catch (_: Exception) {}
                }
            }

            var subjRestored = 0
            var qRestored = 0
            val examArr = root.optJSONArray("examCoach")
            if (examArr != null && examArr.length() > 0) {
                val examDb = HinataExamCoachDb(appCtx)
                try {
                    val pair = examDb.importBackupJsonArray(examArr)
                    subjRestored = pair.first
                    qRestored = pair.second
                } finally {
                    try { examDb.close() } catch (_: Exception) {}
                }
                HinataExamCoachDb.restoreAllSchedules(appCtx)
            }

            val prefsObj = root.optJSONObject("preferences")
            if (prefsObj != null) {
                val ed = appCtx.getSharedPreferences(HINATA_PREFS, Context.MODE_PRIVATE).edit()
                for (k in SAFE_STRING_PREFS) {
                    if (prefsObj.has(k)) ed.putString(k, prefsObj.optString(k, ""))
                }
                for (k in SAFE_FLOAT_PREFS) {
                    if (prefsObj.has(k)) ed.putFloat(k, prefsObj.optDouble(k, 1.0).toFloat())
                }
                for (k in SAFE_BOOL_PREFS) {
                    if (prefsObj.has(k)) ed.putBoolean(k, prefsObj.optBoolean(k, false))
                }
                for (k in SAFE_INT_PREFS) {
                    if (prefsObj.has(k)) ed.putInt(k, prefsObj.optInt(k, 0))
                }
                ed.apply()
            }

            val habitObj = root.optJSONObject("habitBrain")
            if (habitObj != null) {
                val ed = appCtx.getSharedPreferences(HABIT_PREFS, Context.MODE_PRIVATE).edit()
                val keys = habitObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    when (val v = habitObj.opt(k)) {
                        is String -> ed.putString(k, v)
                        is Int -> ed.putInt(k, v)
                        is Long -> ed.putLong(k, v)
                        is Boolean -> ed.putBoolean(k, v)
                        is Double -> ed.putFloat(k, v.toFloat())
                    }
                }
                ed.apply()
            }

            JSONObject().apply {
                put("ok", true)
                put("memoriesImported", memCount)
                put("subjectsRestored", subjRestored)
                put("questionsRestored", qRestored)
            }
        } catch (ex: Exception) {
            JSONObject().apply {
                put("ok", false)
                put("error", ex.message ?: "Backup JSON corrupt ya invalid hai.")
            }
        }
    }
}
