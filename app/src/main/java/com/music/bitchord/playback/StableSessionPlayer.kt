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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ForwardingTimeline
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.data.model.SPOTIFY_TRACK_PREFIX

/**
 * The one Player MediaSession sees for the life of the service. Crossfade and
 * version swaps replace [delegate] rather than `mediaSession.player`, so a
 * controller that resolves its player at a handoff boundary can never keep a
 * reference to the demoted deck.
 *
 * State is projected from the current delegate into SimpleBasePlayer's state
 * snapshot; every delegate event invalidates that snapshot so timeline,
 * metadata, commands and position remain those of the active deck.
 */
@OptIn(UnstableApi::class)
internal class StableSessionPlayer(
    initial: Player,
    looper: Looper = Looper.getMainLooper(),
    /**
     * The official Spotify playback player, when the service has one. A Spotify
     * [MediaItem] is routed to it; every other row keeps the existing local
     * Media3 delegate. The facade exposes the active queue, while the inactive
     * ExoPlayer deck is kept free of Spotify catalogue items.
     */
    private val spotify: Player? = null,
    /** Clears the inactive local deck without reporting a user queue edit. */
    private val clearLocalQueue: (Player) -> Unit = { it.clearMediaItems() },
) : SimpleBasePlayer(looper) {

    @Volatile private var delegate: Player = initial
    @Volatile private var localDelegate: Player = initial
    @Volatile private var released = false
    @Volatile private var spotifyActive = false

    /** Whether the active delegate is the official Spotify playback route. */
    val isSpotifyActive: Boolean get() = spotifyActive

    /**
     * Why playWhenReady last changed on the delegate. Controllers act on it
     * (audio focus loss, becoming noisy, end of item), so it is relayed rather
     * than every change being reported as a user request.
     */
    private var playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST

    private val relay = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            playWhenReadyReason = reason
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            // The app's shuffle lives on SessionPlayer (which reorders the
            // queue itself). Mirror it to the remote queue while it is idle.
            if (!spotifyActive) {
                spotify?.shuffleModeEnabled = shuffleModeEnabled
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            // A queue can move from one backend to the other without a new
            // setMediaItems call (autoplay, a queue tap, the next track ending).
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
                events.contains(Player.EVENT_MEDIA_METADATA_CHANGED)
            ) {
                routeTo(delegate.currentMediaItem, autoStart = true)
            }
            invalidateState()
        }
    }

    init {
        // PlaybackService restores the physical queue before it constructs the
        // MediaSession facade. Seed the Spotify deck from that queue now, or a
        // restored Spotify row has no native queue to adopt when first played.
        syncSpotifyQueueFromLocal()
        if (spotify != null && isSpotifyItem(delegate.currentMediaItem)) {
            // routeTo attaches the relay to the newly active Spotify delegate.
            routeTo(delegate.currentMediaItem, autoStart = delegate.playWhenReady)
        } else {
            delegate.addListener(relay)
        }
    }

    private fun syncSpotifyQueueFromLocal() {
        val remote = spotify ?: return
        val count = localDelegate.mediaItemCount
        if (count <= 0) return
        val queue = (0 until count).map(localDelegate::getMediaItemAt)
        val index = localDelegate.currentMediaItemIndex.takeIf { it in queue.indices } ?: 0
        remote.setMediaItems(queue, index, localDelegate.currentPosition.coerceAtLeast(0L))
        remote.repeatMode = localDelegate.repeatMode
        remote.shuffleModeEnabled = localDelegate.shuffleModeEnabled
    }

    /**
     * Moves the controller-visible facade to the new local deck. If Spotify is
     * audible, the Spotify player stays the delegate: a crossfade handoff must
     * not demote an active remote queue to a local player that never had it.
     */
    fun switchTo(next: Player) {
        if (released || next === localDelegate) return
        localDelegate.removeListener(relay)
        localDelegate = next
        if (!spotifyActive) {
            delegate.removeListener(relay)
            delegate = next
            next.addListener(relay)
            invalidateState()
        } else {
            // Never put Spotify catalogue URIs into an ExoPlayer deck. Even a
            // paused, already-prepared ExoPlayer can start loading newly assigned
            // media sources, which invokes the stream resolver for Spotify IDs.
            clearLocalQueue(next)
        }
    }

    private fun isSpotifyItem(item: MediaItem?): Boolean =
        item?.mediaId?.startsWith(SPOTIFY_TRACK_PREFIX) == true

    /**
     * Chooses the backend for [item] and hands the session to it. The inactive
     * player is paused; App Remote is disconnected there, so the official app
     * does not keep a subscription or an audio session alive for a queue the
     * listener has left.
     */
    private fun routeTo(
        item: MediaItem?,
        autoStart: Boolean = false,
        startRemoteNow: Boolean = true,
    ) {
        val remote = spotify ?: return
        val wantSpotify = isSpotifyItem(item)
        if (wantSpotify == spotifyActive) return
        val shouldPlay = delegate.playWhenReady
        val at = delegate.currentPosition.coerceAtLeast(0L)
        val targetIndex = item?.let { target ->
            (0 until localDelegate.mediaItemCount).firstOrNull {
                localDelegate.getMediaItemAt(it).mediaId == target.mediaId
            }
        }
        android.util.Log.i(
            "StableSessionPlayer",
            "route id=${item?.mediaId} spotify=$wantSpotify active=$spotifyActive index=$targetIndex play=$shouldPlay",
        )
        delegate.removeListener(relay)
        if (wantSpotify) {
            localDelegate.pause()
            // Clear rather than mirror Spotify rows into ExoPlayer. pause() does
            // not unprepare a deck that was already prepared for its prior item.
            clearLocalQueue(localDelegate)
        } else {
            (remote as? SpotifyPlayer)?.suspendForLocalPlayback()
        }
        val next = if (wantSpotify) remote else localDelegate
        delegate = next
        spotifyActive = wantSpotify
        next.addListener(relay)
        invalidateState()
        if (autoStart && shouldPlay) {
            if (wantSpotify) {
                (remote as? SpotifyPlayer)?.adoptPlayback(
                    shouldPlay = true,
                    positionMs = at,
                    startNow = startRemoteNow,
                    mediaItemIndex = targetIndex,
                )
            } else {
                next.play()
            }
        }
    }

    /**
     * Keeps the inactive backend safe for a later handoff. While local playback
     * is active, its queue is mirrored to Spotify. While Spotify is active, the
     * ExoPlayer deck is cleared rather than given catalogue URIs to resolve.
     */
    private fun mirrorToInactive(edit: (Player) -> Unit) {
        val inactive = if (spotifyActive) localDelegate else spotify ?: return
        if (inactive === delegate) return
        if (spotifyActive) {
            // The Spotify deck is authoritative while active. Keep ExoPlayer
            // empty instead of mirroring spotify:track:* items into its source.
            if (inactive.mediaItemCount > 0) clearLocalQueue(inactive)
            return
        }
        edit(inactive)
    }

    override fun getState(): State {
        if (released) return State.Builder().build()
        val p = delegate
        val timeline = p.currentTimeline
        // SimpleBasePlayer rejects a non-idle, non-ended state over an empty
        // playlist. The delegate reports a Cast/watch receiver's state while
        // the phone's queue can already be empty, so never build that pair.
        val playbackState = p.playbackState.let { state ->
            if (timeline.isEmpty && state != Player.STATE_IDLE && state != Player.STATE_ENDED) {
                Player.STATE_IDLE
            } else {
                state
            }
        }
        return State.Builder()
            .setAvailableCommands(p.availableCommands)
            .setPlayWhenReady(p.playWhenReady, playWhenReadyReason)
            .setPlaybackState(playbackState)
            .setPlaybackSuppressionReason(p.playbackSuppressionReason)
            .setPlayerError(p.playerError)
            .setRepeatMode(p.repeatMode)
            // BitChord's shuffle is a queue edit, not ExoPlayer's random
            // order. Spotify's delegate has its own flag, which must stay off
            // because the queue handed to Soloist is already in the order the
            // listener sees. Report the app's flag so notifications and
            // controllers draw the toggle correctly on either backend.
            .setShuffleModeEnabled(QueueShuffle.enabled.value)
            .setIsLoading(p.isLoading)
            .setSeekBackIncrementMs(p.seekBackIncrement)
            .setSeekForwardIncrementMs(p.seekForwardIncrement)
            .setMaxSeekToPreviousPositionMs(p.maxSeekToPreviousPosition)
            .setPlaybackParameters(p.playbackParameters)
            .setTrackSelectionParameters(p.trackSelectionParameters)
            .setAudioAttributes(p.audioAttributes)
            .setAudioSessionId(p.audioSessionId)
            .setVolume(p.volume)
            .setDeviceInfo(p.deviceInfo)
            .setDeviceVolume(p.deviceVolume)
            .setIsDeviceMuted(p.isDeviceMuted)
            .setPlaylist(
                if (timeline.isEmpty) timeline else QueueOrderTimeline(timeline),
                p.currentTracks,
                p.mediaMetadata,
            )
            .setPlaylistMetadata(p.playlistMetadata)
            .setCurrentMediaItemIndex(p.currentMediaItemIndex)
            .setContentPositionMs { delegate.currentPosition }
            .setContentBufferedPositionMs { delegate.bufferedPosition }
            .setTotalBufferedDurationMs { delegate.totalBufferedDuration }
            .build()
    }

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        // A restored queue can already be on a Spotify row when the first
        // play command arrives; choose its backend before sending that command.
        android.util.Log.i("StableSessionPlayer", "handleSetPlayWhenReady=$playWhenReady item=${delegate.currentMediaItem?.mediaId} spotifyActive=$spotifyActive")
        if (playWhenReady) routeTo(delegate.currentMediaItem)
        // play()/pause(), not the playWhenReady setter: SessionPlayer gives
        // play() a party-deferral and Cast path of its own.
        if (playWhenReady) delegate.play() else delegate.pause()
        return done()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        android.util.Log.i("StableSessionPlayer", "handlePrepare item=${delegate.currentMediaItem?.mediaId} spotifyActive=$spotifyActive")
        delegate.prepare()
        return done()
    }

    override fun handleStop(): ListenableFuture<*> {
        delegate.stop()
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        if (!released) {
            released = true
            delegate.removeListener(relay)
            delegate.release()
            // The Spotify player may be the inactive delegate at teardown.
            spotify?.takeIf { it !== delegate }?.release()
            invalidateState()
        }
        return done()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        delegate.repeatMode = repeatMode
        return done()
    }

    override fun handleSetShuffleModeEnabled(enabled: Boolean): ListenableFuture<*> {
        // App shuffle is queue reordering (QueueShuffle), not native player
        // shuffle. Reorder the active queue in place so the order the user sees
        // is the order that plays on both local and Spotify backends.
        // Guard against feedback: SessionPlayer/listener may forward the app's
        // own flag back here via `player.shuffleModeEnabled = ...`; that is
        // already-applied state, not a second toggle request.
        if (enabled == QueueShuffle.enabled.value) return done()
        QueueShuffle.toggle(this)
        invalidateState()
        return done()
    }

    override fun handleSetPlaybackParameters(parameters: PlaybackParameters): ListenableFuture<*> {
        delegate.playbackParameters = parameters
        return done()
    }

    override fun handleSetTrackSelectionParameters(parameters: TrackSelectionParameters): ListenableFuture<*> {
        delegate.trackSelectionParameters = parameters
        return done()
    }

    override fun handleSetPlaylistMetadata(metadata: MediaMetadata): ListenableFuture<*> {
        delegate.playlistMetadata = metadata
        return done()
    }

    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        delegate.volume = volume
        return done()
    }

    override fun handleSetVolume(volume: Float, flags: Int): ListenableFuture<*> {
        delegate.volume = volume
        return done()
    }

    override fun handleSetDeviceVolume(volume: Int, flags: Int): ListenableFuture<*> {
        delegate.setDeviceVolume(volume, flags)
        return done()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        delegate.increaseDeviceVolume(flags)
        return done()
    }

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        delegate.decreaseDeviceVolume(flags)
        return done()
    }

    override fun handleSetDeviceMuted(muted: Boolean, flags: Int): ListenableFuture<*> {
        delegate.setDeviceMuted(muted, flags)
        return done()
    }

    override fun handleSetAudioAttributes(
        audioAttributes: AudioAttributes,
        handleAudioFocus: Boolean,
    ): ListenableFuture<*> {
        delegate.setAudioAttributes(audioAttributes, handleAudioFocus)
        return done()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        // The row that will play decides the backend. C.INDEX_UNSET means the
        // caller asked for the first row of a fresh queue.
        android.util.Log.i(
            "StableSessionPlayer",
            "setMediaItems count=${mediaItems.size} index=$startIndex id=${mediaItems.getOrNull(if (startIndex == C.INDEX_UNSET) 0 else startIndex)?.mediaId}",
        )
        val startingItem = if (startIndex == C.INDEX_UNSET) {
            mediaItems.firstOrNull()
        } else {
            mediaItems.getOrNull(startIndex)
        }
        routeTo(startingItem)
        // Both decks carry the same list: switching later (a queue tap, an
        // autoplay row) then finds the target at the same index on either side.
        mirrorToInactive { inactive ->
            if (startIndex == C.INDEX_UNSET) {
                inactive.setMediaItems(mediaItems, /* resetPosition = */ true)
            } else {
                inactive.setMediaItems(mediaItems, startIndex, startPositionMs)
            }
        }
        // SimpleBasePlayer passes C.INDEX_UNSET for setMediaItems(items,
        // resetPosition = true). Handed to ExoPlayer as an index, that means
        // "keep the current index and position" — the opposite — and throws
        // IllegalSeekPositionException when the new list is shorter.
        if (startIndex == C.INDEX_UNSET) {
            delegate.setMediaItems(mediaItems, /* resetPosition = */ true)
        } else {
            delegate.setMediaItems(mediaItems, startIndex, startPositionMs)
        }
        return done()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        mirrorToInactive { it.addMediaItems(index, mediaItems) }
        delegate.addMediaItems(index, mediaItems)
        return done()
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        mirrorToInactive { it.moveMediaItems(fromIndex, toIndex, newIndex) }
        delegate.moveMediaItems(fromIndex, toIndex, newIndex)
        return done()
    }

    override fun handleReplaceMediaItems(
        fromIndex: Int,
        toIndex: Int,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<*> {
        mirrorToInactive { it.replaceMediaItems(fromIndex, toIndex, mediaItems) }
        delegate.replaceMediaItems(fromIndex, toIndex, mediaItems)
        return done()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        mirrorToInactive { it.removeMediaItems(fromIndex, toIndex) }
        delegate.removeMediaItems(fromIndex, toIndex)
        return done()
    }

    /**
     * SimpleBasePlayer reduces every seek-like command to an index and a
     * position. The delegate is a SessionPlayer that gives next, previous,
     * scrubbing, back/forward and default-position their own handling — the
     * party lock, Cast routing, crossfade cancel, and a "jump to a later row"
     * that is deliberately different from a plain Next — so each command is
     * handed back to the matching delegate method instead of a raw seekTo.
     */
    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        var d = delegate
        // A queue tap is a seek to an explicit index. If that row belongs to
        // the other backend, hand the session over before moving the playhead.
        if (mediaItemIndex != C.INDEX_UNSET &&
            (seekCommand == Player.COMMAND_SEEK_TO_MEDIA_ITEM ||
                seekCommand == Player.COMMAND_SEEK_TO_DEFAULT_POSITION) &&
            mediaItemIndex in 0 until d.mediaItemCount
        ) {
            // Mark the remote as wanting playback but let the seek below start
            // it on the requested row, not on whichever row it last held.
            routeTo(d.getMediaItemAt(mediaItemIndex), autoStart = true, startRemoteNow = false)
            d = delegate
        }
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT -> d.seekToNext()
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> d.seekToNextMediaItem()
            Player.COMMAND_SEEK_TO_PREVIOUS -> d.seekToPrevious()
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> d.seekToPreviousMediaItem()
            Player.COMMAND_SEEK_BACK -> d.seekBack()
            Player.COMMAND_SEEK_FORWARD -> d.seekForward()
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> d.seekTo(positionMs)
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION ->
                if (mediaItemIndex == C.INDEX_UNSET || mediaItemIndex == d.currentMediaItemIndex) {
                    d.seekToDefaultPosition()
                } else {
                    d.seekToDefaultPosition(mediaItemIndex)
                }
            else ->
                if (mediaItemIndex == C.INDEX_UNSET) d.seekTo(positionMs)
                else d.seekTo(mediaItemIndex, positionMs)
        }
        return done()
    }
}

