package com.music.bitchord.playback

import android.content.Context
import android.util.Log
import com.music.bitchord.auth.SpotifySession
import dev.lelonio.square.nativecore.NativeBridge
import dev.lelonio.square.nativecore.NativeEvents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Starts Square's native core for *control only*.
 *
 * Soloist stays the audio player. The native core is needed for one thing:
 * `NativeBridge.remoteCommand` sends Connect commands over the core's own
 * authenticated session (spclient `connect-state/.../command/from/.../to/...`),
 * which is not rate limited like Web API `PUT /v1/me/player/play`. Every native
 * control call answers "engine not started" until `NativeBridge.start` has run,
 * so this does that once.
 *
 * Nothing here plays audio: no queue is ever loaded and no audio output is
 * registered, so the core's player stays idle. The Connect device the core
 * registers is hidden from the account's device lists
 * (`NativeBridge.setConnectHidden(true)`, set before `start` so the very first
 * registration is already hidden).
 */
internal object NativeControl {
    private const val TAG = "NativeControl"
    private const val PREFS = "bitchord_native_core"
    private const val KEY_DEVICE_ID = "device_id"

    private val lock = Mutex()

    @Volatile private var app: Context? = null
    @Volatile private var started = false

    /** Why the last start attempt failed, for the UI; null when it is up. */
    @Volatile var lastError: String? = null
        private set

    /** The core reports player events through this; control-only ignores them. */
    private val silent = object : NativeEvents {
        override fun onEvent(type: String, uri: String, positionMs: Long) = Unit
    }

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** Native said "engine not started": forget that it was, so the next call starts it. */
    fun reset() {
        started = false
    }

    /** True once the core has an authenticated session that can carry commands. */
    suspend fun ensureStarted(): Boolean = lock.withLock {
        withContext(Dispatchers.IO) { startLocked() }
    }

    private suspend fun startLocked(): Boolean {
        val ctx = app ?: return fail("NativeControl.init() was never called")

        if (started) {
            if (NativeBridge.isConnected) return true
            Log.w(TAG, "core is started but not connected; reconnecting")
            runCatching { NativeBridge.reconnect() }
                .onFailure { Log.w(TAG, "reconnect failed", it) }
            return if (NativeBridge.isConnected) {
                lastError = null
                true
            } else {
                fail("Spotify control session is not connected")
            }
        }

        val token = SpotifySession.accessToken() ?: return fail("not signed in to Spotify")

        // Before start, so the first registration is already hidden.
        NativeBridge.setConnectHidden(true)
        runCatching { NativeBridge.initContext(ctx) }
            .onFailure { Log.w(TAG, "initContext failed (only audio output needs it)", it) }

        val credentialsDir = File(ctx.filesDir, "spotify-core/credentials").apply { mkdirs() }
        val cacheDir = File(ctx.cacheDir, "spotify-core").apply { mkdirs() }

        return try {
            NativeBridge.start(
                clientId = SpotifySession.CLIENT_ID,
                deviceName = "BitChord",
                deviceId = deviceId(ctx),
                accessToken = token,
                credentialsDir = credentialsDir.absolutePath,
                cacheDir = cacheDir.absolutePath,
                language = Locale.getDefault().language,
                bitrateKbps = 320,
                crossfadeMs = 0,
                listener = silent,
            )
            started = true
            lastError = null
            Log.i(TAG, "control session up (hidden Connect device, no audio)")
            true
        } catch (t: Throwable) {
            // A second start in the same process is not a failure: it is already up.
            if (t.message == "engine already started") {
                started = true
                lastError = null
                true
            } else {
                fail(t.message ?: t.javaClass.simpleName, t)
            }
        }
    }

    /** Same id on every launch, so the account never sees a new device each time. */
    private fun deviceId(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.length >= 32 }?.let { return it }
        val fresh = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(KEY_DEVICE_ID, fresh).apply()
        return fresh
    }

    private fun fail(message: String, t: Throwable? = null): Boolean {
        lastError = message
        Log.w(TAG, "control session unavailable: $message", t)
        return false
    }
}
