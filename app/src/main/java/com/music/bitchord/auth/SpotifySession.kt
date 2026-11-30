package com.music.bitchord.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.music.bitchord.data.DebugLog
import com.music.bitchord.data.Http
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.spotify.SpotifyUserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom

private const val TAG = "SpotifySession"

/**
 * Single Spotify session, Square-style loopback OAuth + PKCE.
 *
 * Uses the librespot keymaster client ID and the loopback redirect registered
 * for it, as in Square. The browser completes auth and redirects to 127.0.0.1;
 * a local listener captures the code and exchanges it for tokens.
 */
object SpotifySession {

    /** librespot keymaster client id, same as Square. */
    const val CLIENT_ID = "65b708073fc0480ea92a077233ca87bd"

    private const val REDIRECT_PORT = 5588
    const val DEFAULT_REDIRECT_URI = "http://127.0.0.1:$REDIRECT_PORT/login"

    private val SCOPES = listOf(
        "app-remote-control",
        "playlist-modify",
        "playlist-modify-private",
        "playlist-modify-public",
        "playlist-read",
        "playlist-read-collaborative",
        "playlist-read-private",
        "streaming",
        "user-follow-modify",
        "user-follow-read",
        "user-library-modify",
        "user-library-read",
        "user-modify",
        "user-modify-playback-state",
        "user-modify-private",
        "user-personalized",
        "user-read-currently-playing",
        "user-read-email",
        "user-read-play-history",
        "user-read-playback-position",
        "user-read-playback-state",
        "user-read-private",
        "user-read-recently-played",
        "user-top-read",
    )

    private const val AUTHORIZE_URL = "https://accounts.spotify.com/authorize"
    private const val TOKEN_URL = "https://accounts.spotify.com/api/token"
    private const val ME_URL = "https://api.spotify.com/v1/me"
    private const val EXPIRY_SKEW_MS = 60_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Mutex()
    private val random = SecureRandom()
    private val authLock = Any()

    @Volatile private var appContext: Context? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var tokens: Tokens? = null
    @Volatile private var activeReceiver: LoopbackReceiver? = null

    private val _state = MutableStateFlow<State>(State.SignedOut)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account.asStateFlow()

    private val _clientId = MutableStateFlow(CLIENT_ID)
    val clientId: StateFlow<String> = _clientId.asStateFlow()

