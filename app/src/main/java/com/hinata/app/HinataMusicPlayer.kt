package com.hinata.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class LocalSong(
    val id: Long,
    val title: String,
    val artist: String,
    val uri: Uri,
    val durationMs: Long
)

/**
 * Hinata v30.0 Local Music Sleep Player.
 * - Queries phone's local audio files via MediaStore on background thread (never blocks UI thread)
 * - Auto-plays random song(s) if no song name is specified, or matches by title/artist
 * - Supports sleep timer (e.g. 10m, 15m, 1h) with smooth fade-out
 * - Stops & safely LOCKS screen (never wakes or unlocks!) when EITHER timer ends OR playlist finishes
 * - Never keeps screen forced ON while playing
 */
object HinataMusicPlayer {

    private val handler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val playSessionGen = AtomicInteger(0)

    @Volatile
    private var mediaPlayer: MediaPlayer? = null
    @Volatile
    private var playlist: List<LocalSong> = emptyList()
    @Volatile
    private var currentIndex: Int = 0
    @Volatile
    private var isPlayingState: Boolean = false
    @Volatile
    private var sleepDeadlineMs: Long = 0L
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var onAutoStopped: ((String) -> Unit)? = null
    @Volatile
    private var activeFadeRunnable: Runnable? = null

    private val sleepStopRunnable = Runnable {
        fadeOutAndStop(reason = "Sleep timer poora ho gaya — gaana band aur screen lock kar di.")
    }

    fun hasAudioPermission(context: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun queryLocalSongs(context: Context): List<LocalSong> {
        val musicSelection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} >= 15000"
        val primary = runMediaQuery(context, musicSelection)
        if (primary.isNotEmpty()) return primary
        val fallbackSelection = "${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND ${MediaStore.Audio.Media.IS_ALARM} = 0 AND ${MediaStore.Audio.Media.IS_NOTIFICATION} = 0 AND ${MediaStore.Audio.Media.DURATION} >= 25000"
        return runMediaQuery(context, fallbackSelection)
    }

    private fun runMediaQuery(context: Context, selection: String): List<LocalSong> {
        val out = mutableListOf<LocalSong>()
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION
        )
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

