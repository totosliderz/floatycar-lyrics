package com.autolyrics.media

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.autolyrics.lyrics.LrcLibClient
import com.autolyrics.lyrics.LrcParser
import com.autolyrics.lyrics.LyricsCache
import com.autolyrics.lyrics.LyricsOvhClient
import com.autolyrics.lyrics.MetadataCleaner
import com.autolyrics.lyrics.SyncLrcClient
import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import com.autolyrics.model.TrackInfo
import com.autolyrics.util.AlbumColorExtractor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MediaTracker private constructor(context: Context) {

    private val appContext: Context = context.applicationContext

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val prefs: SharedPreferences =
        context.getSharedPreferences("auto_lyrics_prefs", Context.MODE_PRIVATE)
    private val lyricsCache = LyricsCache(context)

    /** Sync offset per song ("title|artist" -> ms): the delay usually depends on the song. */
    private val offsetPrefs: SharedPreferences =
        context.getSharedPreferences("lyrics_offsets", Context.MODE_PRIVATE)
    private val connectivity =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _state = MutableStateFlow(LyricsState())
    val state: StateFlow<LyricsState> = _state.asStateFlow()

    private var activeController: MediaController? = null
    private var lastPositionMs: Long = 0
    private var lastPositionUpdateTime: Long = 0
    private var playbackSpeed: Float = 1.0f
    private var fetchJob: Job? = null
    private var prefetchJob: Job? = null
    private var artJob: Job? = null
    private var pendingTrack: TrackInfo? = null
    private var pendingArt: Bitmap? = null
    private var lyricsOffsetMs: Long = 0L

    init {
        // Older versions kept one global offset (and a separate Android Auto one): no longer used.
        prefs.edit().remove("lyrics_offset_ms").remove("aa_offset_ms")
            .remove("translation_enabled").apply()

        // When the connection comes back (e.g. after a tunnel), retry a search that failed.
        try {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    handler.post {
                        val st = _state.value
                        val track = st.track
                        if (track != null && st.status == LyricsStatus.ERROR) {
                            _state.value = st.copy(status = LyricsStatus.LOADING)
                            fetchLyrics(track)
                        }
                    }
                }
            })
        } catch (_: Exception) { }
    }

    private fun isOnline(): Boolean = try {
        connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Exception) {
        true // unknown: try anyway
    }

    private fun offsetKey(track: TrackInfo) =
        "${track.title.lowercase().trim()}|${track.artist.lowercase().trim()}"

    private fun loadOffset(track: TrackInfo): Long = offsetPrefs.getLong(offsetKey(track), 0L)

    private val positionChecker = object : Runnable {
        override fun run() {
            updateCurrentPosition()
            if (_state.value.isPlaying) {
                handler.postDelayed(this, 150)
            }
        }
    }

    private val trackChangeRunnable = Runnable {
        val track = pendingTrack ?: return@Runnable
        val art = pendingArt
        val current = _state.value.track
        if (track.title == current?.title && track.artist == current.artist) return@Runnable

        lyricsOffsetMs = loadOffset(track)
        _state.value = _state.value.copy(
            track = track,
            offsetMs = lyricsOffsetMs,
            lines = emptyList(),
            currentIndex = -1,
            currentWordIndex = -1,
            status = LyricsStatus.LOADING,
            source = "",
            albumArt = art,
            albumColors = null
        )
        fetchLyrics(track)
        extractAlbumColors(art)
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            handleMetadataChanged(metadata)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            handlePlaybackStateChanged(state)
        }

        override fun onSessionDestroyed() {
            // The music app may replace its session (e.g. when Android Auto connects): look for
            // the new one right away instead of staying on "no media".
            onMediaSessionChanged(null)
            handler.post { MediaListenerService.refresh(appContext) }
        }
    }

    /** Moves the lyrics of the current song earlier (negative) or later; saved for this song. */
    fun adjustOffset(deltaMs: Long) = setOffset(lyricsOffsetMs + deltaMs)

    fun resetOffset() = setOffset(0L)

    fun resumePlayback() {
        activeController?.transportControls?.play()
    }

    /** Package of the app that owns the current media session (e.g. com.spotify.music). */
    val activePackageName: String?
        get() = activeController?.packageName

    fun playPause() {
        val controller = activeController ?: return
        val pbState = controller.playbackState?.state
        if (pbState == PlaybackState.STATE_PLAYING) {
            controller.transportControls.pause()
        } else {
            controller.transportControls.play()
        }
    }

    fun skipToNext() {
        activeController?.transportControls?.skipToNext()
    }

    fun skipToPrevious() {
        activeController?.transportControls?.skipToPrevious()
    }

    fun play() {
        activeController?.transportControls?.play()
    }

    fun pause() {
        activeController?.transportControls?.pause()
    }

    fun stop() {
        activeController?.transportControls?.stop()
    }

    /** Seeks the music app to [positionMs] of the song (player time, without the sync offset). */
    fun seekTo(positionMs: Long) {
        activeController?.transportControls?.seekTo(positionMs.coerceAtLeast(0L))
    }

    /** Extra buttons of the music app (like, shuffle...), to mirror them on Android Auto. */
    val customActions: List<PlaybackState.CustomAction>
        get() = try {
            activeController?.playbackState?.customActions ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }

    fun sendCustomAction(action: String, extras: android.os.Bundle?) {
        activeController?.transportControls?.sendCustomAction(action, extras)
    }

    /** Sets the sync offset of the current song (the one that is playing) and saves it. */
    fun setOffset(ms: Long) {
        lyricsOffsetMs = ms
        _state.value.track?.let { track ->
            offsetPrefs.edit().apply {
                if (ms == 0L) remove(offsetKey(track)) else putLong(offsetKey(track), ms)
            }.apply()
        }
        _state.value = _state.value.copy(offsetMs = lyricsOffsetMs)
        updateCurrentPosition()
    }

    fun getCurrentPositionMs(): Long {
        val basePos = if (!_state.value.isPlaying) {
            lastPositionMs
        } else {
            val elapsed = SystemClock.elapsedRealtime() - lastPositionUpdateTime
            lastPositionMs + (elapsed * playbackSpeed).toLong()
        }
        return basePos + lyricsOffsetMs
    }

    private fun updateCurrentPosition() {
        val currentState = _state.value
        val lines = currentState.lines
        if (lines.isEmpty() || currentState.status != LyricsStatus.FOUND) return

        val posMs = getCurrentPositionMs()

        var newLineIndex = -1
        for (i in lines.indices) {
            if (lines[i].timeMs <= posMs) {
                newLineIndex = i
            } else {
                break
            }
        }

        var newWordIndex = -1
        if (newLineIndex >= 0) {
            val words = lines[newLineIndex].words
            if (words.isNotEmpty()) {
                for (i in words.indices) {
                    if (words[i].timeMs <= posMs) {
                        newWordIndex = i
                    } else {
                        break
                    }
                }
            }
        }

        if (newLineIndex != currentState.currentIndex || newWordIndex != currentState.currentWordIndex) {
            _state.value = currentState.copy(
                currentIndex = newLineIndex,
                currentWordIndex = newWordIndex
            )
        }
    }

    fun onMediaSessionChanged(controller: MediaController?) {
        if (controller != null && controller.sessionToken == activeController?.sessionToken) {
            // Same session as before (picked again on every notification): nothing to switch.
            return
        }
        activeController?.unregisterCallback(mediaCallback)
        activeController = controller

        if (controller == null) {
            handler.removeCallbacks(positionChecker)
            handler.removeCallbacks(trackChangeRunnable)
            artJob?.cancel()
            lyricsOffsetMs = 0L
            _state.value = LyricsState()
            return
        }

        controller.registerCallback(mediaCallback)
        handleMetadataChanged(controller.metadata)
        handlePlaybackStateChanged(controller.playbackState)
    }

    private fun handleMetadataChanged(metadata: MediaMetadata?) {
        if (metadata == null) return

        val rawTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: return
        val rawArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: ""
        val rawAlbum = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)

        val title = MetadataCleaner.cleanTitle(rawTitle)
        val artist = MetadataCleaner.cleanArtist(rawArtist)
        val album = MetadataCleaner.cleanAlbum(rawAlbum)

        val art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)

        val newTrack = TrackInfo(title, artist, album, duration)
        val current = _state.value.track

        if (current != null && newTrack.title == current.title && newTrack.artist == current.artist) {
            if (art != null && _state.value.albumArt == null) {
                _state.value = _state.value.copy(albumArt = art)
                extractAlbumColors(art)
            }
            return
        }

        pendingTrack = newTrack
        pendingArt = art
        handler.removeCallbacks(trackChangeRunnable)
        handler.postDelayed(trackChangeRunnable, 600)
    }

    private fun extractAlbumColors(bitmap: Bitmap?) {
        artJob?.cancel()
        if (bitmap == null) return
        artJob = scope.launch(Dispatchers.Default) {
            val colors = AlbumColorExtractor.extract(bitmap)
            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(albumColors = colors)
            }
        }
    }

    private fun handlePlaybackStateChanged(pbState: PlaybackState?) {
        if (pbState == null) return

        val isPlaying = pbState.state == PlaybackState.STATE_PLAYING
        lastPositionMs = pbState.position
        lastPositionUpdateTime = pbState.lastPositionUpdateTime
        if (lastPositionUpdateTime == 0L) {
            lastPositionUpdateTime = SystemClock.elapsedRealtime()
        }
        playbackSpeed = if (pbState.playbackSpeed > 0) pbState.playbackSpeed else 1.0f

        _state.value = _state.value.copy(isPlaying = isPlaying)

        handler.removeCallbacks(positionChecker)
        if (isPlaying) {
            handler.post(positionChecker)
        }
    }

    private fun fetchLyrics(track: TrackInfo) {
        fetchJob?.cancel()
        fetchJob = scope.launch(Dispatchers.IO) {
            try {
                val cached = lyricsCache.get(track.title, track.artist)
                val cacheAge = lyricsCache.getAge(track.title, track.artist)
                if (cached != null) {
                    val (lines, status, source) = cached
                    val maxAge = if (status == LyricsStatus.NOT_FOUND) NOT_FOUND_REFRESH_MS else CACHE_REFRESH_MS
                    val fresh = cacheAge < maxAge
                    // An old "not found" is searched again instead of being shown.
                    if (status != LyricsStatus.NOT_FOUND || fresh) {
                        withContext(Dispatchers.Main) {
                            if (_state.value.track != track) return@withContext
                            showResult(lines, status, if (source.isEmpty()) "" else "$source (cached)")
                        }
                    }
                    if (fresh) {
                        prefetchNextSong()
                        return@launch
                    }
                }

                if (!isOnline()) {
                    withContext(Dispatchers.Main) { showOffline(track, hasCached = cached != null) }
                    return@launch
                }

                val result = fetchBest(track)

                withContext(Dispatchers.Main) {
                    if (_state.value.track != track) return@withContext
                    when {
                        result != null -> {
                            lyricsCache.put(track.title, track.artist, result.lines, result.status, result.source)
                            showResult(result.lines, result.status, result.source)
                        }
                        // Nothing found, but maybe only because the connection dropped meanwhile.
                        !isOnline() -> showOffline(track, hasCached = cached != null)
                        cached == null || cached.second == LyricsStatus.NOT_FOUND -> {
                            // Remember for a day, so the song is not searched on every play.
                            lyricsCache.put(track.title, track.artist, emptyList(), LyricsStatus.NOT_FOUND, "")
                            showResult(emptyList(), LyricsStatus.NOT_FOUND, "")
                        }
                        else -> Unit // keep the (older) cached lyrics already shown
                    }
                }

                prefetchNextSong()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    if (_state.value.track == track && _state.value.status == LyricsStatus.LOADING) {
                        _state.value = _state.value.copy(status = LyricsStatus.ERROR, source = "")
                    }
                }
            }
        }
    }

    private fun showResult(lines: List<LyricLine>, status: LyricsStatus, source: String) {
        _state.value = _state.value.copy(
            lines = lines,
            currentIndex = -1,
            currentWordIndex = -1,
            status = status,
            source = source
        )
        if (status == LyricsStatus.FOUND) updateCurrentPosition()
    }

    /** No connection: keep cached lyrics if shown, else ERROR (retried when the network returns). */
    private fun showOffline(track: TrackInfo, hasCached: Boolean) {
        if (_state.value.track != track || hasCached) return
        _state.value = _state.value.copy(status = LyricsStatus.ERROR, source = "")
    }

    private fun prefetchNextSong() {
        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            try {
                val controller = activeController ?: return@launch
                val queue = controller.queue ?: return@launch
                val currentTitle = _state.value.track?.title ?: return@launch
                val currentArtist = _state.value.track?.artist ?: return@launch

                var foundCurrent = false
                for (item in queue) {
                    val desc = item.description
                    val title = MetadataCleaner.cleanTitle(desc.title?.toString() ?: continue)
                    val artist = MetadataCleaner.cleanArtist(desc.subtitle?.toString() ?: "")

                    if (!foundCurrent) {
                        if (title.equals(currentTitle, ignoreCase = true) &&
                            artist.equals(currentArtist, ignoreCase = true)
                        ) {
                            foundCurrent = true
                        }
                        continue
                    }

                    if (lyricsCache.get(title, artist) != null) return@launch

                    val nextTrack = TrackInfo(title, artist, "", 0)
                    val result = fetchBest(nextTrack)
                    if (result != null) {
                        lyricsCache.put(title, artist, result.lines, result.status, result.source)
                    }
                    return@launch
                }
            } catch (_: Exception) {
                // prefetch failures are non-fatal
            }
        }
    }

    private data class FetchResult(
        val lines: List<LyricLine>,
        val status: LyricsStatus,
        val source: String
    )

    /**
     * Synced lyrics from any source win over plain ones: a plain result from SyncLRC must not
     * stop LRCLIB from being asked for a synced version. Plain lyrics are the fallback.
     */
    private fun fetchBest(track: TrackInfo): FetchResult? {
        val syncLrc = fetchFromSyncLrc(track)
        if (syncLrc?.status == LyricsStatus.FOUND) return syncLrc
        val lrcLib = fetchFromLrcLib(track)
        if (lrcLib?.status == LyricsStatus.FOUND) return lrcLib
        // No synced lyrics anywhere: plain lyrics from SyncLRC or LRCLIB, else from lyrics.ovh.
        return syncLrc ?: lrcLib ?: fetchFromLyricsOvh(track)
    }

    private fun fetchFromLyricsOvh(track: TrackInfo): FetchResult? {
        val text = LyricsOvhClient.getLyrics(track.title, track.artist) ?: return null
        return plainResult(text, "lyrics.ovh · Plain")
    }

    private fun fetchFromSyncLrc(track: TrackInfo): FetchResult? {
        val result = try {
            SyncLrcClient.getLyrics(track.title, track.artist)
        } catch (_: Exception) {
            null
        } ?: return null

        return when (result.type) {
            SyncLrcClient.LyricsType.KARAOKE -> {
                val lines = LrcParser.parseKaraoke(result.lyrics)
                val hasRealText = lines.any { it.text != "♪" && it.text.isNotBlank() }
                if (hasRealText) FetchResult(lines, LyricsStatus.FOUND, "SyncLRC · Karaoke")
                else plainResult(result.lyrics, "SyncLRC · Plain")
            }
            SyncLrcClient.LyricsType.SYNCED -> {
                val lines = LrcParser.parse(result.lyrics)
                val hasRealText = lines.any { it.text != "♪" && it.text.isNotBlank() }
                if (hasRealText) FetchResult(lines, LyricsStatus.FOUND, "SyncLRC · Synced")
                else plainResult(result.lyrics, "SyncLRC · Plain")
            }
            SyncLrcClient.LyricsType.PLAIN -> plainResult(result.lyrics, "SyncLRC · Plain")
        }
    }

    private fun fetchFromLrcLib(track: TrackInfo): FetchResult? {
        val durationSec = if (track.durationMs > 0) (track.durationMs / 1000).toInt() else 0

        val result = try {
            LrcLibClient.getLyrics(
                trackName = track.title,
                artistName = track.artist,
                albumName = track.album,
                durationSec = durationSec
            )
        } catch (_: Exception) {
            null
        } ?: return null

        if (result.syncedLyrics != null) {
            val lines = LrcParser.parse(result.syncedLyrics)
            val hasRealText = lines.any { it.text != "♪" && it.text.isNotBlank() }
            if (hasRealText) return FetchResult(lines, LyricsStatus.FOUND, "LRCLIB · Synced")
        }

        if (!result.plainLyrics.isNullOrBlank()) {
            plainResult(result.plainLyrics, "LRCLIB · Plain")?.let { return it }
        }
        // Synced lyrics that could not be parsed are still readable as plain text.
        return result.syncedLyrics?.let { plainResult(it, "LRCLIB · Plain") }
    }

    /**
     * Plain (unsynced) lyrics from [text]: one line per non-blank line, with any LRC tags
     * (timestamps, [ar:...] headers, <word> times) removed. Null if no text is left.
     */
    private fun plainResult(text: String, source: String): FetchResult? {
        val lines = text.lines()
            .map { it.replace(LRC_TAG, "").replace(WORD_TAG, "").trim() }
            .filter { it.isNotBlank() }
            .map { LyricLine(0L, it) }
        return if (lines.isNotEmpty()) FetchResult(lines, LyricsStatus.PLAIN_ONLY, source) else null
    }

    companion object {
        private const val CACHE_REFRESH_MS = 7L * 24 * 60 * 60 * 1000
        private const val NOT_FOUND_REFRESH_MS = 24L * 60 * 60 * 1000
        private val LRC_TAG = Regex("""\[[^\]]*]""")
        private val WORD_TAG = Regex("""<\d{1,2}:\d{2}(\.\d{1,3})?>""")

        @Volatile
        private var instance: MediaTracker? = null

        fun init(context: Context) {
            getInstance(context)
        }

        fun getInstance(context: Context): MediaTracker {
            return instance ?: synchronized(this) {
                instance ?: MediaTracker(context.applicationContext).also { instance = it }
            }
        }
    }
}
