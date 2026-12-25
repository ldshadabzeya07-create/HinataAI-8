package com.hinata.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Fires ONLY when the user explicitly scheduled a daily subject revision time in Exam Coach 2027.
 * Obeys Free Fire Booyah Guard (never pops over active games).
 */
class ExamCoachReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_EXAM_SUBJECT_REMINDER = "com.hinata.app.ACTION_EXAM_SUBJECT_REMINDER"
        const val EXTRA_START_EXAM_SUBJECT = "extra_start_exam_subject"
        private const val CHANNEL_ID = "hinata_exam_coach_channel"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            HinataExamCoachDb.restoreAllSchedules(appCtx)
            return
        }
        if (intent?.action != ACTION_EXAM_SUBJECT_REMINDER) return

        val subjectId = intent.getLongExtra("subject_id", -1L)
        val subjectName = intent.getStringExtra("subject_name")?.trim().orEmpty().ifEmpty { "Revision" }

        // Always reschedule next day if still enabled
        val db = HinataExamCoachDb(appCtx)
        val subj = try {
            db.findSubject(subjectName)
        } finally {
            try { db.close() } catch (_: Exception) {}
        }
        if (subj != null && subj.scheduleEnabled && subj.scheduleHour in 0..23) {
            HinataExamCoachDb.scheduleSubjectAlarm(appCtx, subj.id, subj.name, subj.scheduleHour, subj.scheduleMinute)
        } else {
            return
        }

        // Respect Free Fire Booyah Guard (silent delay if gaming)
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        if (CommandParser.isGamePackage(fgPkg)) {
            return
        }

        val remCount = (subj.pendingCount + subj.learningCount)
        val contentTxt = if (remCount > 0) {
            "$remCount questions ready for revision • Mastered: ${subj.masteredCount}/${subj.totalCount}"
        } else {
            "Aaj ka ${subj.name} revision time ho gaya Sir!"
        }

        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Exam Coach Daily Revision", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Opt-in daily study revision alerts for Board Exam 2027"
            }
            nm.createNotificationChannel(ch)
        }

        val openIntent = Intent(appCtx, MainActivity::class.java).apply {
            putExtra(EXTRA_START_EXAM_SUBJECT, subj.name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            appCtx,
            9500 + ((subjectId % 400).toInt().coerceAtLeast(0)),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val nb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appCtx, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(appCtx)
        }
        val notif = nb
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setContentTitle("📚 Exam Coach: ${subj.name} Time!")
            .setContentText(contentTxt)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(9600 + ((subjectId % 200).toInt().coerceAtLeast(0)), notif)
        } catch (_: Exception) {}
    }
}
