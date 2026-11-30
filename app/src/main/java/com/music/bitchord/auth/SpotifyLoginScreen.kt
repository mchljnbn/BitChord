package com.music.bitchord.auth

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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.music.bitchord.BitChordApplication
import kotlinx.coroutines.launch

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

@Composable
fun SpotifyLoginScreen(
    onConnected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val sessionState by SpotifySession.state.collectAsState()
    val webApi = remember { BitChordApplication.spotifyWebApi }
    val webClientId by webApi.clientId.collectAsState()
    val signedIn = sessionState is SpotifySession.State.SignedIn

    var step by rememberSaveable { mutableIntStateOf(0) }
    var clientIdInput by rememberSaveable(webClientId) { mutableStateOf(webClientId) }
    var webApiError by rememberSaveable { mutableStateOf<String?>(null) }
    var webApiConnecting by rememberSaveable { mutableStateOf(false) }
    var webApiConnected by rememberSaveable { mutableStateOf(webApi.isReady) }

    LaunchedEffect(sessionState, webApiConnected) {
        if (sessionState is SpotifySession.State.SignedIn && step == 0) step = 1
        if (sessionState is SpotifySession.State.SignedIn && webApiConnected) onConnected()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = when (step) {
                0 -> "Log in with Spotify"
                1 -> "Create your Spotify app"
                else -> "Connect Web API"
            },
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Step ${step + 1} of 3",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(16.dp))

        when (step) {
            0 -> StepLogin(sessionState = sessionState, onSignedIn = { step = 1 })
            1 -> StepDashboard(
                redirectUri = SpotifyOAuth.REDIRECT_URI,
                onCopy = { clipboard.setText(AnnotatedString(SpotifyOAuth.REDIRECT_URI)) },
                onNext = { step = 2 },
                signedIn = signedIn,
            )
            else -> StepClientId(
                clientId = clientIdInput,
                onClientIdChange = { clientIdInput = it; webApiError = null },
                connecting = webApiConnecting,
                error = webApiError,
                connected = webApiConnected,
                onConnect = {
                    val id = clientIdInput.trim()
                    if (id.isEmpty()) { webApiError = "Enter a Client ID."; return@StepClientId }
                    webApiConnecting = true
                    webApiError = null
                    webApi.setClientId(id)
                    SpotifySession.scopeLaunch {
                        runCatching {
                            val tokens = SpotifyOAuth.authorize(context, clientId = id, scopes = listOf(
                                "user-read-private", "user-read-email", "user-library-read", "user-library-modify",
                                "user-read-recently-played", "user-top-read", "user-read-playback-state",
                                "user-read-currently-playing", "user-modify-playback-state", "playlist-read-private",
                                "playlist-read-collaborative", "playlist-modify-private", "playlist-modify-public",
                                "user-follow-read", "user-follow-modify", "ugc-image-upload",
                            ))
                            webApi.save(tokens)
                        }.onSuccess {
                            webApiConnected = true
                            webApiConnecting = false
                            onConnected()
                        }.onFailure { err ->
                            webApiError = err.message ?: "Could not connect Web API."
                            webApiConnecting = false
                        }
                    }
                },
                onDone = onConnected,
            )
        }

        if (step > 0) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = { step -= 1 }, enabled = !webApiConnecting) { Text("Back") }
        }
    }
}

@Composable
private fun StepLogin(sessionState: SpotifySession.State, onSignedIn: () -> Unit) {
    Text(
        text = "Sign in with your Spotify account. BitChord uses Spotify's official login in your browser and returns through a local loopback address.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(20.dp))
    when (sessionState) {
        is SpotifySession.State.SigningIn -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(12.dp))
                Text("Continue in your browser...", color = MaterialTheme.colorScheme.onBackground)
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { SpotifySession.cancelLogin() }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
        is SpotifySession.State.SignedIn -> {
            Text("Signed in.", color = MaterialTheme.colorScheme.onBackground)
            Spacer(Modifier.height(12.dp))
            Button(onClick = onSignedIn, modifier = Modifier.fillMaxWidth()) { Text("Next") }
        }
        is SpotifySession.State.Error -> {
            Text(sessionState.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Button(onClick = { SpotifySession.beginLogin() }, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
        }
        else -> {
            Button(onClick = { SpotifySession.beginLogin() }, modifier = Modifier.fillMaxWidth()) { Text("Log in with Spotify") }
        }
    }
}

@Composable
private fun StepDashboard(redirectUri: String, onCopy: () -> Unit, onNext: () -> Unit, signedIn: Boolean) {
    Text(
        text = "Create your own Spotify developer app so BitChord can use the Web API with your own quota. In the Spotify Developer Dashboard, create an app and add this redirect URI exactly:",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(redirectUri, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onCopy) { Text("Copy") }
    }
    Spacer(Modifier.height(12.dp))
    Text(
        text = "1. Open developer.spotify.com/dashboard\n2. Create an app\n3. Add the redirect URI above\n4. Enable Web API\n5. Copy the Client ID",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(20.dp))
    Button(onClick = onNext, enabled = signedIn, modifier = Modifier.fillMaxWidth()) { Text("Next") }
}

@Composable
private fun StepClientId(
    clientId: String,
    onClientIdChange: (String) -> Unit,
    connecting: Boolean,
    error: String?,
    connected: Boolean,
    onConnect: () -> Unit,
    onDone: () -> Unit,
) {
    Text(
        text = "Paste the Client ID from your Spotify app. BitChord will connect it using your own Spotify application.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = clientId,
        onValueChange = onClientIdChange,
        label = { Text("Client ID") },
        singleLine = true,
        enabled = !connecting,
        modifier = Modifier.fillMaxWidth(),
    )
    if (!error.isNullOrBlank()) {
        Spacer(Modifier.height(8.dp))
        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    Spacer(Modifier.height(16.dp))
    if (connected) {
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Done") }
    } else {
        Button(onClick = onConnect, enabled = !connecting, modifier = Modifier.fillMaxWidth()) {
            if (connecting) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                Spacer(Modifier.size(8.dp))
                Text("Connecting...")
            } else {
                Text("Connect")
            }
        }
    }
}

// Small helper to launch from composable callbacks without bringing coroutine scope everywhere.
private fun SpotifySessionScopeLaunch(block: suspend () -> Unit) {
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main).launch { block() }
}

private object SpotifySessionScope {
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
}
private fun SpotifySession.scopeLaunch(block: suspend () -> Unit) { SpotifySessionScope.scope.launch { block() } }
