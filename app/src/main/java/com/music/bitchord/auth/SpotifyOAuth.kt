package com.music.bitchord.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.music.bitchord.data.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom

object SpotifyOAuth {

    /** librespot keymaster client id - same as Square. */
    const val CLIENT_ID = "65b708073fc0480ea92a077233ca87bd"
    private const val REDIRECT_PORT = 5588
    const val REDIRECT_URI = "http://127.0.0.1:$REDIRECT_PORT/login"

    private const val AUTHORIZE_URL = "https://accounts.spotify.com/authorize"
    private const val TOKEN_URL = "https://accounts.spotify.com/api/token"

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

    private val random = SecureRandom()

    @Volatile private var activeReceiver: LoopbackReceiver? = null
    private val authLock = Any()

    fun cancelActiveAuthorization() {
        synchronized(authLock) {
            activeReceiver?.close()
            activeReceiver = null
        }
    }

    data class Tokens(
        val accessToken: String,
        val refreshToken: String?,
        val expiresAtMillis: Long,
    )

    class SessionExpired(message: String) : IllegalStateException(message)

    suspend fun authorize(
        context: Context,
        clientId: String = CLIENT_ID,
        scopes: List<String> = SCOPES,
    ): Tokens = withContext(Dispatchers.IO) {
        val verifier = randomVerifier()
        val challenge = challengeFor(verifier)
        val state = randomState()

        cancelActiveAuthorization()
        val receiver = LoopbackReceiver(REDIRECT_PORT, "You can return to BitChord.")
        synchronized(authLock) { activeReceiver = receiver }

        val appContext = context.applicationContext
        LoginKeepAlive.start(appContext)
        coroutineContext.job.invokeOnCompletion {
            receiver.close()
            LoginKeepAlive.stop(appContext)
        }

        receiver.use {
            val redirectUri = receiver.redirectUri
            val authUri = Uri.parse(AUTHORIZE_URL).buildUpon()
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("scope", scopes.joinToString(" "))
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("state", state)
                .build()

            withContext(Dispatchers.Main) {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, authUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }

            val callback = receiver.awaitRedirect()
            check(callback.state == state) { "OAuth state mismatch — request was not ours" }
            val code = callback.code ?: error("authorization denied: ${callback.error}")
            exchangeCode(code, verifier, redirectUri, clientId)
        }
    }

    suspend fun refresh(
        refreshToken: String,
        clientId: String = CLIENT_ID,
    ): Tokens = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", clientId)
            .build()
        postToken(form).let { it.copy(refreshToken = it.refreshToken ?: refreshToken) }
    }

    private fun exchangeCode(code: String, verifier: String, redirectUri: String, clientId: String): Tokens {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("client_id", clientId)
            .add("code_verifier", verifier)
            .build()
        return postToken(form)
    }

    private fun postToken(form: FormBody): Tokens {
        val request = Request.Builder().url(TOKEN_URL).post(form).build()
        return Http.transportClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (body.contains("invalid_grant")) {
                    throw SessionExpired("session expired or revoked: sign in again")
                }
                error("token request failed (${response.code}): $body")
            }
            val json = JSONObject(body)
            val expiresIn = json.optLong("expires_in", 3600)
            Tokens(
                accessToken = json.getString("access_token"),
                refreshToken = json.optString("refresh_token").takeIf { it.isNotEmpty() },
                expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000,
            )
        }
    }

    private fun randomVerifier(): String = ByteArray(64).also(random::nextBytes).let(::base64Url)
    private fun randomState(): String = ByteArray(16).also(random::nextBytes).let(::base64Url)
    private fun challengeFor(verifier: String): String =
        base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    private fun base64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}

private class LoopbackReceiver(port: Int, private val doneMessage: String) : AutoCloseable {
    data class Callback(val code: String?, val state: String?, val error: String?)

    private val server: ServerSocket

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
    }

    private val response: String = buildString {
        val page = "<html><body><h2>$doneMessage</h2></body></html>"
        append("HTTP/1.1 200 OK\r\n")
        append("Content-Type: text/html; charset=utf-8\r\n")
        append("Content-Length: ${page.toByteArray().size}\r\n")
        append("Connection: close\r\n\r\n")
        append(page)
    }

    val redirectUri: String = "http://${server.inetAddress.hostAddress}:${server.localPort}/login"

    fun awaitRedirect(): Callback {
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

    private fun serve(socket: java.net.Socket): Callback? = socket.use {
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
        writer.write(response)
        writer.flush()
        Callback(
            code = uri.getQueryParameter("code"),
            state = uri.getQueryParameter("state"),
            error = uri.getQueryParameter("error"),
        )
    }

    override fun close() { runCatching { server.close() } }
}
