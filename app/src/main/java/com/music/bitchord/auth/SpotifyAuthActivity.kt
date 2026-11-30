package com.music.bitchord.auth

import android.app.Activity
import android.os.Bundle
import android.content.Intent

/**
 * Receives the OAuth redirect without disturbing the screen the user was on.
 *
 * It has no UI of its own: the browser is already closing by the time this
 * activity is handed the callback, so it forwards the URI to [SpotifySession]
 * and finishes. `singleTask` matters — if the user starts a second login the
 * first callback must not stack another invisible activity on top.
 */
class SpotifyAuthActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        SpotifySession.completeLogin(intent.data)
        finish()
    }
}
