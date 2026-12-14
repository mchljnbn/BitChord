package com.music.bitchord.auth

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.DebugLog
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.spotify.SpotifyUserProfile
import com.music.bitchord.data.spotify.SpotifyImage
import kotlinx.coroutines.CancellationException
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

private const val TAG = "SpotifySession"

/**
 * Main Spotify session - PKCE OAuth with loopback redirect,
 * matching Square's playback login flow. Tokens are encrypted on-device.
 */
object SpotifySession {

    const val CLIENT_ID = SpotifyOAuth.CLIENT_ID
    const val DEFAULT_REDIRECT_URI = SpotifyOAuth.REDIRECT_URI

    private const val ME_URL = "https://api.spotify.com/v1/me"
    private const val EXPIRY_SKEW_MS = 60_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Mutex()

    @Volatile private var appContext: Context? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var tokens: Tokens? = null

    private val _state = MutableStateFlow<State>(State.SignedOut)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account.asStateFlow()

    private val _clientId = MutableStateFlow(CLIENT_ID)
    val clientId: StateFlow<String> = _clientId.asStateFlow()

    val isLoggedIn: Boolean get() = tokens != null && _state.value !is State.SignedOut
    val configured: Boolean get() = true
    val redirectUri: String get() = DEFAULT_REDIRECT_URI

    fun setupProblem(): String? = when {
        prefs == null -> "Encrypted storage is unavailable on this device; Spotify sign-in is disabled."
        else -> null
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = EncryptedPrefs.openSecure(context.applicationContext, "bitchord_spotify_oauth")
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

        // A transient /v1/me failure can leave only an id. Re-fetch once at
        // launch so a placeholder name/avatar never becomes permanent.
        if (stored != null && stored.profile.displayName.isNullOrBlank() && stored.profile.email.isNullOrBlank()) {
            scope.launch {
                val access = accessToken() ?: return@launch
                runCatching {
                    val profile = fetchProfile(access)
                    val refreshed = stored.copy(profile = profile)
                    persist(refreshed)
                    tokens = refreshed
                    _account.value = profile.asAccount()
                }.onFailure {
                    DebugLog.e(TAG, "Stored Spotify profile refresh failed", it)
                }
            }
        }
    }

    /** Keeps the configured public OAuth client identifier stable. */
    fun setClientId(@Suppress("UNUSED_PARAMETER") value: String) {
        _clientId.value = CLIENT_ID
    }

    fun beginLogin(): Result<String> = runCatching {
        val context = appContext ?: error("SpotifySession not initialized")
        setupProblem()?.let { error(it) }
        if (_state.value is State.SigningIn) return@runCatching "already_signing_in"
        _state.value = State.SigningIn
        scope.launch {
            runCatching {
                val t = SpotifyOAuth.authorize(context, CLIENT_ID)
                completeWithTokens(t)
            }.onFailure { throwable ->
                if (throwable is CancellationException) return@onFailure
                DebugLog.e(TAG, "Spotify sign-in failed", throwable)
                _state.value = State.Error(
                    throwable.message?.takeIf { it.isNotBlank() } ?: "Could not sign in to Spotify.",
                )
            }
        }
        "started"
    }

    fun cancelLogin() {
        SpotifyOAuth.cancelActiveAuthorization()
        if (_state.value is State.SigningIn) {
            _state.value = if (tokens == null) State.SignedOut else State.SignedIn
        }
    }

    /** Compatibility for old callback Activity; loopback flow does not use it. */
    fun completeLogin(@Suppress("UNUSED_PARAMETER") uri: Uri?) {}

    private suspend fun completeWithTokens(tokenResponse: SpotifyOAuth.Tokens) {
        val profile = runCatching { fetchProfile(tokenResponse.accessToken) }
            .getOrElse { throwable ->
                DebugLog.e(TAG, "Spotify profile lookup failed; retrying via account state", throwable)
                runCatching { fetchProfile(tokenResponse.accessToken) }
                    .getOrElse { retry ->
                        DebugLog.e(TAG, "Spotify profile lookup retry failed", retry)
                        SpotifyProfile()
                    }
            }
        val next = Tokens(
            accessToken = tokenResponse.accessToken,
            refreshToken = tokenResponse.refreshToken ?: error("Spotify did not return a refresh token."),
            expiresAtMs = tokenResponse.expiresAtMillis,
            scope = "",
            profile = profile,
        )
        persist(next)
        tokens = next
        _account.value = profile.asAccount()
        _state.value = State.SignedIn
    }

