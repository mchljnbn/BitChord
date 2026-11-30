package com.music.bitchord.auth

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.DebugLog
import com.music.bitchord.data.Http
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.spotify.SpotifyUserProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom

private const val TAG = "SpotifySession"

/**
 * The one Spotify account used by this fork.
 *
 * BitChord used to have two unrelated Spotify connections: a `sp_dc` cookie
 * for the catalog/canvas integration, and a separate sign-in for the player.
 * Both are gone. There is exactly one public-client OAuth session here, stored
 * encrypted, restored on startup, and reused by the catalog and the player.
 *
 * The flow is Authorization Code + PKCE. No client secret exists on a device,
 * and none is sent. The redirect is a custom scheme owned by this app's
 * namespace; `SpotifyAuthActivity` receives it and hands the code back here.
 */
object SpotifySession {

    /**
     * Only what the app actually reads. `streaming` is included for App Remote
     * authorization; Spotify grants it only to Premium accounts, which the
     * Web API player requires anyway.
     */
    private val SCOPES = listOf(
        "user-read-private",
        "user-read-email",
        "user-library-read",
        "user-library-modify",
        "user-read-recently-played",
        "user-top-read",
        "user-read-playback-state",
        "user-read-currently-playing",
        "user-modify-playback-state",
        "app-remote-control",
        "streaming",
        "playlist-read-private",
        "playlist-read-collaborative",
        "playlist-modify-private",
        "playlist-modify-public",
        "user-follow-read",
        "user-follow-modify",
        "ugc-image-upload",
    ).joinToString(" ")

    private const val AUTHORIZE_URL = "https://accounts.spotify.com/authorize"
    private const val TOKEN_URL = "https://accounts.spotify.com/api/token"
    private const val ME_URL = "https://api.spotify.com/v1/me"

    /** Refresh a minute early so a request in flight does not race expiry. */
    private const val EXPIRY_SKEW_MS = 60_000L

    /**
     * Fixed by the app manifest's SpotifyAuthActivity intent filter. The user
     * must register this exact URI in their own Spotify developer application.
     */
    const val DEFAULT_REDIRECT_URI = "com.music.bitchord.spotify://callback"

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Mutex()

    @Volatile
    private var context: Context? = null

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    @Volatile
    private var tokens: Tokens? = null

    /** PKCE state is kept only in memory: a browser callback after a process
     * restart is treated as an abandoned login rather than matched loosely. */
    @Volatile
    private var pending: PendingLogin? = null

    private val _state = MutableStateFlow<State>(State.SignedOut)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Public identity of the connected account, for settings and the avatar. */
    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account.asStateFlow()

    private val _clientId = MutableStateFlow("")
    val clientId: StateFlow<String> = _clientId.asStateFlow()

    val isLoggedIn: Boolean get() = tokens != null && _state.value !is State.SignedOut

    val configured: Boolean get() = _clientId.value.isNotBlank()

    val redirectUri: String get() = DEFAULT_REDIRECT_URI

    /** A human-readable reason why login cannot start, or null when it can. */
    fun setupProblem(): String? = when {
        !configured -> "Enter your Spotify app Client ID to continue."
        prefs == null -> "Encrypted storage is unavailable on this device; Spotify sign-in is disabled."
        else -> null
    }

    fun init(context: Context) {
        this.context = context.applicationContext
        prefs = EncryptedPrefs.openSecure(context.applicationContext, "bitchord_spotify_oauth")
        val storedClientId = prefs?.getString(KEY_CLIENT_ID, null)?.trim().orEmpty()
            .ifBlank { BuildConfig.SPOTIFY_CLIENT_ID.trim() }
        _clientId.value = storedClientId
        val stored = prefs?.let { store ->
            runCatching {
                store.getString(KEY_TOKENS, null)?.let { json.decodeFromString<Tokens>(it) }
            }.getOrNull()
        }
        tokens = stored
        _account.value = stored?.profile?.asAccount()
        _state.value = when {
            stored == null -> State.SignedOut
            stored.accessToken.isBlank() || stored.refreshToken.isBlank() -> State.SignedOut
            else -> State.SignedIn
        }
    }

    /**
     * Records the user's Spotify developer application Client ID. Tokens are
     * issued for a specific client, so changing it discards the current session.
     */
    fun setClientId(value: String) {
        val trimmed = value.trim()
        if (trimmed == _clientId.value) return
        tokens = null
        pending = null
        _account.value = null
        prefs?.edit()
            ?.remove(KEY_TOKENS)
            ?.putString(KEY_CLIENT_ID, trimmed)
            ?.commit()
        _clientId.value = trimmed
        _state.value = State.SignedOut
    }

