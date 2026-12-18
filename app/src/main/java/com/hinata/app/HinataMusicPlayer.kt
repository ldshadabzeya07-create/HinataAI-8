package com.hinata.app

import android.content.ContentUris
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.os.Build

data class LocalSong(
    val id: Long,
    val title: String,
    val artist: String,
    val uri: Uri,
    val durationMs: Long
)

/**
 * Hinata v28.0 Local Music Sleep Player.
 * - Queries phone's local audio files via MediaStore (requires READ_MEDIA_AUDIO / READ_EXTERNAL_STORAGE)
 * - Auto-plays random song(s) if no song name is specified, or matches by title/artist
 * - Supports sleep timer (e.g. 10m, 15m, 1h) with smooth 5-second fade-out
 * - Stops & safely LOCKS screen (never wakes or unlocks!) when EITHER timer ends OR playlist finishes
 * - Never keeps screen forced ON while playing
 */
object HinataMusicPlayer {

    private val handler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var playlist: List<LocalSong> = emptyList()
    private var currentIndex: Int = 0
    private var isPlayingState: Boolean = false
    private var sleepDeadlineMs: Long = 0L
    private var appContext: Context? = null
    private var onAutoStopped: ((String) -> Unit)? = null

    private val sleepStopRunnable = Runnable {
        fadeOutAndStop(reason = "Sleep timer poora ho gaya — gaana band aur screen lock kar di.")
    }

    private fun queryLocalSongs(context: Context): List<LocalSong> {
        val out = mutableListOf<LocalSong>()
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} >= 15000"
        try {
            context.contentResolver.query(uri, projection, selection, null, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val title = c.getString(titleCol)?.trim().orEmpty().ifEmpty { "Unknown Song" }
                    val artist = c.getString(artistCol)?.trim().orEmpty()
                    val dur = c.getLong(durCol)
                    val songUri = ContentUris.withAppendedId(uri, id)
                    out.add(LocalSong(id, title, artist, songUri, dur))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun playLocalMusic(
        context: Context,
        query: String = "",
        sleepMinutes: Int = 0,
        onFinishedCallback: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        appContext = context.applicationContext
        onAutoStopped = onFinishedCallback

        val allSongs = queryLocalSongs(context.applicationContext)
        if (allSongs.isEmpty()) {
            return false to "Phone mein koi local song nahi mila ya Music permission allow karein."
        }

        val cleanQ = query.trim().lowercase()
        val chosen = if (cleanQ.length >= 2) {
            val matched = allSongs.filter {
                it.title.lowercase().contains(cleanQ) || it.artist.lowercase().contains(cleanQ)
            }
            if (matched.isNotEmpty()) {
                val rest = allSongs.filterNot { it in matched }.shuffled()
                matched + rest
            } else {
                allSongs.shuffled()
            }
        } else {
            allSongs.shuffled()
        }

        stopInternal(lockScreen = false)
        playlist = chosen
        currentIndex = 0
        isPlayingState = true

        handler.removeCallbacks(sleepStopRunnable)
        if (sleepMinutes > 0) {
            val ms = sleepMinutes.coerceIn(1, 240) * 60_000L
            sleepDeadlineMs = System.currentTimeMillis() + ms
            handler.postDelayed(sleepStopRunnable, ms)
        } else {
            sleepDeadlineMs = 0L
        }

        val started = startTrackAt(context.applicationContext, 0)
        if (!started) {
            stopInternal(lockScreen = false)
            return false to "Gaana play nahi ho saka — audio file check karein."
        }

        val firstTitle = playlist[0].title
        val timerText = if (sleepMinutes > 0) " ($sleepMinutes min sleep timer set)" else ""
        return true to "Chalu: $firstTitle$timerText"
    }

    private fun startTrackAt(context: Context, index: Int): Boolean {
        if (index >= playlist.size) {
            // Playlist finished BEFORE sleep timer -> stop immediately & lock screen (never stay ON!)
            fadeOutAndStop(reason = "Saare gaane khatam ho gaye — music band aur screen lock kar di.")
            return false
        }
        val song = playlist[index]
        return try {
            mediaPlayer?.release()
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(context, song.uri)
                setVolume(1.0f, 1.0f)
                setOnCompletionListener {
                    if (!isPlayingState) return@setOnCompletionListener
                    if (sleepDeadlineMs > 0L && System.currentTimeMillis() >= sleepDeadlineMs) {
                        fadeOutAndStop(reason = "Sleep timer poora ho gaya — gaana band aur screen lock kar di.")
                    } else {
                        currentIndex++
                        startTrackAt(context, currentIndex)
                    }
                }
                setOnErrorListener { _, _, _ ->
                    if (isPlayingState) {
                        currentIndex++
                        startTrackAt(context, currentIndex)
                    }
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
            true
        } catch (_: Exception) {
            false
        }
    }

    fun fadeOutAndStop(reason: String = "Music band kar diya.") {
        handler.removeCallbacks(sleepStopRunnable)
        val mp = mediaPlayer
        if (mp == null || !isPlayingState) {
            stopInternal(lockScreen = false)
            return
        }
        var step = 10
        val fadeRunnable = object : Runnable {
            override fun run() {
                if (step <= 0 || mediaPlayer !== mp) {
                    stopInternal(lockScreen = true)
                    onAutoStopped?.invoke(reason)
                    return
                }
                val vol = (step / 10f).coerceIn(0f, 1f)
                try { mp.setVolume(vol, vol) } catch (_: Exception) {}
                step--
                handler.postDelayed(this, 450L)
            }
        }
        handler.post(fadeRunnable)
    }

    fun stopMusic(): String {
        val wasPlaying = isPlayingState || mediaPlayer != null
        stopInternal(lockScreen = false)
        return if (wasPlaying) "Music band kar diya." else "Abhi koi local gaana nahi baj raha tha."
    }

    private fun stopInternal(lockScreen: Boolean) {
        handler.removeCallbacks(sleepStopRunnable)
        isPlayingState = false
        sleepDeadlineMs = 0L
        mediaPlayer?.let { mp ->
            try { mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
        mediaPlayer = null
        if (lockScreen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ONLY lock/turn off screen — NEVER wake or unlock!
            HinataAccessibilityService.lockScreenSafely()
        }
    }

    fun isPlaying(): Boolean = isPlayingState
}
