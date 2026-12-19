package com.hinata.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicInteger

object HinataTaskNotifier {

    private const val CHANNEL_ID = "hinata_task_done_channel"
    private const val CHANNEL_NAME = "Hinata Task Completed"
    const val EXTRA_TASK_COMMAND = "extra_task_command"
    const val EXTRA_TASK_RESULT = "extra_task_result"
    const val EXTRA_OPEN_FINANCE_BRIEF = "extra_open_finance_brief"

    private val notifIdGen = AtomicInteger(4000)
    private val activeHinataActivities = AtomicInteger(0)

    @Volatile
    var isMainForeground: Boolean = false

    @Volatile
    var isCameraVisionForeground: Boolean = false

    fun onActivityResumed(activityName: String) {
        when (activityName) {
            "MainActivity" -> isMainForeground = true
            "HinataCameraVisionActivity" -> isCameraVisionForeground = true
        }
        activeHinataActivities.incrementAndGet()
    }

    fun onActivityPaused(activityName: String) {
        when (activityName) {
            "MainActivity" -> isMainForeground = false
            "HinataCameraVisionActivity" -> isCameraVisionForeground = false
        }
        activeHinataActivities.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
    }

    fun isAnyHinataScreenActive(): Boolean {
        return MainActivity.isAppInForeground ||
            isMainForeground ||
            isCameraVisionForeground ||
            activeHinataActivities.get() > 0
    }

    fun notifyTaskCompleted(context: Context, commandText: String, resultText: String) {
        // Smart Foreground Suppression: NEVER notify while user is inside MainActivity or HinataCameraVisionActivity!
        if (isAnyHinataScreenActive()) return

        val cmd = commandText.trim().ifEmpty { "Voice Command" }
        val res = resultText.trim().ifEmpty { "Kaam poora ho gaya." }
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Shows completed Hinata commands when you are outside Hinata app."
                }
                nm.createNotificationChannel(ch)
            }

            val id = notifIdGen.incrementAndGet()
            val openIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(EXTRA_TASK_COMMAND, cmd)
                putExtra(EXTRA_TASK_RESULT, res)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = PendingIntent.getActivity(context, id, openIntent, flags)

            val summaryLine = "$cmd → $res"
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle("✅ Sir, yeh kaam ho gaya!")
                .setContentText(summaryLine)
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText("Aapne bola: $cmd\nResult: $res\n(Tap karke poori detail dekhein)")
                )
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()

            nm.notify(id, notif)
        } catch (_: Exception) {}
    }
}
