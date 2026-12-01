package com.music.bitchord.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX
import dev.lelonio.square.nativecore.NativeBridge
import dev.lelonio.square.nativecore.NativeEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Librespot-backed Spotify player, keeping the same API StableSessionPlayer uses.
 * Replaces the old App Remote/Connect controller.
 */
@OptIn(UnstableApi::class)
internal class SpotifyPlayer(
    private val scope: CoroutineScope,
) : SimpleBasePlayer(Looper.getMainLooper()), NativeEvents {

    private val commands: Player.Commands = Player.Commands.Builder()
        .addAll(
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
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_MEDIA_ITEMS_METADATA,
            Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES,
            Player.COMMAND_GET_VOLUME,
            Player.COMMAND_RELEASE,
        )
        .build()

    private val items = mutableListOf<MediaItem>()
    private var currentIndex = 0
    private var playWhenReady = false
    private var playbackState = Player.STATE_IDLE
    private var positionMs: Long = 0L
    private var durationMs: Long = C.TIME_UNSET
    private var shuffleModeEnabled = false
    private var repeatMode = Player.REPEAT_MODE_OFF
    private var playerError: PlaybackException? = null
    private var released = false
    // prepare() may run before play(); the native queue is not loaded until loadCurrent succeeds.
    private var queueLoaded = false

    init {
        NativePlayerEngine.addListener(this)
        invalidateState()
    }

    /** Called by StableSessionPlayer when Spotify becomes active. */
    fun adoptPlayback(
        shouldPlay: Boolean,
        positionMs: Long,
        startNow: Boolean = true,
        mediaItemIndex: Int? = null,
    ) {
        playWhenReady = shouldPlay
        this.positionMs = positionMs.coerceAtLeast(0L)
        mediaItemIndex?.takeIf { it in items.indices }?.let { currentIndex = it }
        if (items.isNotEmpty()) {
            if (startNow) loadCurrent(this.positionMs.toInt(), shouldPlay)
            else invalidateState()
        } else {
            invalidateState()
        }
    }

    /** Called by StableSessionPlayer when leaving Spotify for local playback. */
    fun suspendForLocalPlayback() {
        playWhenReady = false
        runCatching { if (NativePlayerEngine.started) NativeBridge.pause() }
        playbackState = if (items.isNotEmpty()) Player.STATE_READY else Player.STATE_IDLE
        invalidateState()
    }

    override fun getState(): State {
        if (released) return State.Builder().build()
        val constrainedIndex = currentIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val playlist = items.mapIndexed { index, item ->
            MediaItemData.Builder(item.mediaId)
                .setMediaItem(item)
                .setDurationUs(if (index == constrainedIndex && durationMs != C.TIME_UNSET) C.msToUs(durationMs) else C.TIME_UNSET)
                .setIsSeekable(true)
                .build()
        }
        val safeState = when {
            playerError != null -> Player.STATE_IDLE
            items.isEmpty() && playbackState != Player.STATE_IDLE && playbackState != Player.STATE_ENDED -> Player.STATE_IDLE
            else -> playbackState
        }
        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(safeState)
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(if (items.isEmpty()) C.INDEX_UNSET else constrainedIndex)
            .setContentPositionMs { positionMs.coerceAtLeast(0L) }
            .setShuffleModeEnabled(shuffleModeEnabled)
            .setRepeatMode(repeatMode)
            .setPlayerError(playerError)
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        if (playWhenReady) {
            playerError = null
            if (items.isEmpty()) {
                this.playWhenReady = false
            } else if (!queueLoaded) {
                // Media3 calls prepare() before play(). prepare() moves the
                // visible state to BUFFERING, so checking STATE_IDLE here
                // skips loadQueue and calls NativeBridge.play() on an empty engine.
                loadCurrent(positionMs.toInt(), true)
            } else {
                runCatching { NativeBridge.play() }.onFailure { error ->
                    playerError = PlaybackException(
                        error.message ?: "Spotify playback could not start",
                        error,
                        PlaybackException.ERROR_CODE_REMOTE_ERROR,
                    )
                    playbackState = Player.STATE_IDLE
                    this.playWhenReady = false
                }
            }
        } else {
            if (queueLoaded) runCatching { NativeBridge.pause() }
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (items.isEmpty()) {
            playbackState = Player.STATE_IDLE
        } else if (playbackState == Player.STATE_IDLE) {
            playbackState = Player.STATE_BUFFERING
        }
        // Loading is started by play() once playWhenReady becomes true.
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        playWhenReady = false
        queueLoaded = false
        playbackState = Player.STATE_IDLE
        runCatching { NativeBridge.stop() }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        released = true
        queueLoaded = false
        NativePlayerEngine.removeListener(this)
        runCatching { NativeBridge.pause() }
        return Futures.immediateVoidFuture()
    }

    fun close() {
        release()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        this.shuffleModeEnabled = shuffleModeEnabled
        runCatching { if (NativePlayerEngine.started) NativeBridge.setShuffle(shuffleModeEnabled) }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        this.repeatMode = repeatMode
        runCatching {
            NativeBridge.setRepeat(
                repeatMode == Player.REPEAT_MODE_ALL,
                repeatMode == Player.REPEAT_MODE_ONE,
            )
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val idx = if (mediaItemIndex == C.INDEX_UNSET) currentIndex else mediaItemIndex
        if (idx !in items.indices) return Futures.immediateVoidFuture()
        val sameItem = idx == currentIndex
        currentIndex = idx
        this.positionMs = positionMs.coerceAtLeast(0L)
        if (!sameItem) {
            loadCurrent(this.positionMs.toInt(), playWhenReady)
        } else if (queueLoaded) {
            runCatching { NativeBridge.seek(this.positionMs) }
        } else if (playWhenReady) {
            loadCurrent(this.positionMs.toInt(), true)
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        items.clear()
        items.addAll(mediaItems)
        currentIndex = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        positionMs = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs.coerceAtLeast(0L)
        durationMs = C.TIME_UNSET
        playerError = null
        queueLoaded = false
        playbackState = if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_BUFFERING
        if (playWhenReady && items.isNotEmpty()) loadCurrent(positionMs.toInt(), true)
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        val i = index.coerceIn(0, items.size)
        items.addAll(i, mediaItems)
        if (i <= currentIndex && mediaItems.isNotEmpty()) currentIndex += mediaItems.size
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        if (items.isEmpty()) return Futures.immediateVoidFuture()
        val moving = items.subList(fromIndex.coerceAtLeast(0), toIndex.coerceAtMost(items.size)).toList()
        val currentId = items.getOrNull(currentIndex)?.mediaId
        items.subList(fromIndex.coerceAtLeast(0), toIndex.coerceAtMost(items.size)).clear()
        val dest = newIndex.coerceIn(0, items.size)
        items.addAll(dest, moving)
        currentIndex = items.indexOfFirst { it.mediaId == currentId }.takeIf { it >= 0 } ?: currentIndex.coerceIn(0, items.lastIndex.coerceAtLeast(0))
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        val from = fromIndex.coerceAtLeast(0)
        val to = toIndex.coerceAtMost(items.size)
        val currentId = items.getOrNull(currentIndex)?.mediaId
        if (from < to) items.subList(from, to).clear()
        items.addAll(from.coerceAtMost(items.size), mediaItems)
        currentIndex = items.indexOfFirst { it.mediaId == currentId }.takeIf { it >= 0 } ?: currentIndex.coerceIn(0, items.lastIndex.coerceAtLeast(0))
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        val from = fromIndex.coerceAtLeast(0)
        val to = toIndex.coerceAtMost(items.size)
        val currentId = items.getOrNull(currentIndex)?.mediaId
        if (from < to) items.subList(from, to).clear()
        currentIndex = items.indexOfFirst { it.mediaId == currentId }.takeIf { it >= 0 }
            ?: currentIndex.coerceAtMost(items.lastIndex.coerceAtLeast(0))
        if (items.isEmpty()) {
            playbackState = Player.STATE_IDLE
            playWhenReady = false
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    private fun loadCurrent(positionMs: Int, startPlaying: Boolean) {
        val uris = items.map { it.mediaId }.filter { it.startsWith(SPOTIFY_TRACK_PREFIX) }
        val currentUri = items.getOrNull(currentIndex)?.mediaId ?: return
        if (!currentUri.startsWith(SPOTIFY_TRACK_PREFIX)) {
            playerError = PlaybackException("Not a Spotify track", null, PlaybackException.ERROR_CODE_UNSPECIFIED)
            playbackState = Player.STATE_IDLE
            invalidateState()
            return
        }
        queueLoaded = false
        playbackState = Player.STATE_BUFFERING
        android.util.Log.i("SpotifyPlayer", "Loading ${currentUri} (queue=${uris.size}, play=${startPlaying})")
        invalidateState()
        scope.launch {
            val ok = NativePlayerEngine.ensureStarted()
            if (!ok) {
                queueLoaded = false
                playerError = PlaybackException("Spotify engine could not start (session or native context unavailable)", null, PlaybackException.ERROR_CODE_REMOTE_ERROR)
                playbackState = Player.STATE_IDLE
                invalidateState()
                return@launch
            }
            val startIdx = uris.indexOf(currentUri).coerceAtLeast(0)
            runCatching {
                NativeBridge.loadQueue(uris.ifEmpty { listOf(currentUri) }, startIdx, startPlaying, positionMs, "", false)
                queueLoaded = true
                android.util.Log.i("SpotifyPlayer", "Native queue submitted for ${currentUri}")
            }.onFailure {
                queueLoaded = false
                android.util.Log.e("SpotifyPlayer", "Native queue load failed for ${currentUri}", it)
                playerError = PlaybackException(it.message ?: "Playback failed", it, PlaybackException.ERROR_CODE_REMOTE_ERROR)
                playbackState = Player.STATE_IDLE
                invalidateState()
            }
        }
    }

    // NativeEvents
    override fun onEvent(type: String, uri: String, positionMs: Long) {
        if (released) return
        scope.launch(Dispatchers.Main) {
            when (type) {
                "loading" -> {
                    playbackState = Player.STATE_BUFFERING
                }
                "playing" -> {
                    playbackState = Player.STATE_READY
                    playWhenReady = true
                    if (uri.isNotBlank()) {
                        val idx = items.indexOfFirst { it.mediaId == uri }
                        if (idx >= 0) currentIndex = idx
                    }
                    this@SpotifyPlayer.positionMs = positionMs.coerceAtLeast(0L)
                }
                "paused" -> {
                    playbackState = Player.STATE_READY
                    playWhenReady = false
                    this@SpotifyPlayer.positionMs = positionMs.coerceAtLeast(0L)
                }
                "position" -> {
                    if (uri.isNotBlank()) {
                        val idx = items.indexOfFirst { it.mediaId == uri }
                        if (idx >= 0) currentIndex = idx
                    }
                    this@SpotifyPlayer.positionMs = positionMs.coerceAtLeast(0L)
                }
                "stopped" -> {
                    queueLoaded = false
                    playbackState = Player.STATE_IDLE
                    playWhenReady = false
                }
                "end_of_track" -> {
                    // engine handles next via queue; just update
                }
                "unavailable" -> {
                    playerError = PlaybackException("Track unavailable", null, PlaybackException.ERROR_CODE_REMOTE_ERROR)
                    playbackState = Player.STATE_IDLE
                    playWhenReady = false
                }
            }
            invalidateState()
        }
    }
}