    fun playLocalMusicAsync(
        context: Context,
        query: String = "",
        sleepMinutes: Int = 0,
        onStarted: (Boolean, String) -> Unit,
        onFinishedCallback: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val (ok, msg) = playLocalMusic(appCtx, query, sleepMinutes, onFinishedCallback)
            handler.post { onStarted(ok, msg) }
        }
    }

    fun playLocalMusic(
        context: Context,
        query: String = "",
        sleepMinutes: Int = 0,
        onFinishedCallback: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        appContext = appCtx

        if (!hasAudioPermission(appCtx)) {
            return false to "Local music chalane ke liye Audio/Music permission allow karein."
        }

        val allSongs = queryLocalSongs(appCtx)
        if (allSongs.isEmpty()) {
            return false to "Phone mein koi local song nahi mila — Music folder check karein."
        }

        val cleanQ = query.trim().lowercase()
        val chosen = if (cleanQ.length >= 2) {
            val matched = allSongs.filter {
                it.title.lowercase().contains(cleanQ) || it.artist.lowercase().contains(cleanQ)
            }
            if (matched.isNotEmpty()) {
                val matchedIds = matched.mapTo(HashSet()) { it.id }
                val rest = allSongs.filterNot { it.id in matchedIds }.shuffled()
                matched + rest
            } else {
                allSongs.shuffled()
            }
        } else {
            allSongs.shuffled()
        }

        stopInternal(lockScreen = false)
        onAutoStopped = onFinishedCallback
        playlist = chosen
        currentIndex = 0
        isPlayingState = true
        val gen = playSessionGen.get()

        val clampedMins = if (sleepMinutes > 0) sleepMinutes.coerceIn(1, 240) else 0
        if (clampedMins > 0) {
            val ms = clampedMins * 60_000L
            sleepDeadlineMs = System.currentTimeMillis() + ms
            handler.postDelayed(sleepStopRunnable, ms)
        } else {
            sleepDeadlineMs = 0L
        }

        val started = startTrackAt(appCtx, 0, gen, allowFinishLock = false)
        if (!started) {
            stopInternal(lockScreen = false)
            return false to "Gaana play nahi ho saka — audio file check karein."
        }

        val firstTitle = playlist.getOrNull(currentIndex)?.title ?: playlist[0].title
        val timerText = if (clampedMins > 0) " ($clampedMins min sleep timer set)" else ""
        return true to "Chalu: $firstTitle$timerText"
    }

    private fun startTrackAt(
        context: Context,
        startIndex: Int,
        gen: Int,
        allowFinishLock: Boolean = true
    ): Boolean {
        if (!isPlayingState || playSessionGen.get() != gen) return false
        var idx = startIndex
        var attempts = 0
        while (idx < playlist.size && attempts < 5) {
            if (!isPlayingState || playSessionGen.get() != gen) return false
            val curIdx = idx
            val song = playlist[curIdx]
            try {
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
                        if (!isPlayingState || playSessionGen.get() != gen) return@setOnCompletionListener
                        if (sleepDeadlineMs > 0L && System.currentTimeMillis() >= sleepDeadlineMs) {
                            fadeOutAndStop(reason = "Sleep timer poora ho gaya — gaana band aur screen lock kar di.")
                        } else {
                            currentIndex = curIdx + 1
                            bgExecutor.execute {
                                startTrackAt(context, currentIndex, gen, allowFinishLock = true)
                            }
                        }
                    }
                    setOnErrorListener { _, _, _ ->
                        if (isPlayingState && playSessionGen.get() == gen) {
                            currentIndex = curIdx + 1
                            bgExecutor.execute {
                                startTrackAt(context, currentIndex, gen, allowFinishLock = true)
                            }
                        }
                        true
                    }
                    prepare()
                    start()
                }
                if (playSessionGen.get() != gen) {
                    try { mp.stop() } catch (_: Exception) {}
                    try { mp.release() } catch (_: Exception) {}
                    return false
                }
                currentIndex = curIdx
                mediaPlayer = mp
                return true
            } catch (_: Exception) {
                idx++
                attempts++
            }
        }

        if (allowFinishLock && isPlayingState && playSessionGen.get() == gen) {
            // Playlist finished BEFORE sleep timer -> stop immediately & lock screen (never stay ON!)
            val cb = onAutoStopped
            stopInternal(lockScreen = true)
            val reason = "Saare gaane khatam ho gaye — music band aur screen lock kar di."
            handler.post { cb?.invoke(reason) }
        }
        return false
    }

    fun fadeOutAndStop(
        reason: String = "Music band kar diya.",
        lockScreen: Boolean = true,
        onFadeDone: (() -> Unit)? = null
    ) {
        handler.removeCallbacks(sleepStopRunnable)
        activeFadeRunnable?.let { handler.removeCallbacks(it) }
        activeFadeRunnable = null
        val mp = mediaPlayer
        if (mp == null || !isPlayingState) {
            stopInternal(lockScreen = false)
            onFadeDone?.invoke()
            return
        }
        val gen = playSessionGen.get()
        var step = 10
        val fadeRunnable = object : Runnable {
            override fun run() {
                if (playSessionGen.get() != gen || !isPlayingState) {
                    return
                }
                if (step <= 0 || mediaPlayer !== mp) {
                    val cb = onAutoStopped
                    stopInternal(lockScreen = lockScreen)
                    cb?.invoke(reason)
                    onFadeDone?.invoke()
                    return
                }
                val vol = (step / 10f).coerceIn(0f, 1f)
                try { mp.setVolume(vol, vol) } catch (_: Exception) {}
                step--
                handler.postDelayed(this, 350L)
            }
        }
        activeFadeRunnable = fadeRunnable
        handler.post(fadeRunnable)
    }

    fun stopMusic(): String {
        val wasPlaying = isPlayingState || mediaPlayer != null
        stopInternal(lockScreen = false)
        return if (wasPlaying) "Music band kar diya." else "Abhi koi local gaana nahi baj raha tha."
    }

    private fun stopInternal(lockScreen: Boolean) {
        playSessionGen.incrementAndGet()
        handler.removeCallbacks(sleepStopRunnable)
        activeFadeRunnable?.let { handler.removeCallbacks(it) }
        activeFadeRunnable = null
        isPlayingState = false
        sleepDeadlineMs = 0L
        onAutoStopped = null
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
