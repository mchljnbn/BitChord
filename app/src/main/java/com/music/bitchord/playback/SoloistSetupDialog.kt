package com.music.bitchord.playback

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private const val SOLOIST_DASHBOARD = "https://developer.spotify.com/dashboard/soloist"

/**
 * Square-style first-run guide for Spotify's Soloist player.
 *
 * The Soloist Client ID is distinct from BitChord's existing Spotify catalogue
 * sign-in. It is a public app identifier, not a client secret or account password.
 */
@Composable
internal fun SoloistSetupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var clientId by remember { mutableStateOf(SoloistRuntime.key(context)) }
    var loading by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!loading) onDismiss() },
        title = {
            Text(
                if (saved) "Spotify playback is set up" else "Set up Spotify playback",
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "BitChord now uses Spotify's Soloist player. To start it, add your own Spotify Client ID. " +
                        "This is separate from the Spotify account you already signed in to inside BitChord.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("1. Open Spotify's Soloist dashboard and sign in to your Spotify developer account.")
                Text("2. Create or open your Soloist app, then copy its Client ID.")
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(SOLOIST_DASHBOARD))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }.onFailure {
                            message = "Couldn't open the dashboard. Visit developer.spotify.com/dashboard/soloist."
                        }
                    },
                    enabled = !loading,
                ) {
                    Text("Open Spotify Soloist dashboard")
                }
                OutlinedTextField(
                    value = clientId,
                    onValueChange = {
                        clientId = it.trim()
                        saved = false
                        message = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Spotify Client ID") },
                    placeholder = { Text("Paste your Client ID") },
                    singleLine = true,
                    enabled = !loading,
                )
                Text(
                    "Paste only the Client ID — not your Client Secret, Spotify password, or redirect URI. " +
                        "BitChord stores this ID privately on this device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (saved) {
                    Text(
                        "3. Open the Spotify app, open its device picker, and choose BitChord to finish pairing.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (loading) {
                    Spacer(Modifier.height(2.dp))
                    CircularProgressIndicator()
                    Text("Preparing Spotify's player…", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !loading && (saved || clientId.isNotBlank()),
                onClick = {
                    if (saved) {
                        onDismiss()
                    } else {
                        val value = clientId.trim()
                        if (value.isBlank()) {
                            message = "Enter your Spotify Client ID first."
                        } else if (!SoloistRuntime.isSupported(context)) {
                            message = "Spotify Soloist requires the 64-bit ARM version of BitChord."
                        } else {
                            SoloistRuntime.setKey(context, value)
                            loading = true
                            message = null
                            scope.launch {
                                val downloaded = runCatching { SoloistDownload.fetch(context) }
                                    .getOrElse {
                                        message = it.message ?: "Couldn't download Spotify's player."
                                        false
                                    }
                                if (downloaded) {
                                    SoloistEngine.start(context)
                                    saved = true
                                    message = "Client ID saved and Spotify's player is starting."
                                } else if (message == null) {
                                    message = "Couldn't download Spotify's player. Check your connection and try again."
                                }
                                loading = false
                            }
                        }
                    }
                },
            ) {
                Text(if (saved) "Done" else "Save and continue")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !loading) {
                Text("Not now")
            }
        },
    )
}
