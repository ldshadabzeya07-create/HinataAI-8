package com.hinata.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Android 14-17+ compliant Media Playback Foreground Service (`mediaPlayback`).
 * Keeps Hinata's local music playback alive in the background without triggering
 * OEM/OS background audio kills or `dataSync` 6-hour foreground limits, and stops cleanly when music ends.
 */
class HinataAudioService : Service() {

    companion object {
        private const val TAG = "HinataAudioService"
        private const val CHANNEL_ID = "hinata_audio_playback"
        private const val NOTIF_ID = 1042

        const val ACTION_START = "com.hinata.app.ACTION_AUDIO_START"
        const val ACTION_STOP = "com.hinata.app.ACTION_AUDIO_STOP"
        const val EXTRA_TITLE = "extra_audio_title"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun startOrUpdate(context: Context, title: String) {
            try {
                val appCtx = context.applicationContext
                val i = Intent(appCtx, HinataAudioService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_TITLE, title)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(i)
                } else {
                    appCtx.startService(i)
                }
            } catch (ex: Exception) {
                Log.w(TAG, "Unable to promote mediaPlayback FGS: ${ex.message}")
            }
        }

        fun stop(context: Context?) {
            val appCtx = context?.applicationContext ?: return
            if (!isRunning) return
            try {
                appCtx.stopService(Intent(appCtx, HinataAudioService::class.java))
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            HinataMusicPlayer.stopMusic()
            stopSelfSafely()
            return START_NOT_STICKY
        }
        val songTitle = intent?.getStringExtra(EXTRA_TITLE)?.trim().orEmpty().ifEmpty { "Local Music" }
        promoteForeground(songTitle)
        return START_NOT_STICKY
    }

    private fun promoteForeground(title: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Hinata Music Playback", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }

        val stopIntent = Intent(this, HinataAudioService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 42, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 43, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = builder
            .setSmallIcon(R.drawable.hinata_app_icon)
            .setContentTitle("Playing: $title")
            .setContentText("Hinata Local Music")
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Stop", stopPi).build())
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        isRunning = true
    }

    private fun stopSelfSafely() {
        isRunning = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
