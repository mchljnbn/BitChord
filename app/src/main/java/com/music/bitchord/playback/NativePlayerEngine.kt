package com.music.bitchord.playback

import android.content.Context
import com.music.bitchord.auth.SpotifySession
import dev.lelonio.square.nativecore.NativeBridge
import dev.lelonio.square.nativecore.NativeEvents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

object NativePlayerEngine : NativeEvents {
    @Volatile var started = false
        private set
    private var appContext: Context? = null
    private var audioOutput: NativeAudioOutput? = null
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<NativeEvents>()
    private val startLock = Mutex()

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        runCatching { NativeBridge.initContext(ctx) }
        val out = NativeAudioOutput()
        audioOutput = out
        runCatching { NativeBridge.setAudioOutput(out) }
    }

    fun addListener(listener: NativeEvents) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: NativeEvents) { listeners.remove(listener) }

    suspend fun ensureStarted(): Boolean = startLock.withLock {
        if (started && runCatching { NativeBridge.isConnected }.getOrDefault(false)) return@withLock true
        val ctx = appContext ?: return@withLock false
        val token = SpotifySession.accessToken() ?: return@withLock false
        val cacheDir = File(ctx.cacheDir, "librespot").apply { mkdirs() }.absolutePath
        val credsDir = File(ctx.filesDir, "librespot").apply { mkdirs() }.absolutePath
        val deviceId = deviceId(ctx)
        return@withLock withContext(Dispatchers.IO) {
            runCatching {
                if (!started) {
                    NativeBridge.start(
                        clientId = SpotifySession.CLIENT_ID,
                        deviceName = android.os.Build.MODEL ?: "BitChord",
                        deviceId = deviceId,
                        accessToken = token,
                        credentialsDir = credsDir,
                        cacheDir = cacheDir,
                        language = java.util.Locale.getDefault().language.ifBlank { "en" },
                        bitrateKbps = 320,
                        crossfadeMs = 0,
                        listener = this@NativePlayerEngine,
                    )
                    started = true
                }
                true
            }.getOrElse { e ->
                if (e.message?.contains("already started") == true) {
                    started = true
                    true
                } else {
                    android.util.Log.e("NativePlayerEngine", "Failed to start librespot", e)
                    false
                }
            }
        }
    }

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("bitchord_librespot", Context.MODE_PRIVATE)
        val existing = prefs.getString("device_id", null)
        if (!existing.isNullOrBlank()) return existing
        val id = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    override fun onEvent(type: String, uri: String, positionMs: Long) {
        for (l in listeners) runCatching { l.onEvent(type, uri, positionMs) }
    }
}
