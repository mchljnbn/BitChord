package com.music.bitchord.playback

import android.content.Context
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.android.appremote.api.error.AuthenticationFailedException
import com.spotify.android.appremote.api.error.CouldNotFindSpotifyApp
import com.spotify.android.appremote.api.error.NotLoggedInException
import com.spotify.android.appremote.api.error.OfflineModeException
import com.spotify.android.appremote.api.error.SpotifyConnectionTerminatedException
import com.spotify.android.appremote.api.error.SpotifyDisconnectedException
import com.spotify.android.appremote.api.error.SpotifyRemoteServiceException
import com.spotify.android.appremote.api.error.UnsupportedFeatureVersionException
import com.spotify.android.appremote.api.error.UserNotAuthorizedException
import com.spotify.protocol.client.CallResult
import com.spotify.protocol.client.Subscription
import com.spotify.protocol.types.PlayerState
import com.spotify.protocol.types.Repeat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val NOT_CONNECTED = "Spotify App Remote is not connected"

/**
 * A small, immutable snapshot of what the official Spotify app is playing.
 *
 * Values come from App Remote's [PlayerState]; this controller does not own an
 * audio pipeline of its own.
 */
data class RemotePlayerState(
    val trackUri: String,
    val trackName: String,
    val artistName: String,
    val isPaused: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val shuffle: Boolean,
    val repeat: Int,
)

/** Marks an integer accepted by [SpotifyRemoteController.setRepeat]. */
@Retention(AnnotationRetention.SOURCE)
annotation class RepeatMode

/**
 * Spotify Connect information, when a public App Remote API can provide it.
 *
 * Version 0.8.0 of the official SDK has no public getter for the active Connect
 * device, so [SpotifyRemoteController.getConnectState] currently returns null
 * instead of guessing from private endpoints.
 */
data class RemoteConnectState(
    val deviceName: String? = null,
    val isActiveOnThisDevice: Boolean? = null,
    val volume: Float? = null,
)

/**
 * Controls the official Spotify app installed on this device through the
 * official Spotify Android App Remote SDK (version 0.8.0 API).
 *
 * App Remote sends commands to that app, which performs playback. BitChord
 * does not decode, proxy, or otherwise handle Spotify audio itself. This is
 * the public SDK channel and must not be confused with private Spotify
 * streaming endpoints, keymaster/client secrets, or the unrelated Spotify Web
 * API player. No access tokens are held here: the app's own OAuth/PKCE session
 * in `SpotifySession` stays separate from this local connection.
 *
 * Only an application [Context] is retained; callers may pass an Activity.
 */
object SpotifyRemoteController {

    /** Connection lifecycle exposed to the rest of the app. */
    sealed interface State {
        data object Disconnected : State
        data object Connecting : State
        data object Connected : State
        data class Failed(val message: String) : State
    }

    private val lock = Any()

    private val _state = MutableStateFlow<State>(State.Disconnected)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _playerState = MutableStateFlow<RemotePlayerState?>(null)

    /** Latest player-state events, or null before the first event / after disconnect. */
    val playerState: StateFlow<RemotePlayerState?> = _playerState.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var clientId: String? = null

    @Volatile
    private var redirectUri: String? = null

    @Volatile
    private var appRemote: SpotifyAppRemote? = null

    private var generation = 0
    private var playerStateSubscription: Subscription<PlayerState>? = null

    val isConnected: Boolean get() = appRemote?.isConnected == true && _state.value is State.Connected

    /**
     * Prepares the local connection. Safe to call repeatedly; later values
     * replace earlier ones. [context] is reduced to its application context so
     * no Activity is retained. [redirectUri] is the same registered redirect
     * used by the app's own OAuth/PKCE sign-in.
     */
    fun init(context: Context, clientId: String, redirectUri: String) {
        val applicationContext = context.applicationContext
        synchronized(lock) {
            appContext = applicationContext
            this.clientId = clientId
            this.redirectUri = redirectUri
        }
    }

