package com.hinata.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hinata v31.0 Universal Media Sleep Timer.
 * Works across YouTube, Spotify, Chrome websites, Instagram, JioSaavn, MX Player, or Local Music.
 * ONLY schedules when the user explicitly provides a duration (1..240 min).
 */
object HinataSleepTimer {

    private val handler = Handler(Looper.getMainLooper())
    private val timerGen = AtomicInteger(0)

    @Volatile
    private var deadlineMs: Long = 0L

    @Volatile
    private var activeRunnable: Runnable? = null

    @Volatile
    var closeMiniPlayerCallback: (() -> Unit)? = null

    fun setTimer(
        context: Context,
        minutes: Int,
        onExpired: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        if (minutes <= 0) {
            return false to "Sleep timer ke liye sahi time bolein (1 se 240 minute)."
        }
        val clamped = minutes.coerceIn(1, 240)
        val appCtx = context.applicationContext
        clearPending()

        val gen = timerGen.incrementAndGet()
        val delayMs = clamped * 60_000L
        deadlineMs = System.currentTimeMillis() + delayMs

        val runnable = Runnable {
            if (timerGen.get() != gen) return@Runnable
            deadlineMs = 0L
            activeRunnable = null
            executeSleepExpiry(appCtx, gen, onExpired)
        }
        activeRunnable = runnable
        handler.postDelayed(runnable, delayMs)

        val unitStr = if (clamped >= 60 && clamped % 60 == 0) {
            val hrs = clamped / 60
            "$hrs ${if (hrs == 1) "ghanta" else "ghante"}"
        } else {
            "$clamped minute"
        }
        return true to "Universal sleep timer set: $unitStr. Uske baad media pause karke screen lock kar dungi."
    }

    fun cancelTimer(): Pair<Boolean, String> {
        val wasActive = deadlineMs > 0L
        clearPending()
        return if (wasActive) {
            true to "Sleep timer cancel kar diya."
        } else {
            false to "Abhi koi sleep timer active nahi tha."
        }
    }

    fun getRemainingMinutes(): Int {
        val rem = deadlineMs - System.currentTimeMillis()
        if (rem <= 0L) return 0
        return ((rem + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
    }

    private fun clearPending() {
        timerGen.incrementAndGet()
        activeRunnable?.let { handler.removeCallbacks(it) }
        activeRunnable = null
        deadlineMs = 0L
    }

    private fun executeSleepExpiry(context: Context, gen: Int, onExpired: ((String) -> Unit)?) {
        if (HinataMusicPlayer.isPlaying()) {
            HinataMusicPlayer.fadeOutAndStop(
                reason = "Sleep timer poora hua.",
                lockScreen = false
            ) {
                if (timerGen.get() == gen) {
                    pauseExternalMediaAndLock(context, onExpired)
                }
            }
        } else {
            pauseExternalMediaAndLock(context, onExpired)
        }
    }

    private fun pauseExternalMediaAndLock(context: Context, onExpired: ((String) -> Unit)?) {
        // (a) Close mini player overlay if open
        try {
            closeMiniPlayerCallback?.invoke()
        } catch (_: Exception) {}

        // (b) Request transient AUDIOFOCUS_GAIN + dispatch KEYCODE_MEDIA_PAUSE & KEYCODE_MEDIA_STOP
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                var focusReq: AudioFocusRequest? = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .build()
                    focusReq = req
                    am.requestAudioFocus(req)
                } else {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                }

                val now = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_STOP, 0))

                val capturedFocusReq = focusReq
                handler.postDelayed({
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && capturedFocusReq != null) {
                            am.abandonAudioFocusRequest(capturedFocusReq)
                        } else {
                            @Suppress("DEPRECATION")
                            am.abandonAudioFocus(null)
                        }
                    } catch (_: Exception) {}
                }, 350L)
            }
        } catch (_: Exception) {}

        // Active Game Booyah Guard: Never interrupt or lock screen while user is in a game!
        if (HinataMusicPlayer.isActiveGameInForeground(context)) {
            onExpired?.invoke("Game-Safe guard: Media/music rok diya, par game active hone ke kaaran screen lock nahi ki!")
            return
        }

        // (c) Exit app/website cleanly via Home action
        HinataAccessibilityService.performHome()

        // (d) Lock screen ONLY (never wake or unlock, and double-check game guard!)
        handler.postDelayed({
            if (!HinataMusicPlayer.isActiveGameInForeground(context)) {
                val locked = HinataAccessibilityService.lockScreen(context)
                if (locked) {
                    onExpired?.invoke("Sleep timer poora ho gaya — media pause karke screen lock kar di.")
                } else {
                    if (!HinataAccessibilityService.isServiceBound()) {
                        HinataBlackBoxLogger.record(
                            context,
                            "SLEEP_TIMER",
                            "ACC_UNBOUND_LOCK",
                            "Universal sleep timer paused media, but Accessibility was unbound so screen could not lock"
                        )
                    }
                    onExpired?.invoke("Media pause kar diya — screen lock ke liye Hinata Accessibility ON rakhein.")
                }
            } else {
                onExpired?.invoke("Game-Safe guard: Match active hai — screen lock skip ki!")
            }
        }, 380L)
    }
}
