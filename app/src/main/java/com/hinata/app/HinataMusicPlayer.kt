package com.hinata.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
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

    private const val TAG = "HinataMusicPlayer"
    private val handler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val playSessionGen = AtomicInteger(0)

    @Volatile
    private var mediaPlayer: MediaPlayer? = null
    @Volatile
    private var audioFocusReq: AudioFocusRequest? = null
    @Volatile
    private var hasAudioFocus: Boolean = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        val mp = mediaPlayer ?: return@OnAudioFocusChangeListener
        try {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    handler.post { stopInternal(lockScreen = false) }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (mp.isPlaying) mp.pause()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    mp.setVolume(0.25f, 0.25f)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    mp.setVolume(1.0f, 1.0f)
                    if (isPlayingState && !mp.isPlaying) mp.start()
                }
            }
        } catch (_: Exception) {}
    }

    private fun requestMusicAudioFocus(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
            val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusChangeListener, handler)
                    .build()
                audioFocusReq = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
            if (res == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                Log.w(TAG, "AUDIOFOCUS_REQUEST_FAILED while starting local music playback")
                hasAudioFocus = false
                false
            } else {
                hasAudioFocus = true
                true
            }
        } catch (ex: Exception) {
            Log.w(TAG, "AudioFocus request exception: ${ex.message}")
            false
        }
    }

    private fun abandonMusicAudioFocus(context: Context?) {
        if (!hasAudioFocus && audioFocusReq == null) return
        val ctx = context ?: appContext ?: return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val req = audioFocusReq
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
                am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        } catch (_: Exception) {}
        audioFocusReq = null
        hasAudioFocus = false
    }
    @Volatile
    private var playlist: List<LocalSong> = emptyList()
    @Volatile
    private var cachedSongs: List<LocalSong> = emptyList()
    @Volatile
    private var lastPlayedSongId: Long = -1L
    @Volatile
    private var currentIndex: Int = 0
    @Volatile
    private var isPlayingState: Boolean = false
    @Volatile
    private var sleepDeadlineMs: Long = 0L
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var shouldLockScreenOnEnd: Boolean = false
    @Volatile
    private var onAutoStopped: ((String) -> Unit)? = null
    @Volatile
    private var activeFadeRunnable: Runnable? = null

    private val sleepStopRunnable = Runnable {
        handlePlaybackEnded(isTimerExpiry = true)
    }

    private val AUDIO_EXT_RX = Regex("\\.(mp3|m4a|wav|aac|flac|ogg|opus|wma|3gp)$", RegexOption.IGNORE_CASE)
    private val BITRATE_PAREN_RX = Regex("\\(\\s*(?:\\d{2,4}\\s*k(?:bps)?|mp3|aac|flac|hq|hd)\\s*\\)", RegexOption.IGNORE_CASE)
    private val BITRATE_BRACKET_RX = Regex("\\[\\s*(?:\\d{2,4}\\s*k(?:bps)?|mp3|aac|flac|hq|hd)\\s*\\]", RegexOption.IGNORE_CASE)
    private val BITRATE_BARE_RX = Regex("\\b\\d{2,4}\\s*kbps\\b", RegexOption.IGNORE_CASE)
    private val UNDERSCORE_RX = Regex("_+")
    private val MULTISPACE_RX = Regex("\\s{2,}")

    fun cleanDisplayTitle(raw: String): String {
        val cleaned = raw
            .replace(AUDIO_EXT_RX, "")
            .replace(BITRATE_PAREN_RX, " ")
            .replace(BITRATE_BRACKET_RX, " ")
            .replace(BITRATE_BARE_RX, " ")
            .replace(UNDERSCORE_RX, " ")
            .replace(MULTISPACE_RX, " ")
            .trim(' ', '-', '_', '.')
        return cleaned.ifEmpty { raw.trim().ifEmpty { "Unknown Song" } }
    }

    fun applySleepTimerToCurrentPlayback(
        minutes: Int,
        lockScreenOnEnd: Boolean = false,
        onFinishedCallback: ((String) -> Unit)? = null
    ): Boolean {
        if (!isPlayingState || minutes <= 0) return false
        val clampedMins = minutes.coerceIn(1, 240)
        handler.removeCallbacks(sleepStopRunnable)
        shouldLockScreenOnEnd = lockScreenOnEnd
        if (onFinishedCallback != null) {
            onAutoStopped = onFinishedCallback
        }
        val ms = clampedMins * 60_000L
        sleepDeadlineMs = System.currentTimeMillis() + ms
        handler.postDelayed(sleepStopRunnable, ms)
        return true
    }

    fun isActiveGameInForeground(context: Context? = appContext): Boolean {
        val svc = HinataAccessibilityService.instance
        val rootPkg = try { svc?.rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
        val fgPkg = HinataAccessibilityService.getCurrentForegroundPackage()
        for (pkg in listOf(rootPkg, fgPkg)) {
            if (pkg.isBlank()) continue
            if (CommandParser.isGamePackage(pkg)) return true
            if (context != null) {
                try {
                    val ai = context.packageManager.getApplicationInfo(pkg, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && ai.category == ApplicationInfo.CATEGORY_GAME) {
                        return true
                    }
                    @Suppress("DEPRECATION")
                    if ((ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0) {
                        return true
                    }
                } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun handlePlaybackEnded(isTimerExpiry: Boolean) {
        val gameActive = isActiveGameInForeground(appContext)
        val allowLock = shouldLockScreenOnEnd && !gameActive
        val reason = when {
            shouldLockScreenOnEnd && gameActive ->
                "Game-Safe guard: Gaana band kar diya — game active hai isliye screen lock nahi ki!"
            allowLock ->
                if (isTimerExpiry) "Sleep timer poora ho gaya — gaana band aur screen lock kar di."
                else "Saare gaane khatam ho gaye — music band aur screen lock kar di."
            else ->
                if (isTimerExpiry) "Music timer poora ho gaya — gaana band kar diya."
                else "Saare gaane khatam ho gaye — music band kar diya."
        }
        fadeOutAndStop(reason = reason, lockScreen = allowLock)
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
        lockScreenOnEnd: Boolean = false,
        onStarted: (Boolean, String) -> Unit,
        onFinishedCallback: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val (ok, msg) = playLocalMusic(appCtx, query, sleepMinutes, lockScreenOnEnd, onFinishedCallback)
            handler.post { onStarted(ok, msg) }
        }
    }

    fun playLocalMusic(
        context: Context,
        query: String = "",
        sleepMinutes: Int = 0,
        lockScreenOnEnd: Boolean = false,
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
        cachedSongs = allSongs

        val cleanQ = cleanDisplayTitle(query).lowercase()
        val chosen = if (cleanQ.length >= 2) {
            val matched = allSongs.filter {
                it.title.lowercase().contains(cleanQ) ||
                    cleanDisplayTitle(it.title).lowercase().contains(cleanQ) ||
                    it.artist.lowercase().contains(cleanQ)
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
        shouldLockScreenOnEnd = lockScreenOnEnd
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
            return false to if (!hasAudioFocus) {
                "Abhi koi call ya dusri audio active hai — AudioFocus nahi mila, thodi der baad bolein."
            } else {
                "Gaana play nahi ho saka — audio file check karein."
            }
        }

        val rawFirstTitle = playlist.getOrNull(currentIndex)?.title ?: playlist[0].title
        val firstTitle = cleanDisplayTitle(rawFirstTitle)
        HinataAudioService.startOrUpdate(appCtx, firstTitle)
        val timerText = if (clampedMins > 0) {
            if (lockScreenOnEnd) " ($clampedMins min sleep lock timer)" else " ($clampedMins min timer)"
        } else ""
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
                            handlePlaybackEnded(isTimerExpiry = true)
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
                    if (!requestMusicAudioFocus(context)) {
                        try { release() } catch (_: Exception) {}
                        return false
                    }
                    start()
                }
                if (playSessionGen.get() != gen) {
                    try { mp.stop() } catch (_: Exception) {}
                    try { mp.release() } catch (_: Exception) {}
                    return false
                }
                currentIndex = curIdx
                lastPlayedSongId = song.id
                mediaPlayer = mp
                return true
            } catch (_: Exception) {
                idx++
                attempts++
            }
        }

        if (allowFinishLock && isPlayingState && playSessionGen.get() == gen) {
            val gameActive = isActiveGameInForeground(appContext)
            val allowLock = shouldLockScreenOnEnd && !gameActive
            val cb = onAutoStopped
            stopInternal(lockScreen = allowLock)
            val reason = when {
                shouldLockScreenOnEnd && gameActive ->
                    "Game-Safe guard: Saare gaane khatam — match active hai isliye screen lock nahi ki!"
                allowLock ->
                    "Saare gaane khatam ho gaye — music band aur screen lock kar di."
                else ->
                    "Saare gaane khatam ho gaye — music band kar diya."
            }
            handler.post { cb?.invoke(reason) }
        }
        return false
    }

    fun fadeOutAndStop(
        reason: String = "Music band kar diya.",
        lockScreen: Boolean = false,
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

    fun nextTrackAsync(
        context: Context,
        onResult: (Boolean, String) -> Unit
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val (ok, msg) = nextTrack(appCtx)
            handler.post { onResult(ok, msg) }
        }
    }

    fun previousTrackAsync(
        context: Context,
        onResult: (Boolean, String) -> Unit
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val (ok, msg) = previousTrack(appCtx)
            handler.post { onResult(ok, msg) }
        }
    }

    fun nextTrack(context: Context): Pair<Boolean, String> = switchRelativeTrack(context, delta = 1)

    fun previousTrack(context: Context): Pair<Boolean, String> = switchRelativeTrack(context, delta = -1)

    private fun switchRelativeTrack(context: Context, delta: Int): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (!hasAudioPermission(appCtx)) {
            return false to "Local music chalane ke liye Audio/Music permission allow karein."
        }

        val pool = when {
            playlist.size > 1 -> playlist
            else -> {
                val songs = cachedSongs.ifEmpty { queryLocalSongs(appCtx) }.also {
                    if (it.isNotEmpty()) cachedSongs = it
                }
                if (songs.isEmpty()) {
                    return false to "Phone mein koi local song nahi mila — Music folder check karein."
                }
                songs.shuffled()
            }
        }

        val prevId = playlist.getOrNull(currentIndex)?.id ?: lastPlayedSongId
        var targetIndex = if (playlist.size > 1) {
            (currentIndex + delta + pool.size) % pool.size
        } else {
            0
        }
        if (pool.size > 1 && pool[targetIndex].id == prevId) {
            targetIndex = (targetIndex + (if (delta >= 0) 1 else -1) + pool.size) % pool.size
        }

        // Preserve any active sleep timer/lock state across track skips
        val gen = playSessionGen.incrementAndGet()
        activeFadeRunnable?.let { handler.removeCallbacks(it) }
        activeFadeRunnable = null
        mediaPlayer?.let { mp ->
            try { mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
        mediaPlayer = null
        abandonMusicAudioFocus(appContext)
        HinataAudioService.stop(appContext)

        playlist = pool
        currentIndex = targetIndex
        isPlayingState = true

        val started = startTrackAt(appCtx, targetIndex, gen, allowFinishLock = false)
        if (!started) {
            stopInternal(lockScreen = false)
            return false to "Agla gaana play nahi ho saka — audio file check karein."
        }

        val rawActiveTitle = playlist.getOrNull(currentIndex)?.title ?: pool[targetIndex].title
        val activeTitle = cleanDisplayTitle(rawActiveTitle)
        HinataAudioService.startOrUpdate(appCtx, activeTitle)
        val dirLabel = if (delta >= 0) "Agla gaana chalu" else "Pichhla gaana chalu"
        return if (pool.size == 1) {
            true to "Phone mein sirf 1 local song hai: $activeTitle"
        } else {
            true to "$dirLabel: $activeTitle"
        }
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
        val wasLockAllowed = lockScreen && !isActiveGameInForeground(appContext)
        shouldLockScreenOnEnd = false
        sleepDeadlineMs = 0L
        onAutoStopped = null
        mediaPlayer?.let { mp ->
            try { mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
        mediaPlayer = null
        abandonMusicAudioFocus(appContext)
        HinataAudioService.stop(appContext)
        if (wasLockAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ONLY lock/turn off screen when explicitly requested & NEVER mid-game!
            HinataAccessibilityService.lockScreen(appContext)
        }
    }

    fun isPlaying(): Boolean = isPlayingState
}
