package com.music.bitchord.auth

import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Signs any old Spotify web session out of the WebView jar.
 *
 * The old `sp_dc` login is gone, but the cookie jar outlives an app update.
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
 * Spotify sign-in using the user's own Spotify developer application.
 *
 * Flow mirrors Square's setup: user registers their own app, pastes the Client
 * ID, copies the exact redirect URI, then completes Authorization Code + PKCE
 * in the system browser. Tokens are issued for that client ID and stored
 * encrypted on-device.
 */
@Composable
fun SpotifyLoginScreen(
    onConnected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val state by SpotifySession.state.collectAsState()
    val storedClientId by SpotifySession.clientId.collectAsState()
    val account by SpotifySession.account.collectAsState()
    var clientIdInput by rememberSaveable(storedClientId) { mutableStateOf(storedClientId) }
    var localError by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(state) {
        if (state is SpotifySession.State.SignedIn) onConnected()
    }

    val connecting = state is SpotifySession.State.SigningIn
    val errorMessage = localError ?: (state as? SpotifySession.State.Error)?.message

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = "Connect Spotify",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Use your own Spotify developer application. Create an app in the Spotify Developer Dashboard, add the redirect URI below exactly, then paste your Client ID here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(20.dp))
        Text(
            text = "Redirect URI",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = SpotifySession.redirectUri,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(SpotifySession.redirectUri))
            }) {
                Text("Copy")
            }
        }

        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = clientIdInput,
            onValueChange = {
                clientIdInput = it
                localError = null
            },
            label = { Text("Client ID") },
            singleLine = true,
            enabled = !connecting,
            modifier = Modifier.fillMaxWidth(),
        )

        if (account != null && state is SpotifySession.State.SignedIn) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Connected as ${account?.name?.ifBlank { account?.email.orEmpty() }.orEmpty()}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (!errorMessage.isNullOrBlank()) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                val clientId = clientIdInput.trim()
                if (clientId.isEmpty()) {
                    localError = "Enter a Client ID."
                    return@Button
                }
                localError = null
                SpotifySession.setClientId(clientId)
                val url = SpotifySession.beginLogin().getOrElse { err ->
                    localError = err.message ?: "Could not start Spotify sign-in."
                    return@Button
                }
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { err ->
                    localError = err.message ?: "Could not open browser."
                }
            },
            enabled = !connecting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (connecting) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(Modifier.size(8.dp))
                Text("Connecting...")
            } else {
                Text(if (state is SpotifySession.State.SignedIn) "Reconnect" else "Connect")
            }
        }

        if (state is SpotifySession.State.SignedIn) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    clearSpotifyWebSession()
                    SpotifySession.signOut()
                },
                enabled = !connecting,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Disconnect")
            }
        }
    }
}