    /** Builds the authorization URL and records the verifier for the callback. */
    fun beginLogin(): Result<String> = runCatching {
        val problem = setupProblem()
        if (problem != null) error(problem)
        val verifier = randomUrlSafe(32)
        val stateValue = randomUrlSafe(16)
        pending = PendingLogin(verifier, stateValue)
        val uri = Uri.parse(AUTHORIZE_URL).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", _clientId.value)
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("state", stateValue)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge(verifier))
            .build()
        _state.value = State.SigningIn
        uri.toString()
    }.onFailure {
        _state.value = State.Error(it.message ?: "Could not start Spotify sign-in")
    }

    /** Called only by SpotifyAuthActivity, with the URI the browser returned to. */
    fun completeLogin(uri: Uri?) {
        val error = uri?.getQueryParameter("error")
        if (error != null) {
            pending = null
            _state.value = State.Error(
                if (error == "access_denied") "Spotify sign-in was cancelled."
                else "Spotify sign-in failed: $error",
            )
            return
        }
        val code = uri?.getQueryParameter("code")
        if (code.isNullOrBlank()) {
            pending = null
            _state.value = State.Error("Spotify returned no authorization code.")
            return
        }
        val attempt = pending ?: run {
            _state.value = State.Error("The Spotify sign-in expired. Please try again.")
            return
        }
        if (attempt.state != uri.getQueryParameter("state")) {
            pending = null
            _state.value = State.Error("Spotify sign-in could not be verified. Please try again.")
            return
        }
        pending = null
        _state.value = State.SigningIn
        scope.launch {
            runCatching {
                val response = postToken(
                    FormBody.Builder()
                        .add("grant_type", "authorization_code")
                        .add("code", code)
                        .add("redirect_uri", redirectUri)
                        .add("client_id", _clientId.value)
                        .add("code_verifier", attempt.verifier)
                        .build(),
                )
                val profile = runCatching { fetchProfile(response.accessToken) }
                    .getOrElse { throwable ->
                        DebugLog.e(TAG, "Spotify profile lookup failed; continuing with minimal profile", throwable)
                        SpotifyProfile()
                    }
                val next = Tokens(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken
                        ?: error("Spotify did not return a refresh token."),
                    expiresAtMs = System.currentTimeMillis() + response.expiresIn * 1000L,
                    scope = response.scope ?: SCOPES,
                    profile = profile,
                )
                persist(next)
                tokens = next
                _account.value = profile.asAccount()
                _state.value = State.SignedIn
            }.onFailure { throwable ->
                DebugLog.e(TAG, "Spotify token exchange failed", throwable)
                _state.value = State.Error(
                    throwable.message?.takeIf { it.isNotBlank() }
                        ?: "Could not complete Spotify sign-in.",
                )
            }
        }
    }

    /** Cancels a login that never came back, without touching a session. */
    fun cancelLogin() {
        if (_state.value is State.SigningIn) {
            pending = null
            _state.value = if (tokens == null) State.SignedOut else State.SignedIn
        }
    }

    /**
     * Returns a usable access token, refreshing at most once at a time. Every
     * caller — catalog, artwork, player — goes through here, so parallel
     * screens cannot start competing refresh requests.
     */
    suspend fun accessToken(): String? {
        val current = tokens ?: return null
        if (System.currentTimeMillis() < current.expiresAtMs - EXPIRY_SKEW_MS) {
            return current.accessToken
        }
        return refresh()
    }

    suspend fun refresh(): String? = refreshLock.withLock {
        val current = tokens ?: return@withLock null
        // Another caller may have refreshed while this one waited for the lock.
        if (System.currentTimeMillis() < current.expiresAtMs - EXPIRY_SKEW_MS) {
            return@withLock current.accessToken
        }
        runCatching {
            val response = postToken(
                FormBody.Builder()
                    .add("grant_type", "refresh_token")
                    .add("refresh_token", current.refreshToken)
                    .add("client_id", _clientId.value)
                    .build(),
            )
            val next = Tokens(
                accessToken = response.accessToken,
                // Spotify does not always rotate the refresh token. Keep the
                // old one when a new one is omitted, but never keep a rotated
                // one that arrived after an overlapping refresh.
                refreshToken = response.refreshToken ?: current.refreshToken,
                expiresAtMs = System.currentTimeMillis() + response.expiresIn * 1000L,
                scope = response.scope ?: current.scope,
                profile = current.profile,
            )
            persist(next)
            tokens = next
            _state.value = State.SignedIn
            next.accessToken
        }.getOrElse { throwable ->
            DebugLog.e(TAG, "Spotify refresh failed", throwable)
            if (isInvalidGrant(throwable)) signOut(State.Expired)
            null
        }
    }

    fun signOut(result: State = State.SignedOut) {
        tokens = null
        pending = null
        _account.value = null
        prefs?.edit()?.clear()?.apply()
        _state.value = result
    }

    private fun persist(value: Tokens) {
        val store = prefs ?: error("Encrypted storage is unavailable")
        val encoded = json.encodeToString(value)
        check(store.edit().putString(KEY_TOKENS, encoded).commit()) {
            "Could not save the Spotify session"
        }
    }

    private suspend fun fetchProfile(accessToken: String): SpotifyProfile = withContext(Dispatchers.IO) {
        var lastCode: Int? = null
        repeat(3) { attempt ->
            val request = Request.Builder()
                .url(ME_URL)
                .header("Authorization", "Bearer $accessToken")
                .build()
            Http.transportClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string() ?: error("Empty Spotify account response")
                    val profile = json.decodeFromString<SpotifyUserProfile>(body)
                    return@withContext SpotifyProfile(
                        id = profile.id,
                        displayName = profile.displayName,
                        email = profile.email,
                        country = profile.country,
                        product = profile.product,
                        images = profile.images.map { image ->
                            SpotifyProfileImage(
                                url = image.url,
                                height = image.height,
                                width = image.width,
                            )
                        },
                    )
                }
                lastCode = response.code
                if (response.code == 429 && attempt < 2) {
                    val waitMs = response.header("Retry-After")?.toLongOrNull()?.times(1000L)
                        ?: (1000L * (attempt + 1))
                    runCatching { Thread.sleep(waitMs.coerceIn(500L, 5000L)) }
                    return@repeat
                }
                if (response.code != 429) {
                    error("Spotify account lookup failed (${response.code})")
                }
            }
        }
        error("Spotify account lookup failed (${lastCode ?: 429})")
    }

    private suspend fun postToken(body: FormBody): TokenResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(TOKEN_URL)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post(body)
            .build()
        Http.transportClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (text.contains("invalid_grant", ignoreCase = true)) {
                    error(INVALID_GRANT)
                }
                error("Spotify token request failed (${response.code})")
            }
            json.decodeFromString<TokenResponse>(text)
        }
    }

    private fun isInvalidGrant(throwable: Throwable): Boolean =
        generateSequence(throwable) { it.cause }.any { it.message == INVALID_GRANT }

    private fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun randomUrlSafe(bytes: Int): String {
        val buffer = ByteArray(bytes)
        SecureRandom().nextBytes(buffer)
        return Base64.encodeToString(buffer, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private data class PendingLogin(val verifier: String, val state: String)

    @Serializable
    data class Tokens(
        @SerialName("access_token") val accessToken: String,
        @SerialName("refresh_token") val refreshToken: String,
        @SerialName("expires_at_ms") val expiresAtMs: Long,
        val scope: String,
        val profile: SpotifyProfile,
    )

    /** Stored profile; [SpotifySession.account] exposes it as BitChord's Account. */
    @Serializable
    data class SpotifyProfile(
        val id: String = "",
        @SerialName("display_name") val displayName: String? = null,
        val email: String? = null,
        val country: String? = null,
        val product: String? = null,
        val images: List<SpotifyProfileImage> = emptyList(),
    ) {
        val avatarUrl: String? get() = images.firstOrNull()?.url
        val isPremium: Boolean get() = product.equals("premium", ignoreCase = true)

        fun asAccount() = Account(
            name = displayName ?: email.orEmpty(),
            email = email.orEmpty(),
            thumbnailUrl = avatarUrl,
        )
    }

    @Serializable
    data class SpotifyProfileImage(
        val url: String = "",
        val height: Int? = null,
        val width: Int? = null,
    )

    @Serializable
    private data class TokenResponse(
        @SerialName("access_token") val accessToken: String,
        @SerialName("refresh_token") val refreshToken: String? = null,
        @SerialName("expires_in") val expiresIn: Int = 3600,
        val scope: String? = null,
    )

    sealed interface State {
        data object SignedOut : State
        data object SigningIn : State
        data object SignedIn : State
        data object Expired : State
        data class Error(val message: String) : State
    }

    private const val KEY_TOKENS = "tokens_v1"
    private const val KEY_CLIENT_ID = "client_id_v1"
    private const val INVALID_GRANT = "spotify_invalid_grant"
}
