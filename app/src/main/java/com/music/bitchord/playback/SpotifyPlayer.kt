/*
 * Copyright (C) 2026 BitChord Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.music.bitchord.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AdPlaybackState
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX
import com.music.bitchord.data.spotify.SpotifyWebApi
import com.spotify.protocol.types.Repeat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * A Media3 player whose audio is owned by the official Spotify app.
 *
 * It carries the same queue the local ExoPlayer would carry, but never resolves
 * or decodes a Spotify URI itself. Commands go to Spotify App Remote while it
 * is available, and to the Web API Connect player as a fallback. A missing
 * Premium account, a signed-out session, or no active device becomes a Media3
 * [PlaybackException] on this player — never a silent local "play" of a song
 * with no audio.
 *
 * [SpotifyRemoteController] is connected only when a Spotify track is actually
 * played. It is released again when the session moves back to local playback.
 */
@OptIn(UnstableApi::class)
internal class SpotifyPlayer(
    private val scope: CoroutineScope,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private enum class Backend { NONE, APP_REMOTE, WEB }

    private val commands: Player.Commands = Player.Commands.Builder()
        .add(Player.COMMAND_PLAY_PAUSE)
        .add(Player.COMMAND_PREPARE)
        .add(Player.COMMAND_STOP)
        .add(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
        .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS)
        .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_NEXT)
        .add(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_BACK)
        .add(Player.COMMAND_SEEK_FORWARD)
        .add(Player.COMMAND_SET_SHUFFLE_MODE)
        .add(Player.COMMAND_SET_REPEAT_MODE)
        .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
        .add(Player.COMMAND_GET_TIMELINE)
        .add(Player.COMMAND_GET_METADATA)
        .add(Player.COMMAND_SET_PLAYLIST_METADATA)
        .add(Player.COMMAND_CHANGE_MEDIA_ITEMS)
        .add(Player.COMMAND_GET_VOLUME)
        .add(Player.COMMAND_SET_VOLUME)
        .build()

    @Volatile private var items: List<MediaItem> = emptyList()
    @Volatile private var currentIndex = 0
    @Volatile private var pendingPositionMs = 0L
    @Volatile private var positionMs = 0L
    @Volatile private var durationMs = C.TIME_UNSET
    @Volatile private var playWhenReady = false
    @Volatile private var wasPlayWhenReady = false
    @Volatile private var isBuffering = false
    @Volatile private var repeatMode = Player.REPEAT_MODE_OFF
    @Volatile private var shuffleModeEnabled = false
    @Volatile private var deviceVolume = 1f
    @Volatile private var backend = Backend.NONE
    @Volatile private var lastStartedIndex = C.INDEX_UNSET
    @Volatile private var error: PlaybackException? = null
    @Volatile private var playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
    /** False until Spotify reports the row BitChord actually asked it to play. */
    @Volatile private var confirmedStart = false

    private var startJob: Job? = null
    private var pollJob: Job? = null
    private var remoteJob: Job? = null
    private var closed = false

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun getState(): State {
        if (closed) return State.Builder().build()
        val count = items.size
        val index = if (count == 0) C.INDEX_UNSET else currentIndex.coerceIn(0, count - 1)
        val timeline = SpotifyTimeline(items, index, durationMs)
        val playing = playWhenReady && backend != Backend.NONE && !isBuffering && error == null
        val playbackState = when {
            error != null -> Player.STATE_IDLE
            isBuffering -> Player.STATE_BUFFERING
            backend != Backend.NONE -> Player.STATE_READY
            else -> Player.STATE_IDLE
        }
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, playWhenReadyReason)
            .setPlaybackState(playbackState)
            .setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setPlayerError(error)
            .setIsLoading(isBuffering)
            .setRepeatMode(repeatMode)
            .setShuffleModeEnabled(shuffleModeEnabled)
            .setSeekBackIncrementMs(5_000L)
            .setSeekForwardIncrementMs(15_000L)
            .setMaxSeekToPreviousPositionMs(3_000L)
            .setVolume(deviceVolume)
            .setDeviceInfo(
                DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
                    .setMinVolume(0)
                    .setMaxVolume(100)
                    .build(),
            )
            .setDeviceVolume((deviceVolume * 100).roundToInt())
            .setIsDeviceMuted(false)
            .setPlaylist(timeline, androidx.media3.common.Tracks.EMPTY, null)
            .setCurrentMediaItemIndex(index)
            .setContentPositionMs(
                PositionSupplier.getExtrapolating(positionMs.coerceAtLeast(0L), if (playing) 1f else 0f),
            )
            .setContentBufferedPositionMs(PositionSupplier.getExtrapolating(positionMs.coerceAtLeast(0L), 0f))
            .setTotalBufferedDurationMs(PositionSupplier.ZERO)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (closed) return done()
        val previous = this.playWhenReady
        this.playWhenReady = playWhenReady
        wasPlayWhenReady = previous
        invalidateState()
        if (playWhenReady == previous) return done()
        if (!playWhenReady) {
            startJob?.cancel()
            startJob = scope.launch { pauseCurrent() }
            return done()
        }
        startJob?.cancel()
        startJob = scope.launch {
            // A transport play after a pause is a resume, not a new queue start.
            if (backend != Backend.NONE && lastStartedIndex == currentIndex) {
                resumeCurrent()
            } else {
                startCurrent()
            }
        }
        return done()
    }

    override fun handlePrepare(): ListenableFuture<*> = done()

    override fun handleStop(): ListenableFuture<*> {
        playWhenReady = false
        wasPlayWhenReady = false
        startJob?.cancel()
        startJob = scope.launch { pauseCurrent() }
        invalidateState()
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        close()
        return done()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        this.repeatMode = repeatMode
        invalidateState()
        scope.launch {
            try {
                when (backend) {
                    Backend.APP_REMOTE -> SpotifyRemoteController.setRepeat(
                        when (repeatMode) {
                            Player.REPEAT_MODE_ONE -> Repeat.ONE
                            Player.REPEAT_MODE_ALL -> Repeat.ALL
                            else -> Repeat.OFF
                        },
                    )
                    Backend.WEB -> SpotifyWebApi.setRepeat(
                        when (repeatMode) {
                            Player.REPEAT_MODE_ONE -> "track"
                            Player.REPEAT_MODE_ALL -> "context"
                            else -> "off"
                        },
                        activeDeviceId(),
                    )
                    Backend.NONE -> Unit
                }
            } catch (error: Throwable) {
                fail(readableError(error))
            }
        }
        return done()
    }

    override fun handleSetShuffleModeEnabled(enabled: Boolean): ListenableFuture<*> {
        shuffleModeEnabled = enabled
        invalidateState()
        scope.launch {
            try {
                when (backend) {
                    Backend.APP_REMOTE -> SpotifyRemoteController.setShuffle(enabled)
                    Backend.WEB -> SpotifyWebApi.setShuffle(enabled, activeDeviceId())
                    Backend.NONE -> Unit
                }
            } catch (error: Throwable) {
                fail(readableError(error))
            }
        }
        return done()
    }

    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        deviceVolume = volume.coerceIn(0f, 1f)
        invalidateState()
        // App Remote 0.8.0 has no public volume setter; the Web API player can
        // still address the active Connect device. Best effort only.
        scope.launch {
            runCatching { SpotifyWebApi.setVolume((deviceVolume * 100).roundToInt()) }
        }
        return done()
    }

    override fun handleSetVolume(volume: Float, flags: Int): ListenableFuture<*> =
        handleSetVolume(volume)

    override fun handleSetPlaylistMetadata(metadata: MediaMetadata): ListenableFuture<*> = done()

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        items = mediaItems
        currentIndex = if (mediaItems.isEmpty()) {
            C.INDEX_UNSET
        } else if (startIndex == C.INDEX_UNSET) {
            0
        } else {
            startIndex.coerceIn(0, mediaItems.lastIndex)
        }
        pendingPositionMs = startPositionMs.coerceAtLeast(0L)
        positionMs = pendingPositionMs
        durationMs = C.TIME_UNSET
        lastStartedIndex = C.INDEX_UNSET
        error = null
        confirmedStart = false
        invalidateState()
        return done()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        if (mediaItems.isEmpty()) return done()
        val at = if (index == C.INDEX_UNSET) items.size else index.coerceIn(0, items.size)
        items = items.toMutableList().also { it.addAll(at, mediaItems) }
        if (at <= currentIndex) currentIndex += mediaItems.size
        invalidateState()
        return done()
    }

    override fun handleMoveMediaItems(
        fromIndex: Int,
        toIndex: Int,
        newIndex: Int,
    ): ListenableFuture<*> {
        if (fromIndex !in items.indices || toIndex !in items.indices) return done()
        items = items.toMutableList().also { moveRange(it, fromIndex, toIndex, newIndex.coerceIn(0, it.size)) }
        invalidateState()
        return done()
    }

    override fun handleReplaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<*> {
        if (fromIndex !in items.indices || toIndex !in items.indices) return done()
        items = items.toMutableList().also { it.subList(fromIndex, toIndex + 1).clear(); it.addAll(fromIndex, mediaItems) }
        currentIndex = if (items.isEmpty()) C.INDEX_UNSET else currentIndex.coerceIn(0, items.lastIndex)
        invalidateState()
        return done()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        if (fromIndex !in items.indices || toIndex !in items.indices || toIndex < fromIndex) return done()
        items = items.toMutableList().also { it.subList(fromIndex, toIndex + 1).clear() }
        currentIndex = if (items.isEmpty()) C.INDEX_UNSET else currentIndex.coerceIn(0, items.lastIndex)
        invalidateState()
        return done()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        requestedPositionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        // Media3 has already resolved next/previous/default into an index and a
        // target position; seekBack/seekForward likewise arrive with the final
        // position. Do not apply an increment a second time.
        val resolvedIndex = if (mediaItemIndex in items.indices) mediaItemIndex else currentIndex
        val changedIndex = resolvedIndex != currentIndex
        if (changedIndex) {
            currentIndex = resolvedIndex
            pendingPositionMs = 0L
            lastStartedIndex = C.INDEX_UNSET
        }
        val startsAtBeginning = seekCommand == Player.COMMAND_SEEK_TO_DEFAULT_POSITION ||
            seekCommand == Player.COMMAND_SEEK_TO_NEXT ||
            seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
            seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS ||
            seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        val targetPosition = if (startsAtBeginning || requestedPositionMs == C.TIME_UNSET) {
            0L
        } else {
            requestedPositionMs.coerceAtLeast(0L)
        }
        positionMs = targetPosition
        pendingPositionMs = targetPosition
        invalidateState()
        scope.launch {
            try {
                if (!changedIndex) {
                    // A seek inside the current row can use the transport's
                    // seek call. Moving to another row must play that row's URI.
                    when (backend) {
                        Backend.APP_REMOTE -> SpotifyRemoteController.seekTo(targetPosition)
                        Backend.WEB -> SpotifyWebApi.seek(targetPosition, activeDeviceId())
                        Backend.NONE -> Unit
                    }
                }
                if (playWhenReady && (changedIndex || backend == Backend.NONE)) startCurrent()
            } catch (error: Throwable) {
                fail(readableError(error))
            }
        }
        return done()
    }

    /**
     * Called when the facade hands an already-playing queue to this player
     * because playback crossed into a Spotify row without a new play command.
     */
    fun adoptPlayback(shouldPlay: Boolean, positionMs: Long, startNow: Boolean = true) {
        if (closed) return
        this.playWhenReady = shouldPlay
        this.wasPlayWhenReady = !shouldPlay
        this.positionMs = positionMs.coerceAtLeast(0L)
        this.pendingPositionMs = this.positionMs
        invalidateState()
        if (shouldPlay && startNow) {
            startJob?.cancel()
            startJob = scope.launch { startCurrent() }
        }
    }

    /** Pauses Spotify and lets App Remote go; called when the queue returns to local audio. */
    fun suspendForLocalPlayback() {
        playWhenReady = false
        wasPlayWhenReady = false
        isBuffering = false
        error = null
        confirmedStart = false
        cancelRemoteObservation()
        startJob?.cancel()
        pollJob?.cancel()
        startJob = scope.launch {
            runCatching { pauseCurrent() }
            SpotifyRemoteController.disconnect()
            backend = Backend.NONE
            lastStartedIndex = C.INDEX_UNSET
            invalidateState()
        }
    }

    /** Releases subscriptions and the App Remote connection on service teardown. */
    fun close() {
        if (closed) return
        closed = true
        confirmedStart = false
        cancelRemoteObservation()
        startJob?.cancel()
        pollJob?.cancel()
        // Synchronous: the service calls this while tearing down, when its
        // coroutine scope may already be cancelled.
        SpotifyRemoteController.disconnect()
    }

    private fun cancelRemoteObservation() {
        remoteJob?.cancel()
        remoteJob = null
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun activeDeviceId(): String? = try {
        SpotifyWebApi.playbackState()?.device?.id
    } catch (_: Throwable) {
        null
    }

    private suspend fun pauseCurrent() {
        try {
            when (backend) {
                Backend.APP_REMOTE -> if (SpotifyRemoteController.isConnected) SpotifyRemoteController.pause()
                Backend.WEB -> SpotifyWebApi.pause(activeDeviceId())
                Backend.NONE -> Unit
            }
        } catch (error: Throwable) {
            fail(readableError(error))
        }
    }

    private suspend fun resumeCurrent() {
        try {
            when (backend) {
                Backend.APP_REMOTE -> if (SpotifyRemoteController.isConnected) SpotifyRemoteController.resume()
                Backend.WEB -> {
                    SpotifyWebApi.resume(activeDeviceId())
                    pollWebPlayer()
                }
                Backend.NONE -> startCurrent()
            }
        } catch (error: Throwable) {
            fail(readableError(error))
        }
    }

    /**
     * Sends the current item (and the other Spotify rows in the queue) to the
     * official client. App Remote is tried first; Web API Connect is the
     * fallback when it cannot be used. Both are real Spotify playback paths.
     */
    private suspend fun startCurrent() {
        val item = items.getOrNull(currentIndex)
        val uri = item?.mediaId.orEmpty()
        if (!uri.startsWith(SPOTIFY_TRACK_PREFIX)) {
            fail("This row is not a Spotify track; Spotify playback cannot play it.")
            return
        }
        val uris = items.mapNotNull { it.mediaId.takeIf { id -> id.startsWith(SPOTIFY_TRACK_PREFIX) } }
        val uriIndex = uris.indexOf(uri).coerceAtLeast(0)
        val startPosition = pendingPositionMs
        isBuffering = true
        error = null
        confirmedStart = false
        invalidateState()
        try {
            if (connectAppRemoteIfPossible()) {
                SpotifyRemoteController.playUris(uris, uriIndex)
                if (startPosition > 0L) SpotifyRemoteController.seekTo(startPosition)
                backend = Backend.APP_REMOTE
                lastStartedIndex = currentIndex
                pendingPositionMs = 0L
                observeRemotePlayerState()
            } else {
                startViaWeb(uris, uriIndex, startPosition)
            }
            applyTransportOptions()
            isBuffering = false
            invalidateState()
        } catch (error: Throwable) {
            // App Remote can connect and then fail on a command (for example on
            // an account without offline rights). The Connect player is still a
            // supported route, so try it before surfacing an error. Never leave
            // both backends playing: stop the app before handing over.
            runCatching {
                if (SpotifyRemoteController.isConnected) SpotifyRemoteController.pause()
                SpotifyRemoteController.disconnect()
            }
            cancelRemoteObservation()
            try {
                startViaWeb(uris, uriIndex, startPosition)
                applyTransportOptions()
                isBuffering = false
                invalidateState()
            } catch (webError: Throwable) {
                fail(readableError(webError))
            }
        }
    }

    /** Pushes the queue's shuffle/repeat settings to whichever backend just started. */
    private suspend fun applyTransportOptions() {
        try {
            when (backend) {
                Backend.APP_REMOTE -> {
                    SpotifyRemoteController.setShuffle(shuffleModeEnabled)
                    SpotifyRemoteController.setRepeat(
                        when (repeatMode) {
                            Player.REPEAT_MODE_ONE -> Repeat.ONE
                            Player.REPEAT_MODE_ALL -> Repeat.ALL
                            else -> Repeat.OFF
                        },
                    )
                }
                Backend.WEB -> {
                    SpotifyWebApi.setShuffle(shuffleModeEnabled, activeDeviceId())
                    SpotifyWebApi.setRepeat(
                        when (repeatMode) {
                            Player.REPEAT_MODE_ONE -> "track"
                            Player.REPEAT_MODE_ALL -> "context"
                            else -> "off"
                        },
                        activeDeviceId(),
                    )
                }
                Backend.NONE -> Unit
            }
        } catch (_: Throwable) {
            // An option failing must not tear down working audio; the next
            // explicit shuffle/repeat command can retry it.
        }
    }

    /** Connects App Remote on demand; never called at application start. */
    private suspend fun connectAppRemoteIfPossible(): Boolean {
        if (SpotifyRemoteController.isConnected) return true
        if (SpotifyRemoteController.state.value !is SpotifyRemoteController.State.Connecting) {
            try {
                SpotifyRemoteController.connect()
            } catch (_: Throwable) {
                runCatching { SpotifyRemoteController.disconnect() }
                return false
            }
        }
        val outcome = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            SpotifyRemoteController.state.first { state ->
                state is SpotifyRemoteController.State.Connected ||
                    state is SpotifyRemoteController.State.Failed
            }
        }
        if (outcome !is SpotifyRemoteController.State.Connected) {
            // A late callback must not connect App Remote while Web playback
            // is already running.
            runCatching { SpotifyRemoteController.disconnect() }
            return false
        }
        return true
    }

    private suspend fun startViaWeb(uris: List<String>, startIndex: Int, positionMs: Long) {
        val snapshot = SpotifyWebApi.playbackState()
        val active = snapshot?.device?.takeIf { it.id != null && !it.isRestricted }
        val deviceId = active?.id
            ?: SpotifyWebApi.devices().firstOrNull { it.id != null && !it.isRestricted }?.id
            ?: throw IllegalStateException(
                "No active Spotify device. Open Spotify or a Connect speaker, then try again.",
            )
        if (snapshot?.device?.id != deviceId) SpotifyWebApi.transferPlayback(deviceId, play = false)
        // /me/player/play accepts at most 100 URIs. Rotate to the chosen row so
        // the one the listener tapped is first, then take the window Spotify
        // will accept; the rest of the BitChord queue is not silently changed.
        val window = (uris.drop(startIndex) + uris.take(startIndex)).take(MAX_WEB_URIS)
        SpotifyWebApi.play(
            uris = window,
            deviceId = deviceId,
            positionMs = positionMs.takeIf { it > 0L },
        )
        backend = Backend.WEB
        lastStartedIndex = currentIndex
        pendingPositionMs = 0L
        confirmedStart = false
        // The snapshot was read before the play command and may describe the
        // previous track. Let the first poll apply authoritative state instead.
        durationMs = C.TIME_UNSET
        pollWebPlayer()
    }

    private fun observeRemotePlayerState() {
        if (remoteJob?.isActive == true) return
        val flow: StateFlow<RemotePlayerState?> = try {
            SpotifyRemoteController.subscribeToPlayerState()
        } catch (_: Throwable) {
            return
        }
        remoteJob = scope.launch {
            flow.collect { snapshot ->
                if (backend == Backend.APP_REMOTE && snapshot != null) applyRemoteState(snapshot)
            }
        }
    }

    private fun applyRemoteState(snapshot: RemotePlayerState) {
        val index = items.indexOfFirst { it.mediaId == snapshot.trackUri }
        // Ignore a snapshot from before the play command or from a track the
        // listener changed inside Spotify: it is not this BitChord queue.
        if (index < 0) return
        if (!confirmedStart) {
            if (snapshot.trackUri != items.getOrNull(currentIndex)?.mediaId) return
            confirmedStart = true
        }
        currentIndex = index
        positionMs = snapshot.positionMs.coerceAtLeast(0L)
        durationMs = snapshot.durationMs.takeIf { it > 0L } ?: C.TIME_UNSET
        repeatMode = when (snapshot.repeat) {
            Repeat.ONE -> Player.REPEAT_MODE_ONE
            Repeat.ALL -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        shuffleModeEnabled = snapshot.shuffle
        // An external pause is authoritative. An external resume is not: a
        // snapshot can race our own pause command, so the listener has to press
        // play in BitChord to take control back.
        if (snapshot.isPaused && playWhenReady) {
            playWhenReady = false
            playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
        }
        backend = Backend.APP_REMOTE
        isBuffering = false
        invalidateState()
    }

    private fun pollWebPlayer() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && backend == Backend.WEB && playWhenReady) {
                delay(WEB_POLL_MS)
                try {
                    val snapshot = SpotifyWebApi.playbackState()
                    if (snapshot == null) break
                    applyWebState(snapshot)
                } catch (error: Throwable) {
                    fail(readableError(error))
                    break
                }
            }
        }
    }

    private fun applyWebState(snapshot: com.music.bitchord.data.spotify.SpotifyPlaybackState) {
        val uri = snapshot.currentlyPlaying?.uri.orEmpty()
        val index = items.indexOfFirst { it.mediaId == uri }
        if (index < 0) return
        if (!confirmedStart) {
            if (uri != items.getOrNull(currentIndex)?.mediaId) return
            confirmedStart = true
        }
        currentIndex = index
        positionMs = snapshot.progressMs.coerceAtLeast(0L)
        durationMs = snapshot.durationMs.takeIf { it > 0L } ?: C.TIME_UNSET
        repeatMode = when (snapshot.repeatState) {
            "track" -> Player.REPEAT_MODE_ONE
            "context" -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        shuffleModeEnabled = snapshot.shuffleState
        if (!snapshot.isPlaying && playWhenReady) {
            playWhenReady = false
            playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
        }
        invalidateState()
    }

    private fun fail(message: String) {
        val wasRemote = backend == Backend.APP_REMOTE
        error = PlaybackException(message, null, PlaybackException.ERROR_CODE_REMOTE_ERROR)
        playWhenReady = false
        wasPlayWhenReady = false
        isBuffering = false
        backend = Backend.NONE
        confirmedStart = false
        invalidateState()
        if (wasRemote) {
            scope.launch { runCatching { SpotifyRemoteController.pause() } }
        }
    }

    private fun readableError(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("not signed in") || message.contains("401") ->
                "Spotify is not signed in. Sign in from the Spotify page and try again."
            message.contains("403") || message.contains("Premium") ->
                "Spotify Connect needs a Premium account with playback permission."
            message.contains("404") || message.contains("No active Spotify device") ->
                "No active Spotify device. Open Spotify or a Connect speaker, then try again."
            message.isNotBlank() && message.length <= 160 -> message
            else -> "Spotify playback could not start. Check the Spotify app and your connection."
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 6_000L
        const val WEB_POLL_MS = 1_000L
        const val MAX_WEB_URIS = 100

        fun moveRange(list: MutableList<MediaItem>, from: Int, to: Int, newIndex: Int) {
            val block = ArrayList<MediaItem>()
            for (i in from..to) block += list[i]
            for (i in from..to) list.removeAt(from)
            val target = newIndex.coerceIn(0, list.size)
            list.addAll(target, block)
        }
    }
}

