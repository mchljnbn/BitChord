package com.music.bitchord.auth

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * User's own Spotify developer application for Web API calls, like Square's
 * WebApiAccount. Separate from the keymaster playback session.
 */
class SpotifyWebApiAccount(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences? =
        EncryptedPrefs.openSecure(appContext, "bitchord_spotify_webapi")

    private val _clientId = MutableStateFlow(prefs?.getString(KEY_CLIENT_ID, null).orEmpty())
    val clientId: StateFlow<String> = _clientId.asStateFlow()

    private val refreshLock = Mutex()
    private val _sessionLost = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val sessionLost: SharedFlow<Unit> = _sessionLost.asSharedFlow()

    val isReady: Boolean get() = _clientId.value.isNotBlank() && isLoggedIn

    val isLoggedIn: Boolean
        get() = prefs?.contains(KEY_REFRESH) == true || currentIfFresh() != null

    fun setClientId(value: String) {
        val trimmed = value.trim()
        if (trimmed == _clientId.value) return
        clearTokens()
        prefs?.edit()?.putString(KEY_CLIENT_ID, trimmed)?.commit()
        _clientId.value = trimmed
    }

    fun save(tokens: SpotifyOAuth.Tokens) {
        prefs?.edit()
            ?.putString(KEY_ACCESS, tokens.accessToken)
            ?.apply { tokens.refreshToken?.let { putString(KEY_REFRESH, it) } }
            ?.putLong(KEY_EXPIRES_AT, tokens.expiresAtMillis)
            ?.commit()
    }

    fun clear() {
        clearTokens()
        prefs?.edit()?.remove(KEY_CLIENT_ID)?.commit()
        _clientId.value = ""
    }

    fun disconnect() {
        clearTokens()
    }

    private fun clearTokens() {
        prefs?.edit()?.remove(KEY_ACCESS)?.remove(KEY_REFRESH)?.remove(KEY_EXPIRES_AT)?.commit()
    }

    suspend fun validAccessToken(): String? {
        currentIfFresh()?.let { return it }
        return refreshLock.withLock {
            currentIfFresh()?.let { return@withLock it }
            val refreshToken = prefs?.getString(KEY_REFRESH, null) ?: return@withLock null
            val clientId = _clientId.value.takeIf { it.isNotBlank() } ?: return@withLock null
            runCatching {
                val tokens = SpotifyOAuth.refresh(refreshToken, clientId)
                save(tokens)
                tokens.accessToken
            }.getOrElse { e ->
                if (e is SpotifyOAuth.SessionExpired) {
                    val current = prefs?.getString(KEY_REFRESH, null)
                    if (current != null && current != refreshToken) {
                        return@withLock currentIfFresh() ?: runCatching {
                            SpotifyOAuth.refresh(current, clientId).also(::save).accessToken
                        }.getOrNull()
                    }
                    clearTokens()
                    _sessionLost.tryEmit(Unit)
                }
                null
            }
        }
    }

    suspend fun forceRefresh(): String? = refreshLock.withLock {
        val refreshToken = prefs?.getString(KEY_REFRESH, null) ?: return@withLock null
        val clientId = _clientId.value.takeIf { it.isNotBlank() } ?: return@withLock null
        runCatching {
            val tokens = SpotifyOAuth.refresh(refreshToken, clientId)
            save(tokens)
            tokens.accessToken
        }.getOrNull()
    }

    private fun currentIfFresh(): String? {
        val token = prefs?.getString(KEY_ACCESS, null) ?: return null
        val expiresAt = prefs?.getLong(KEY_EXPIRES_AT, 0L) ?: 0L
        return token.takeIf { System.currentTimeMillis() < expiresAt - 60_000L }
    }

    private companion object {
        const val KEY_CLIENT_ID = "client_id"
        const val KEY_ACCESS = "access_token"
        const val KEY_REFRESH = "refresh_token"
        const val KEY_EXPIRES_AT = "expires_at"
    }
}