    /**
     * Starts an App Remote connection. Authorization UI inside the Spotify app
     * is disabled because BitChord already has its own sign-in flow.
     *
     * The result arrives through [state]; callbacks from an older connection
     * attempt are ignored.
     */
    fun connect() {
        val (context, params, attempt) = synchronized(lock) {
            val ctx = appContext
                ?: error("SpotifyRemoteController.init(context, clientId, redirectUri) must be called first")
            val id = clientId?.takeIf { it.isNotBlank() }
                ?: error("A Spotify Client ID is required to connect App Remote")
            val redirect = redirectUri?.takeIf { it.isNotBlank() }
                ?: error("A Spotify redirect URI is required to connect App Remote")
            generation++
            appRemote = null
            cancelPlayerStateSubscriptionLocked()
            _state.value = State.Connecting
            Triple(
                ctx,
                ConnectionParams.Builder(id)
                    .setRedirectUri(redirect)
                    .showAuthView(false)
                    .build(),
                generation,
            )
        }
        try {
            SpotifyAppRemote.connect(context, params, object : Connector.ConnectionListener {
                override fun onConnected(remote: SpotifyAppRemote) {
                    onConnected(attempt, remote)
                }

                override fun onFailure(error: Throwable) {
                    onConnectionFailed(attempt, error)
                }
            })
        } catch (error: Throwable) {
            onConnectionFailed(attempt, error)
        }
    }

    /** Disconnects and releases the App Remote subscription and local state. */
    fun disconnect() {
        val remote = synchronized(lock) {
            generation++
            val current = appRemote
            appRemote = null
            cancelPlayerStateSubscriptionLocked()
            _state.value = State.Disconnected
            current
        }
        if (remote != null) {
            runCatching { SpotifyAppRemote.disconnect(remote) }
        }
    }

    /**
     * Encapsulated access for integration code that needs the raw SDK object.
     * Returns null unless the connection is live; prefer the wrappers below.
     */
    fun api(): SpotifyAppRemote? = appRemote?.takeIf { it.isConnected }

    /** Plays a Spotify track, album, artist, or playlist URI. */
    suspend fun play(trackOrContextUri: String) {
        require(trackOrContextUri.isNotBlank()) { "Spotify URI must not be blank" }
        awaitCall(requireRemote().playerApi.play(trackOrContextUri))
    }

    /**
     * Plays [uris] starting at [startIndex] through the official `play` and
     * `queue` calls. App Remote 0.8.0 has no "play a list at index" call, so
     * the list is rotated: `uris[startIndex]` plays first and every other URI
     * is queued after it in order. Queue support is defined for track URIs.
     */
    suspend fun playUris(uris: List<String>, startIndex: Int = 0) {
        require(uris.isNotEmpty()) { "At least one Spotify URI is required" }
        require(startIndex in uris.indices) { "startIndex is outside the URI list" }
        val ordered = uris.drop(startIndex) + uris.take(startIndex)
        val player = requireRemote().playerApi
        awaitCall(player.play(ordered.first()))
        for (uri in ordered.drop(1)) {
            awaitCall(player.queue(uri))
        }
    }

    suspend fun pause() {
        awaitCall(requireRemote().playerApi.pause())
    }

    suspend fun resume() {
        awaitCall(requireRemote().playerApi.resume())
    }

    suspend fun skipNext() {
        awaitCall(requireRemote().playerApi.skipNext())
    }

    suspend fun skipPrevious() {
        awaitCall(requireRemote().playerApi.skipPrevious())
    }

    suspend fun seekTo(positionMs: Long) {
        awaitCall(requireRemote().playerApi.seekTo(positionMs))
    }

    suspend fun setShuffle(enabled: Boolean) {
        awaitCall(requireRemote().playerApi.setShuffle(enabled))
    }

    /**
     * Sets the repeat mode. Accepted values are the App Remote constants
     * [Repeat.OFF] (0), [Repeat.ONE] (1), and [Repeat.ALL] (2); other values
     * are rejected before a command is sent.
     */
    suspend fun setRepeat(repeatMode: Int) {
        val mode = when (repeatMode) {
            Repeat.OFF -> Repeat.OFF
            Repeat.ONE -> Repeat.ONE
            Repeat.ALL -> Repeat.ALL
            else -> throw IllegalArgumentException(
                "repeatMode must be Repeat.OFF (0), Repeat.ONE (1), or Repeat.ALL (2)",
            )
        }
        awaitCall(requireRemote().playerApi.setRepeat(mode))
    }

    /** Reads a one-shot player snapshot from the official App Remote API. */
    suspend fun getPlayerState(): RemotePlayerState =
        awaitCall(requireRemote().playerApi.getPlayerState()).toRemote()

    /**
     * Spotify Connect device state. The public 0.8.0 SDK exposes Connect
     * volume actions and a volume subscription, but no device-state getter, so
     * this returns null rather than inventing data. [getSpotifyConnectState]
     * is an alias for callers using the Web API naming.
     */
    suspend fun getConnectState(): RemoteConnectState? {
        requireRemote()
        return null
    }

    suspend fun getSpotifyConnectState(): RemoteConnectState? = getConnectState()