    suspend fun accessToken(): String? {
        val current = tokens ?: return null
        if (System.currentTimeMillis() < current.expiresAtMs - EXPIRY_SKEW_MS) return current.accessToken
        return refresh()
    }

    suspend fun refresh(): String? = refreshLock.withLock {
        val current = tokens ?: return@withLock null
        if (System.currentTimeMillis() < current.expiresAtMs - EXPIRY_SKEW_MS) return@withLock current.accessToken
        runCatching {
            val response = SpotifyOAuth.refresh(current.refreshToken, CLIENT_ID)
            val next = Tokens(
                accessToken = response.accessToken,
                refreshToken = response.refreshToken ?: current.refreshToken,
                expiresAtMs = response.expiresAtMillis,
                scope = current.scope,
                profile = current.profile,
            )
            persist(next)
            tokens = next
            _state.value = State.SignedIn
            next.accessToken
        }.getOrElse { throwable ->
            DebugLog.e(TAG, "Spotify refresh failed", throwable)
            if (throwable is SpotifyOAuth.SessionExpired) signOut(State.Expired)
            null
        }
    }

    fun signOut(result: State = State.SignedOut) {
        SpotifyOAuth.cancelActiveAuthorization()
        tokens = null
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
            val request = okhttp3.Request.Builder()
                .url(ME_URL)
                .header("Authorization", "Bearer $accessToken")
                .build()
            com.music.bitchord.data.Http.transportClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string() ?: error("Empty Spotify account response")
                    val profile = json.decodeFromString<SpotifyUserProfile>(body)
                    val biggestImage = profile.images
                        .asSequence()
                        .filter { it.url.isNotBlank() }
                        .sortedWith(compareByDescending<SpotifyImage> { it.width ?: 0 }
                            .thenByDescending { it.height ?: 0 })
                        .firstOrNull()
                    val displayName = profile.displayName?.trim().orEmpty()
                    val email = profile.email?.trim().orEmpty()
                    return@withContext SpotifyProfile(
                        id = profile.id,
                        displayName = displayName.ifBlank { email.substringBefore('@').ifBlank { "Spotify listener" } },
                        email = email,
                        country = profile.country,
                        product = profile.product,
                        images = biggestImage?.let { listOf(SpotifyProfileImage(it.url, it.height, it.width)) }.orEmpty(),
                    )
                }
                lastCode = response.code
                if (response.code == 429 && attempt < 2) {
                    val waitMs = response.header("Retry-After")?.toLongOrNull()?.times(1000L) ?: (1000L * (attempt + 1))
                    runCatching { Thread.sleep(waitMs.coerceIn(500L, 5000L)) }
                    return@repeat
                }
                if (response.code != 429) error("Spotify account lookup failed (${response.code})")
            }
        }
        error("Spotify account lookup failed (${lastCode ?: 429})")
    }

    @Serializable
    data class Tokens(
        @SerialName("access_token") val accessToken: String,
        @SerialName("refresh_token") val refreshToken: String,
        @SerialName("expires_at_ms") val expiresAtMs: Long,
        val scope: String = "",
        val profile: SpotifyProfile = SpotifyProfile(),
    )

    @Serializable
    data class SpotifyProfile(
        val id: String = "",
        @SerialName("display_name") val displayName: String? = null,
        val email: String? = null,
        val country: String? = null,
        val product: String? = null,
        val images: List<SpotifyProfileImage> = emptyList(),
    ) {
        val avatarUrl: String? get() = images.asSequence().map { it.url }.firstOrNull { it.isNotBlank() }
        val isPremium: Boolean get() = product.equals("premium", ignoreCase = true)
        fun asAccount() = Account(
            name = displayName?.trim().takeUnless { it.isNullOrBlank() } ?: email.orEmpty().substringBefore('@').ifBlank { "Spotify listener" },
            email = email.orEmpty(),
            thumbnailUrl = avatarUrl,
        )
    }

    @Serializable
    data class SpotifyProfileImage(val url: String = "", val height: Int? = null, val width: Int? = null)

    sealed interface State {
        data object SignedOut : State
        data object SigningIn : State
        data object SignedIn : State
        data object Expired : State
        data class Error(val message: String) : State
    }

    private const val KEY_TOKENS = "tokens_v1"
}
