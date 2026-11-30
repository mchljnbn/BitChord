package com.music.bitchord.auth

import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Signs any old Spotify web session out of the WebView jar.
 *
 * The old private web login is gone, but the cookie jar outlives an app update.
 * Clearing only Spotify's cookies keeps the device's Google account (Drive
 * backup) and Discord sessions intact.
 */
fun clearSpotifyWebSession() {
    val cookies = CookieManager.getInstance()
    val urls = listOf(
        "https://open.spotify.com",
        "https://accounts.spotify.com",
        "https://www.spotify.com",
        "https://spotify.com",
    )
    for (url in urls) {
        val names = cookies.getCookie(url)?.split(";")
            ?.map { it.substringBefore("=").trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        for (name in names) {
            val expired = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
            cookies.setCookie(url, expired)
            cookies.setCookie(url, "$expired; Domain=.spotify.com")
        }
    }
    cookies.flush()
    runCatching {
        val storage = WebStorage.getInstance()
        urls.forEach(storage::deleteOrigin)
    }
}

/**
 * Spotify sign-in for this fork.
 *
 * The flow is Authorization Code + PKCE in the system browser. There is no
 * embedded WebView here any more: a WebView cannot offer the user's saved
 * passwords or passkeys, and Spotify's own sign-in pages are explicitly not
 * something a third party should be drawing inside its own chrome. The screen
 * is deliberately plain — it uses BitChord's own colours and type, no
 * Square-style setup card — and disappears once the account is connected.
 */
@Composable
fun SpotifyLoginScreen(
    onConnected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by SpotifySession.state.collectAsState()
    val problem = SpotifySession.setupProblem()

    LaunchedEffect(Unit) {
        val url = SpotifySession.beginLogin().getOrNull() ?: return@LaunchedEffect
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    LaunchedEffect(state) {
        if (state is SpotifySession.State.SignedIn) onConnected()
    }

    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (val current = state) {
            is SpotifySession.State.Error -> {
                Text(
                    text = current.message,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                Button(onClick = {
                    SpotifySession.cancelLogin()
                    val url = SpotifySession.beginLogin().getOrNull() ?: return@Button
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }) {
                    Text("Try again")
                }
            }
            else -> {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(16.dp))
                Text(
                    text = problem ?: "Continue in your browser to sign in to Spotify.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