    /**
     * Starts (or reuses) the official player-state subscription and returns
     * its StateFlow. Calling again cancels any previous subscription first.
     * [disconnect] and connection failure always cancel it as well.
     */
    fun subscribeToPlayerState(): StateFlow<RemotePlayerState?> = synchronized(lock) {
        val remote = appRemote?.takeIf { isConnected }
            ?: throw IllegalStateException(NOT_CONNECTED)
        if (playerStateSubscription?.isCanceled == false) {
            return@synchronized _playerState.asStateFlow()
        }
        cancelPlayerStateSubscriptionLocked()

        val subscription: Subscription<PlayerState> = remote.playerApi.subscribeToPlayerState()
        subscription.setEventCallback { state -> _playerState.value = state.toRemote() }
        subscription.setLifecycleCallback(object : Subscription.LifecycleCallback {
            override fun onStart() = Unit
            override fun onStop() = synchronized(lock) {
                if (playerStateSubscription === subscription) {
                    playerStateSubscription = null
                    _playerState.value = null
                }
            }
        })
        subscription.setErrorCallback { _ ->
            synchronized(lock) {
                if (playerStateSubscription === subscription) {
                    playerStateSubscription = null
                    if (!subscription.isCanceled) runCatching { subscription.cancel() }
                    _playerState.value = null
                }
            }
        }
        playerStateSubscription = subscription
        _playerState.asStateFlow()
    }

    private fun requireRemote(): SpotifyAppRemote =
        appRemote?.takeIf { isConnected } ?: throw IllegalStateException(NOT_CONNECTED)

    private fun onConnected(attempt: Int, remote: SpotifyAppRemote) {
        val accepted = synchronized(lock) {
            if (attempt != generation) return@synchronized false
            appRemote = remote
            _state.value = State.Connected
            true
        }
        if (!accepted) {
            runCatching { SpotifyAppRemote.disconnect(remote) }
        }
    }

    private fun onConnectionFailed(attempt: Int, error: Throwable) {
        synchronized(lock) {
            if (attempt != generation) return@synchronized
            appRemote = null
            cancelPlayerStateSubscriptionLocked()
            _state.value = State.Failed(readableConnectionError(error))
        }
    }

    /** Must be called while holding [lock]. */
    private fun cancelPlayerStateSubscriptionLocked() {
        playerStateSubscription?.let { subscription ->
            playerStateSubscription = null
            if (!subscription.isCanceled) {
                runCatching { subscription.cancel() }
            }
        }
        _playerState.value = null
    }

    private suspend fun <T : Any> awaitCall(call: CallResult<T>): T =
        suspendCancellableCoroutine { continuation ->
            call.setResultCallback { value ->
                if (continuation.isActive) continuation.resume(value)
            }.setErrorCallback { error ->
                if (continuation.isActive) continuation.resumeWithException(error)
            }
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
        }

    private fun PlayerState.toRemote(): RemotePlayerState {
        val track = this.track
        val options = playbackOptions
        return RemotePlayerState(
            trackUri = track?.uri.orEmpty(),
            trackName = track?.name.orEmpty(),
            artistName = track?.artist?.name.orEmpty(),
            isPaused = isPaused,
            positionMs = playbackPosition,
            durationMs = track?.duration ?: 0L,
            shuffle = options?.isShuffling == true,
            repeat = when (options?.repeatMode) {
                Repeat.ONE -> Repeat.ONE
                Repeat.ALL -> Repeat.ALL
                else -> Repeat.OFF
            },
        )
    }

    /** Maps known SDK failures to readable text; never echoes tokens or raw error text. */
    private fun readableConnectionError(error: Throwable): String = when (error) {
        is CouldNotFindSpotifyApp ->
            "Spotify is not installed or does not support App Remote."
        is NotLoggedInException ->
            "Spotify is signed out on this device. Open Spotify and sign in."
        is AuthenticationFailedException ->
            "Spotify App Remote authentication failed. Check the Client ID and redirect URI."
        is UserNotAuthorizedException ->
            "Spotify did not authorize App Remote control for this app."
        is OfflineModeException ->
            "Spotify is offline, so App Remote cannot connect."
        is SpotifyConnectionTerminatedException ->
            "The connection to Spotify was lost."
        is SpotifyDisconnectedException ->
            "Spotify disconnected while App Remote was connecting."
        is UnsupportedFeatureVersionException ->
            "The installed Spotify app is too old for App Remote."
        is SpotifyRemoteServiceException ->
            "Spotify's remote service could not be reached."
        else -> "Could not connect to Spotify App Remote (${error.javaClass.simpleName})."
    }
}