    val isLoggedIn: Boolean get() = tokens != null && _state.value !is State.SignedOut
    val configured: Boolean get() = CLIENT_ID.isNotBlank()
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
    }

    /** Compatibility no-op: client ID is hardcoded to Square's keymaster ID. */
    fun setClientId(@Suppress("UNUSED_PARAMETER") value: String) {
        _clientId.value = CLIENT_ID
    }

    /**
     * Starts the Square-style loopback OAuth flow. The browser opens; when the
     * redirect hits 127.0.0.1:5588/login, the code is exchanged and stored.
     */
    fun beginLogin(): Result<String> = runCatching {
        val context = appContext ?: error("SpotifySession not initialized")
        setupProblem()?.let { error(it) }
        if (_state.value is State.SigningIn) return@runCatching "already_signing_in"
        _state.value = State.SigningIn
        scope.launch {
            runCatching {
                val tokenResponse = authorize(context)
                completeWithTokens(tokenResponse)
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
        cancelActiveAuthorization()
        if (_state.value is State.SigningIn) {
            _state.value = if (tokens == null) State.SignedOut else State.SignedIn
        }
    }

    fun cancelActiveAuthorization() {
        synchronized(authLock) {
            activeReceiver?.close()
            activeReceiver = null
        }
    }

    /** Compatibility for the old callback Activity; loopback flow does not use it. */
    fun completeLogin(@Suppress("UNUSED_PARAMETER") uri: Uri?) {
        // Loopback flow handles callback internally.
    }

    private suspend fun authorize(context: Context): TokenResponse = withContext(Dispatchers.IO) {
        val verifier = randomUrlSafe(64)
        val challenge = challenge(verifier)
        val stateValue = randomUrlSafe(16)
        cancelActiveAuthorization()
        val receiver = LoopbackReceiver(REDIRECT_PORT)
        synchronized(authLock) { activeReceiver = receiver }

        val app = context.applicationContext
        LoginKeepAlive.start(app)
        coroutineContext.job.invokeOnCompletion {
            receiver.close()
            LoginKeepAlive.stop(app)
        }

        receiver.use {
            val redirect = it.redirectUri
            val authUri = Uri.parse(AUTHORIZE_URL).buildUpon()
                .appendQueryParameter("client_id", CLIENT_ID)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("redirect_uri", redirect)
                .appendQueryParameter("scope", SCOPES.joinToString(" "))
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("state", stateValue)
                .build()

            withContext(Dispatchers.Main) {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, authUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { e -> throw e }
            }

            val callback = it.awaitRedirect()
            check(callback.state == stateValue) { "OAuth state mismatch — request was not ours" }
            val code = callback.code ?: error("authorization denied: ${callback.error}")
            exchangeCode(code, verifier, redirect)
        }
    }

    private fun exchangeCode(code: String, verifier: String, redirect: String): TokenResponse {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirect)
            .add("client_id", CLIENT_ID)
            .add("code_verifier", verifier)
            .build()
        return postToken(form)
    }

    private suspend fun completeWithTokens(tokenResponse: TokenResponse) {
        val profile = runCatching { fetchProfile(tokenResponse.accessToken) }
            .getOrElse { throwable ->
                DebugLog.e(TAG, "Spotify profile lookup failed; continuing with minimal profile", throwable)
                SpotifyProfile()
            }
        val next = Tokens(
            accessToken = tokenResponse.accessToken,
            refreshToken = tokenResponse.refreshToken ?: error("Spotify did not return a refresh token."),
            expiresAtMs = System.currentTimeMillis() + tokenResponse.expiresIn * 1000L,
            scope = tokenResponse.scope ?: SCOPES.joinToString(" "),
            profile = profile,
        )
        persist(next)
        tokens = next
        _account.value = profile.asAccount()
        _state.value = State.SignedIn
    }

    suspend fun accessToken(): String? {
        val current = tokens ?: return null
        if (System.currentTimeMillis() < current.expiresAtMs - EXPIRY_SKEW_MS) {
            return current.accessToken
        }
        return refresh()
    }

    suspend fun refresh(): String? = refreshLock.withLock {
        val current = tokens ?: return@withLock null
        if (System.currentTimeMillis() < current.expiresAtMs - EXPIRY_SKEW_MS) {
            return@withLock current.accessToken
        }
        runCatching {
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", current.refreshToken)
                .add("client_id", CLIENT_ID)
                .build()
            val response = postToken(form)
            val next = Tokens(
                accessToken = response.accessToken,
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
        cancelActiveAuthorization()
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
            val request = Request.Builder()
                .url(ME_URL)
                .header("Authorization", "Bearer $accessToken")
                .build()
            Http.transportClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body.string()
                    val profile = json.decodeFromString<SpotifyUserProfile>(body)
                    return@withContext SpotifyProfile(
                        id = profile.id,
                        displayName = profile.displayName,
                        email = profile.email,
                        country = profile.country,
                        product = profile.product,
                        images = profile.images.map { image ->
                            SpotifyProfileImage(url = image.url, height = image.height, width = image.width)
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

    private fun postToken(form: FormBody): TokenResponse {
        val request = Request.Builder().url(TOKEN_URL).post(form).build()
        Http.transportClient.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                if (text.contains("invalid_grant", ignoreCase = true)) {
                    error(INVALID_GRANT)
                }
                error("token request failed (${response.code}): $text")
            }
            val obj = json.decodeFromString<TokenResponse>(text)
            return obj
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
        random.nextBytes(buffer)
        return Base64.encodeToString(buffer, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    @Serializable
    data class Tokens(
        @SerialName("access_token") val accessToken: String,
        @SerialName("refresh_token") val refreshToken: String,
        @SerialName("expires_at_ms") val expiresAtMs: Long,
        val scope: String,
        val profile: SpotifyProfile,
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

    private data class PendingLogin(val verifier: String, val state: String)
    private data class LoopbackCallback(val code: String?, val state: String?, val error: String?)

    private class LoopbackReceiver(port: Int) : AutoCloseable {
        private val server: ServerSocket
        val redirectUri: String

        init {
            var bound: ServerSocket? = null
            var lastEx: IOException? = null
            for (attempt in 1..5) {
                try {
                    bound = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
                        soTimeout = 2 * 60 * 1000
                    }
                    break
                } catch (e: IOException) {
                    lastEx = e
                    if (attempt < 5) runCatching { Thread.sleep(120L * attempt) }
                }
            }
            server = bound ?: throw (lastEx ?: IOException("Unable to bind loopback on port $port"))
            redirectUri = "http://${server.inetAddress.hostAddress}:${server.localPort}/login"
        }

        fun awaitRedirect(): LoopbackCallback {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (e: SocketException) {
                    if (server.isClosed) throw CancellationException("OAuth loopback receiver was closed", e)
                    throw e
                }
                serve(socket)?.let { return it }
            }
        }

        private fun serve(socket: java.net.Socket): LoopbackCallback? = socket.use {
            it.soTimeout = 5_000
            val requestLine = try { it.getInputStream().bufferedReader().readLine() } catch (_: java.net.SocketTimeoutException) { null } ?: return null
            val target = requestLine.split(' ').getOrNull(1) ?: return null
            val writer = it.getOutputStream().writer()
            if (!target.startsWith("/login")) {
                writer.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                writer.flush()
                return null
            }
            val uri = Uri.parse("http://127.0.0.1$target")
            val page = "<html><body><h2>You can return to BitChord.</h2></body></html>"
            writer.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${page.toByteArray().size}\r\nConnection: close\r\n\r\n$page")
            writer.flush()
            LoopbackCallback(
                code = uri.getQueryParameter("code"),
                state = uri.getQueryParameter("state"),
                error = uri.getQueryParameter("error"),
            )
        }

        override fun close() { runCatching { server.close() } }
    }

    private const val KEY_TOKENS = "tokens_v1"
    private const val INVALID_GRANT = "spotify_invalid_grant"
}
