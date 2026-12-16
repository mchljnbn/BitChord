package com.music.bitchord.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.durationMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Media3 adapter for Spotify's official Soloist player. */
@OptIn(UnstableApi::class)
internal class SpotifyPlayer(
    private val scope: CoroutineScope,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val commands = Player.Commands.Builder().addAll(
        Player.COMMAND_PLAY_PAUSE,
        Player.COMMAND_SET_MEDIA_ITEM,
        Player.COMMAND_CHANGE_MEDIA_ITEMS,
        Player.COMMAND_PREPARE,
        Player.COMMAND_STOP,
        Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_MEDIA_ITEM,
        // Media3 masks the current position and playback speed (-1 / 0.0) unless
        // the player advertises the current item. Without this the session has
        // correct metadata but a frozen 00:00 progress bar and no duration.
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
        Player.COMMAND_GET_TIMELINE,
        Player.COMMAND_GET_MEDIA_ITEMS_METADATA,
        Player.COMMAND_SET_SHUFFLE_MODE,
        Player.COMMAND_SET_REPEAT_MODE,
        Player.COMMAND_GET_AUDIO_ATTRIBUTES,
        Player.COMMAND_GET_VOLUME,
        Player.COMMAND_RELEASE,
    ).build()

    private val items = mutableListOf<MediaItem>()
    private var currentIndex = 0
    private var playWhenReady = false
    private var playbackState = Player.STATE_IDLE
    private var positionMs = 0L

    /** Soloist's own word on the song's length; [C.TIME_UNSET] until it says. */
    private var durationMs = C.TIME_UNSET
    private var positionUpdatedAtMs = System.currentTimeMillis()
    private var shuffleModeEnabled = false
    private var repeatMode = Player.REPEAT_MODE_OFF
    private var playerError: PlaybackException? = null
    private var released = false
    private var queueLoaded = false
    private var loadGeneration = 0L
    private var stateJob: Job? = null

    /**
     * Coalesces the several queue edits a shuffle makes into one Connect
     * `set_queue`, so Soloist gets the finished order rather than each step of
     * it. See [syncRemoteQueue].
     */
    private var queueSyncJob: Job? = null
    private var queueSyncSerial = 0L
    private var queueEntrySerial = 0L

    /** The length the queued row itself states, for the song [metadataDurationId]; see [effectiveDurationMs]. */
    private var metadataDurationId: String? = null
    private var metadataDurationMs = C.TIME_UNSET

    init {
        stateJob = scope.launch(Dispatchers.Main.immediate) {
            SoloistEngine.state.collect { state ->
                if (released) return@collect
                val matching = items.indexOfFirst { it.mediaId == state.uri }
                // Another song than the one we had: its length is its own, not the last one's.
                val songChanged = matching >= 0 && matching != currentIndex
                if (matching >= 0) currentIndex = matching
                if (state.uri != null && matching >= 0) {
                    val wasPlaying = playWhenReady || state.status == "playing" || state.status == "buffering"
                    positionMs = state.positionMs.coerceAtLeast(0L)
                    // Counted from the moment Soloist's position was true, not from whenever
                    // this event arrived: an unrelated update (a queue, a length) re-stamped
                    // the old position as new and pulled the progress bar back.
                    positionUpdatedAtMs = state.positionAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                    if (songChanged) durationMs = C.TIME_UNSET
                    if (state.durationMs > 0L) durationMs = state.durationMs

                    if (state.status == "stopped") {
                        val nextIndex = when {
                            repeatMode == Player.REPEAT_MODE_ONE -> currentIndex
                            currentIndex < items.lastIndex -> currentIndex + 1
                            repeatMode == Player.REPEAT_MODE_ALL && items.isNotEmpty() -> 0
                            else -> -1
                        }
                        if (nextIndex >= 0 && wasPlaying) {
                            currentIndex = nextIndex
                            positionMs = 0L
                            positionUpdatedAtMs = System.currentTimeMillis()
                            durationMs = C.TIME_UNSET
                            loadCurrent(0L, true)
                            invalidateState()
                            return@collect
                        }
                        queueLoaded = false
                        playbackState = Player.STATE_ENDED
                        playWhenReady = wasPlaying
                        playerError = null
                    } else {
                        playbackState = when (state.status) {
                            "playing" -> Player.STATE_READY
                            "buffering" -> Player.STATE_BUFFERING
                            "paused" -> Player.STATE_READY
                            else -> if (queueLoaded) Player.STATE_READY else Player.STATE_IDLE
                        }
                        playWhenReady = state.status == "playing" || state.status == "buffering"
                        queueLoaded = true
                        playerError = null
                    }
                } else if (state.status == "stopped" && queueLoaded) {
                    val wasPlaying = playWhenReady
                    val nextIndex = when {
                        repeatMode == Player.REPEAT_MODE_ONE -> currentIndex
                        currentIndex < items.lastIndex -> currentIndex + 1
                        repeatMode == Player.REPEAT_MODE_ALL && items.isNotEmpty() -> 0
                        else -> -1
                    }
                    if (nextIndex >= 0 && wasPlaying) {
                        currentIndex = nextIndex
                        positionMs = 0L
                        positionUpdatedAtMs = System.currentTimeMillis()
                        durationMs = C.TIME_UNSET
                        loadCurrent(0L, true)
                        invalidateState()
                        return@collect
                    }
                    // End of the app queue while Spotify/Soloist has moved to an
                    // unknown URI: keep the session alive and retry the state read;
                    // do not report ENDED before the device has named the next song.
                    if (state.uri != null && state.status == "stopped") {
                        scope.launch {
                            delay(1200)
                            SoloistEngine.askQueue()
                        }
                        playbackState = Player.STATE_BUFFERING
                        playWhenReady = wasPlaying
                        queueLoaded = false
                        playerError = null
                    } else {
                        queueLoaded = false
                        playbackState = Player.STATE_ENDED
                        playWhenReady = wasPlaying
                    }
                } else if (state.error != null && !queueLoaded) {
                    playerError = PlaybackException(
                        state.error,
                        null,
                        PlaybackException.ERROR_CODE_REMOTE_ERROR,
                    )
                    playbackState = Player.STATE_IDLE
                    playWhenReady = false
                } else if (state.uri != null && matching < 0
                    && (state.status == "playing" || state.status == "buffering" || state.status == "paused")) {
                    // Soloist is playing a song BitChord does not have in its
                    // items — Spotify's own queue additions, Recents/Search, or
                    // an autoplay track Soloist picked up. Adopt it as the
                    // authority instead of staying in BUFFERING forever.
                    playbackState = when (state.status) {
                        "playing" -> Player.STATE_READY
                        "buffering" -> Player.STATE_BUFFERING
                        "paused" -> Player.STATE_READY
                        else -> playbackState
                    }
                    playWhenReady = state.status == "playing" || state.status == "buffering"
                    positionMs = state.positionMs.coerceAtLeast(0L)
                    positionUpdatedAtMs = state.positionAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                    durationMs = state.durationMs.takeIf { it > 0L } ?: C.TIME_UNSET
                    queueLoaded = true
                    playerError = null
                }
                invalidateState()
            }
        }
    }

    /**
     * The song's length: Soloist's, once it has said it, and until then the one
     * the queued row carries (from Spotify's own track data). Without the
     * fallback a song had no length for the first moments of every load, which
     * is exactly when the lyrics are looked up: LRCLIB and the other sources
     * match on length, and a length of nothing finds nothing or the wrong cut.
     */
    private fun effectiveDurationMs(index: Int): Long {
        if (durationMs != C.TIME_UNSET && durationMs > 0L) return durationMs
        val item = items.getOrNull(index) ?: return C.TIME_UNSET
        if (item.mediaId != metadataDurationId) {
            metadataDurationId = item.mediaId
            metadataDurationMs = item.toSong().durationMillis().takeIf { it > 0L } ?: C.TIME_UNSET
        }
        return metadataDurationMs
    }

    /** Called when StableSessionPlayer hands the active queue to Spotify. */
    fun adoptPlayback(
        shouldPlay: Boolean,
        positionMs: Long,
        startNow: Boolean = true,
        mediaItemIndex: Int? = null,
    ) {
        playWhenReady = shouldPlay
        this.positionMs = positionMs.coerceAtLeast(0L)
        this.positionUpdatedAtMs = System.currentTimeMillis()
        mediaItemIndex?.takeIf { it in items.indices }?.let { currentIndex = it }
        if (items.isNotEmpty() && startNow) loadCurrent(this.positionMs, shouldPlay)
        else invalidateState()
    }

    /** Called when the session leaves Spotify for a local source. */
    fun suspendForLocalPlayback() {
        playWhenReady = false
        SoloistEngine.pause()
        playbackState = if (items.isNotEmpty()) Player.STATE_READY else Player.STATE_IDLE
        invalidateState()
    }

    override fun getState(): State {
        if (released) return State.Builder().build()
        val index = currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val duration = effectiveDurationMs(index)
        val playlist = items.mapIndexed { i, item ->
            MediaItemData.Builder(item.mediaId)
                .setMediaItem(item)
                .setDurationUs(if (i == index && duration != C.TIME_UNSET) C.msToUs(duration) else C.TIME_UNSET)
                .setIsSeekable(true)
                .build()
        }
        val safeState = when {
            playerError != null -> Player.STATE_IDLE
            items.isEmpty() -> Player.STATE_IDLE
            else -> playbackState
        }
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(safeState)
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(if (items.isEmpty()) C.INDEX_UNSET else index)
            .setContentPositionMs {
                // Soloist's position is where its decoder is. While the AI vocal separation holds
                // the music back to work on it, what is heard is that far behind, and the position
                // (the seek bar, the lyrics) is held back by the same amount to match it.
                val heardBehind = SoloistAudio.outputDelayMs()
                val base = positionMs.coerceAtLeast(0L)
                if (playWhenReady && safeState == Player.STATE_READY) {
                    val elapsed = (System.currentTimeMillis() - positionUpdatedAtMs).coerceAtLeast(0L)
                    val pos = (base + elapsed - heardBehind).coerceAtLeast(0L)
                    if (duration != C.TIME_UNSET) pos.coerceAtMost(duration.coerceAtLeast(0L)) else pos
                } else (base - heardBehind).coerceAtLeast(0L)
            }
            .setShuffleModeEnabled(shuffleModeEnabled)
            .setRepeatMode(repeatMode)
            .setPlayerError(playerError)
            .build()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (items.isEmpty()) playbackState = Player.STATE_IDLE
        else if (playbackState == Player.STATE_IDLE) playbackState = Player.STATE_BUFFERING
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(value: Boolean): ListenableFuture<*> {
        android.util.Log.i("SpotifyPlayer", "handleSetPlayWhenReady=$value items=${items.size} queueLoaded=$queueLoaded index=$currentIndex uri=${items.getOrNull(currentIndex)?.mediaId}")
        playWhenReady = value
        if (!value) {
            SoloistEngine.pause()
        } else if (items.isNotEmpty()) {
            playerError = null
            if (queueLoaded) {
                SoloistEngine.resume()
            } else {
                loadCurrent(positionMs, true)
            }
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        playWhenReady = false
        loadGeneration++
        queueLoaded = false
        queueSyncJob?.cancel()
        playbackState = Player.STATE_IDLE
        SoloistEngine.pause()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        released = true
        loadGeneration++
        queueSyncJob?.cancel()
        stateJob?.cancel()
        stateJob = null
        SoloistEngine.pause()
        return Futures.immediateVoidFuture()
    }

    fun close() {
        release()
    }

    override fun handleSetShuffleModeEnabled(enabled: Boolean): ListenableFuture<*> {
        // BitChord shuffle is queue reordering (QueueShuffle). Never enable
        // Soloist/Spotify native shuffle on top of that.
        shuffleModeEnabled = false
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(mode: Int): ListenableFuture<*> {
        repeatMode = mode
        SoloistEngine.setRepeat(mode)
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        val target = if (mediaItemIndex == C.INDEX_UNSET) currentIndex else mediaItemIndex
        if (target !in items.indices) return Futures.immediateVoidFuture()
        val sameTrack = target == currentIndex
        currentIndex = target
        this.positionMs = positionMs.coerceAtLeast(0L)
        this.positionUpdatedAtMs = System.currentTimeMillis()
        if (!sameTrack) durationMs = C.TIME_UNSET
        if (sameTrack && queueLoaded) {
            SoloistEngine.seek(this.positionMs)
        } else {
            loadCurrent(this.positionMs, playWhenReady)
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        val nextIndex = if (startIndex == C.INDEX_UNSET) 0
        else startIndex.coerceIn(0, (mediaItems.size - 1).coerceAtLeast(0))
        val nextPosition = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs.coerceAtLeast(0L)
        val sameQueue = items.map { it.mediaId } == mediaItems.map { it.mediaId }
        val sameSelection = sameQueue && currentIndex == nextIndex
        android.util.Log.i("SpotifyPlayer", "handleSetMediaItems count=${mediaItems.size} start=$startIndex next=$nextIndex playWhenReady=$playWhenReady sameSelection=$sameSelection id=${mediaItems.getOrNull(nextIndex)?.mediaId}")
        items.clear()
        items.addAll(mediaItems)
        currentIndex = nextIndex
        positionMs = nextPosition
        positionUpdatedAtMs = System.currentTimeMillis()
        durationMs = C.TIME_UNSET
        metadataDurationId = null
        playerError = null
        if (!sameSelection) {
            loadGeneration++
            queueLoaded = false
        }
        playbackState = when {
            items.isEmpty() -> Player.STATE_IDLE
            sameSelection && queueLoaded && !playWhenReady -> Player.STATE_READY
            else -> Player.STATE_BUFFERING
        }
        if (items.isEmpty()) {
            loadGeneration++
            queueLoaded = false
            playWhenReady = false
            SoloistEngine.pause()
        } else if (playWhenReady) {
            loadCurrent(positionMs, true)
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        val at = index.coerceIn(0, items.size)
        items.addAll(at, mediaItems)
        if (at <= currentIndex && mediaItems.isNotEmpty()) currentIndex += mediaItems.size
        scheduleRemoteQueueSync()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        if (items.isEmpty()) return Futures.immediateVoidFuture()
        val from = fromIndex.coerceIn(0, items.size)
        val to = toIndex.coerceIn(from, items.size)
        val currentId = items.getOrNull(currentIndex)?.mediaId
        val moving = items.subList(from, to).toList()
        items.subList(from, to).clear()
        items.addAll(newIndex.coerceIn(0, items.size), moving)
        currentIndex = items.indexOfFirst { it.mediaId == currentId }.takeIf { it >= 0 } ?: 0
        scheduleRemoteQueueSync()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleReplaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<*> {
        val from = fromIndex.coerceIn(0, items.size)
        val to = toIndex.coerceIn(from, items.size)
        val currentId = items.getOrNull(currentIndex)?.mediaId
        items.subList(from, to).clear()
        items.addAll(from.coerceAtMost(items.size), mediaItems)
        currentIndex = items.indexOfFirst { it.mediaId == currentId }.takeIf { it >= 0 } ?: 0
        scheduleRemoteQueueSync()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        val from = fromIndex.coerceIn(0, items.size)
        val to = toIndex.coerceIn(from, items.size)
        val currentId = items.getOrNull(currentIndex)?.mediaId
        items.subList(from, to).clear()
        currentIndex = items.indexOfFirst { it.mediaId == currentId }.takeIf { it >= 0 }
            ?: currentIndex.coerceAtMost(items.lastIndex.coerceAtLeast(0))
        if (items.isEmpty()) {
            queueSyncJob?.cancel()
            playbackState = Player.STATE_IDLE
            playWhenReady = false
            queueLoaded = false
            SoloistEngine.pause()
        } else if (from <= currentIndex) {
            // What played and what plays are Soloist's. A removal reaching
            // them is the player being emptied as it is let go, not an edit;
            // sent on, it emptied Soloist's queue and left its device
            // refusing plays. See Square's SoloistPlayer.
        } else {
            scheduleRemoteQueueSync()
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    /**
     * Tells Soloist the running order now that the queue has been edited in
     * place. A shuffle is a queue edit in BitChord (see [QueueShuffle]), but
     * Soloist owns the queue that decides what its next skip and its own
     * automatic advance play. Without this the list on screen is shuffled
     * while the device follows the order it was originally given.
     *
     * Several edits make one order — QueueShuffle rewrites the queue in up to
     * two `replaceMediaItems` calls — so they are coalesced into one
     * `set_queue` a moment after the last.
     */
    private fun scheduleRemoteQueueSync() {
        if (!queueLoaded || items.size <= 1 || released) return
        queueSyncJob?.cancel()
        val serial = ++queueSyncSerial
        queueSyncJob = scope.launch(Dispatchers.Main.immediate) {
            delay(160)
            if (released || serial != queueSyncSerial || !queueLoaded) return@launch
            val current = currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            val upcomingItems = items.drop(current + 1)
                .filter { it.mediaId.startsWith(SPOTIFY_TRACK_PREFIX) }
            if (upcomingItems.isEmpty()) return@launch
            // Reuse the uid Soloist already gave each place, so the device
            // recognises the same queue entries in their new order; only songs
            // it has not named yet get a uid of ours. History stays Soloist's
            // own, as Square sends it: songs from earlier in the list that
            // were never heard must not be marked as played.
            val known = SoloistEngine.state.value.upcoming.toMutableList()
            val next = upcomingItems.map { item ->
                val index = known.indexOfFirst { it.uri == item.mediaId }
                if (index >= 0) {
                    known.removeAt(index)
                } else {
                    SoloistEngine.QueueEntry(
                        uid = "bc${queueEntrySerial++}",
                        source = when (item.queueTier) {
                            QueueTier.USER_QUEUE -> "queue"
                            QueueTier.AUTOPLAY -> "autoplay"
                            else -> "context"
                        },
                        uri = item.mediaId,
                    )
                }
            }
            val previous = SoloistEngine.state.value.previous.reversed()
            withContext(Dispatchers.IO) { SoloistEngine.setQueue(previous, next) }
        }
    }

    private fun loadCurrent(position: Long, startPlaying: Boolean) {
        val current = items.getOrNull(currentIndex)?.mediaId ?: return
        android.util.Log.i("SpotifyPlayer", "loadCurrent uri=$current startPlaying=$startPlaying pos=$position queue=${items.size}")
        if (!current.startsWith(SPOTIFY_TRACK_PREFIX)) {
            playerError = PlaybackException("Not a Spotify track", null, PlaybackException.ERROR_CODE_UNSPECIFIED)
            playbackState = Player.STATE_IDLE
            invalidateState()
            return
        }
        val uris = items.map { it.mediaId }.filter { it.startsWith(SPOTIFY_TRACK_PREFIX) }
        val targetIndex = uris.indexOf(current).coerceAtLeast(0)
        val generation = ++loadGeneration
        queueLoaded = false
        playbackState = Player.STATE_BUFFERING
        playerError = null
        invalidateState()
        scope.launch {
            val started = SoloistEngine.ensureStarted()
            android.util.Log.i("SpotifyPlayer", "ensureStarted=$started err=${SoloistEngine.state.value.error} running=${SoloistEngine.state.value.running} loggedIn=${SoloistEngine.state.value.loggedIn}")
            if (generation != loadGeneration || released) return@launch
            if (!started) {
                playerError = PlaybackException(
                    SoloistEngine.state.value.error ?: "Spotify Soloist could not start",
                    null,
                    PlaybackException.ERROR_CODE_REMOTE_ERROR,
                )
                android.util.Log.w("SpotifyPlayer", "Soloist failed to start: ${playerError?.message}")
                playbackState = Player.STATE_IDLE
                playWhenReady = false
                invalidateState()
                return@launch
            }
            val ok = SoloistEngine.playList(uris, targetIndex, position.coerceAtLeast(0L), !startPlaying)
            if (generation != loadGeneration || released) return@launch
            if (ok) {
                queueLoaded = true
                positionMs = position.coerceAtLeast(0L)
                positionUpdatedAtMs = System.currentTimeMillis()
                playbackState = if (startPlaying) Player.STATE_BUFFERING else Player.STATE_READY
                playWhenReady = startPlaying
                // Learn Soloist's queue entry ids early so the first shuffle/edit
                // can keep the same places in place instead of minting new ones.
                SoloistEngine.askQueue()
            } else {
                playerError = PlaybackException(
                    "Spotify did not accept playback on the BitChord Soloist device.",
                    null,
                    PlaybackException.ERROR_CODE_REMOTE_ERROR,
                )
                playbackState = Player.STATE_IDLE
                playWhenReady = false
            }
            invalidateState()
        }
    }
}