/** A queue timeline whose windows carry the runtime Spotify just reported. */
@OptIn(UnstableApi::class)
private class SpotifyTimeline(
    private val items: List<MediaItem>,
    private val currentIndex: Int,
    private val currentDurationMs: Long,
) : Timeline() {

    private fun durationUs(index: Int): Long =
        if (index == currentIndex && currentDurationMs > 0L) {
            TimeUnit.MILLISECONDS.toMicros(currentDurationMs)
        } else {
            C.TIME_UNSET
        }

    override fun getWindowCount(): Int = items.size

    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
        window.set(
            windowIndex,
            items[windowIndex],
            /* manifest= */ null,
            C.TIME_UNSET,
            C.TIME_UNSET,
            C.TIME_UNSET,
            /* isSeekable= */ true,
            /* isDynamic= */ false,
            /* liveConfiguration= */ null,
            /* defaultPositionUs= */ 0L,
            durationUs(windowIndex),
            windowIndex,
            windowIndex,
            /* positionInFirstPeriodUs= */ 0L,
        )

    override fun getPeriodCount(): Int = items.size

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
        period.set(
            /* id= */ periodIndex,
            /* uid= */ periodIndex,
            periodIndex,
            durationUs(periodIndex),
            /* positionInWindowUs= */ 0L,
            AdPlaybackState.NONE,
            /* isPlaceholder= */ false,
        )

    override fun getIndexOfPeriod(uid: Any): Int = if (uid is Int && uid in items.indices) uid else C.INDEX_UNSET

    override fun getUidOfPeriod(periodIndex: Int): Any = periodIndex
}