/**
 * The delegate's timeline in queue order whatever the shuffle flag says.
 *
 * SessionPlayer reports the *app's* shuffle (which reorders the queue itself)
 * while ExoPlayer's own shuffle stays off, so play order is always queue
 * order. Left as-is, SimpleBasePlayer would resolve next/previous — and
 * BasePlayer's hasNextMediaItem() gate — through ExoPlayer's unused random
 * shuffle order whenever the app's shuffle is on, picking or refusing the
 * wrong track.
 */
@OptIn(UnstableApi::class)
internal class QueueOrderTimeline(timeline: Timeline) : ForwardingTimeline(timeline) {
    override fun getNextWindowIndex(windowIndex: Int, repeatMode: Int, shuffleModeEnabled: Boolean): Int =
        timeline.getNextWindowIndex(windowIndex, repeatMode, false)

    override fun getPreviousWindowIndex(windowIndex: Int, repeatMode: Int, shuffleModeEnabled: Boolean): Int =
        timeline.getPreviousWindowIndex(windowIndex, repeatMode, false)

    override fun getFirstWindowIndex(shuffleModeEnabled: Boolean): Int = timeline.getFirstWindowIndex(false)

    override fun getLastWindowIndex(shuffleModeEnabled: Boolean): Int = timeline.getLastWindowIndex(false)
}
