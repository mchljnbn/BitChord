package com.music.bitchord.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import com.music.bitchord.auth.SpotifySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Runs Spotify's official Soloist binary and exposes its local player controls. */
internal object SoloistEngine {
    private const val TAG = "Soloist"
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    /** One place in Soloist's queue: [source] is context, queue or autoplay. */
    data class QueueEntry(val uid: String, val source: String, val uri: String)

    data class State(
        val running: Boolean = false,
        val loggedIn: Boolean = false,
        val active: Boolean = false,
        val status: String = "idle",
        val uri: String? = null,
        val positionMs: Long = 0L,
        /**
         * When [positionMs] was true, on this phone's clock. Soloist states a
         * position at a moment; anything that moves it forward (the player's
         * progress bar, the lyrics) has to count from that moment and not from
         * whenever the next, unrelated event happened to arrive.
         */
        val positionAtMs: Long = 0L,
        val durationMs: Long = 0L,
        val error: String? = null,
        /** Soloist's own queue: what played, newest first, and what comes next, next first. */
        val previous: List<QueueEntry> = emptyList(),
        val upcoming: List<QueueEntry> = emptyList(),
    )

    @Volatile private var app: Context? = null
    @Volatile private var process: Process? = null
    @Volatile private var socket: okhttp3.WebSocket? = null
    @Volatile var deviceId: String? = null
        private set
    @Volatile private var launchInProgress = false
    @Volatile private var launchThread: Thread? = null

    /**
     * Every song length Soloist has told us, by uri: from the song playing and
     * from its queue. A song that comes up without a length of its own (a
     * gapless change often does) is looked up here rather than inheriting the
     * last song's.
     */
    private val knownDurations = ConcurrentHashMap<String, Long>()

    private val ansiColour = Regex("\u001B\\[[;\\d]*m")
    private val deviceLine = Regex("""device_id=([0-9a-f-]{8,})""")
    private val socketLine = Regex("""websocket server listening on 127\.0\.0\.1:(\d+)""")
    private val zeroconfLine = Regex("""ZeroConf service on port (\d+) path (\S+)""")
    private val playingLine = Regex("""playing spotify:track:(\S+) .* \[(\d+):(\d+)(?::(\d+))? / (\d+):(\d+)(?::(\d+))?\]""")

    fun init(context: Context) {
        app = context.applicationContext
        NativeControl.init(context)
    }

    suspend fun ensureStarted(): Boolean {
        val context = app ?: run { Log.w(TAG, "ensureStarted: no app context"); return false }
        if (!SoloistRuntime.isSupported(context)) {
            _state.value = _state.value.copy(error = "Spotify Soloist requires a 64-bit ARM device.")
            Log.w(TAG, "ensureStarted: unsupported device")
            return false
        }
        if (SoloistRuntime.key(context).isBlank()) {
            _state.value = _state.value.copy(error = "Add your Spotify Soloist key in Settings before playing Spotify tracks.")
            Log.w(TAG, "ensureStarted: missing Soloist key")
            return false
        }
        if (process?.isAlive == true && deviceId != null && socket != null && _state.value.loggedIn) {
            Log.i(TAG, "ensureStarted: already running/loggedIn")
            return true
        }
        if (process?.isAlive == true) {
            recoverControlConnection(context)
            if (deviceId != null && socket != null && _state.value.loggedIn) return true
        }
        val hadBinary = SoloistRuntime.isInstalled(context)
        val downloaded = SoloistDownload.fetch(context)
        if (!hadBinary && !downloaded) {
            _state.value = _state.value.copy(error = "Could not download Spotify Soloist. Check your connection and try again.")
            Log.w(TAG, "ensureStarted: download failed")
            return false
        }
        Log.i(TAG, "ensureStarted: starting process (hadBinary=$hadBinary downloaded=$downloaded)")
        start(context)
        repeat(80) {
            if (process?.isAlive == true && socket == null) recoverControlConnection(context)
            if (process?.isAlive == true && deviceId != null && socket != null && _state.value.loggedIn) return true
            if (process?.isAlive == false && !launchInProgress) return false
            delay(250)
        }
        val err = if (process?.isAlive == true) "Open the Spotify app and select BitChord from its Devices list to finish pairing." else "Spotify Soloist did not finish starting. Check its setup and try again."
        _state.value = _state.value.copy(error = err)
        Log.w(TAG, "ensureStarted: timed out alive=${process?.isAlive} deviceId=$deviceId socket=${socket!=null} loggedIn=${_state.value.loggedIn} err=$err")
        return false
    }

    @Synchronized
    fun start(context: Context) {
        app = context.applicationContext
        if (process?.isAlive == true || launchInProgress) return
        if (SoloistRuntime.key(context).isBlank() || !SoloistRuntime.isInstalled(context)) return
        launchInProgress = true
        launchThread = thread(name = "bitchord-soloist-launch", isDaemon = true) {
            try {
                launch(context.applicationContext)
            } catch (t: Throwable) {
                Log.e(TAG, "Could not start Spotify Soloist", t)
                process?.destroy()
                process = null
                SoloistAudio.close()
                SoloistZeroConf.withdraw(context.applicationContext)
                _state.value = _state.value.copy(error = t.message ?: "Could not start Spotify Soloist.")
            } finally {
                launchInProgress = false
                launchThread = null
            }
        }
    }

    private fun launch(context: Context) {
        val dir = SoloistRuntime.install(context)
        val fifo = File(context.cacheDir, "soloist-pcm")
        SoloistAudio.prepare(fifo)
        val builder = ProcessBuilder(
            SoloistRuntime.command(context, dir) + listOf(
                "-n", "BitChord",
                "-D", File(dir, "data").absolutePath,
                "-C", File(dir, "cache").absolutePath,
                "-z", "512",
                "-i", "100",
                "-w", "127.0.0.1:0",
                "-v",
                "-k", SoloistRuntime.key(context),
            ),
        ).directory(dir).redirectErrorStream(true)
        SoloistRuntime.environment(context, dir, builder.environment())
        builder.environment()["SQUARE_PCM_FIFO"] = fifo.absolutePath
        val running = builder.start()
        process = running
        SoloistAudio.open(fifo)
        _state.value = _state.value.copy(running = true, error = null)
        Log.i(TAG, "Spotify Soloist process started")
        running.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { raw ->
                val line = raw.replace(ansiColour, "")
                Log.i(TAG, line)
                deviceLine.find(line)?.let { deviceId = it.groupValues[1] }
                socketLine.find(line)?.let { connect(it.groupValues[1].toInt()) }
                zeroconfLine.find(line)?.let {
                    SoloistZeroConf.announce(context, it.groupValues[1].toInt(), it.groupValues[2])
                }
                if (line.contains("logged in as")) {
                    _state.value = _state.value.copy(loggedIn = true)
                }
                playingLine.find(line)?.let { m ->
                    fun toMs(a: String, b: String, c: String?): Long {
                        return if (c != null) a.toLong() * 3600000L + b.toLong() * 60000L + c.toLong() * 1000L
                        else a.toLong() * 60000L + b.toLong() * 1000L
                    }
                    val posMs = toMs(m.groupValues[2], m.groupValues[3], m.groupValues[4].ifBlank { null })
                    val durMs = toMs(m.groupValues[5], m.groupValues[6], m.groupValues[7].ifBlank { null })
                    val uri = "spotify:track:${m.groupValues[1]}"
                    if (durMs > 0L) knownDurations[uri] = durMs
                    val cur = _state.value
                    // The log's time is whole seconds. It places a song that the control
                    // socket has not placed yet; once the socket has, a rounded-down log
                    // time would only pull the progress bar back by up to a second.
                    val placeFromLog = cur.uri != uri || cur.positionMs <= 0L
                    _state.value = cur.copy(
                        uri = uri,
                        positionMs = if (placeFromLog) posMs else cur.positionMs,
                        positionAtMs = if (placeFromLog) System.currentTimeMillis() else cur.positionAtMs,
                        durationMs = if (durMs > 0L) durMs else if (cur.uri == uri) cur.durationMs else 0L,
                        status = "playing",
                        loggedIn = true,
                    )
                }
            }
        }
        val exit = runCatching { running.waitFor() }.getOrNull()
        Log.w(TAG, "Spotify Soloist exited: $exit")
        if (process === running) {
            process = null
            socket?.close(1000, "Soloist stopped")
            socket = null
            deviceId = null
            SoloistAudio.close()
            SoloistZeroConf.withdraw(context)
            _state.value = State(error = "Spotify Soloist stopped (exit code $exit).")
        }
    }

    @Synchronized
    fun stop() {
        socket?.close(1000, "BitChord stopped Soloist")
        socket = null
        val running = process
        running?.destroy()
        if (running != null && runCatching { running.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false).not()) {
            runCatching { running.destroyForcibly().waitFor(2, TimeUnit.SECONDS) }
        }
        process = null
        launchThread?.takeIf { it !== Thread.currentThread() }?.let { worker ->
            runCatching { worker.join(2_500) }
        }
        launchThread = null
        launchInProgress = false
        deviceId = null
        app?.let { SoloistZeroConf.withdraw(it) }
        SoloistAudio.close()
        _state.value = State()
    }

    private fun connect(port: Int) {
        if (socket != null) return
        val request = Request.Builder().url("ws://localhost:$port").build()
        socket = client.newWebSocket(request, object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                Log.i(TAG, "Connected to Soloist control socket")
                webSocket.send(JSONObject().put("type", "command").put("command", "get_state").toString())
                webSocket.send(JSONObject().put("type", "command").put("command", "get_queue").put("limit", 0).toString())
            }

            override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                runCatching { acceptEvent(JSONObject(text)) }
                    .onFailure { Log.w(TAG, "Could not parse Soloist event", it) }
            }

            override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                Log.w(TAG, "Soloist control socket failed", t)
                if (socket === webSocket) socket = null
            }
        })
    }

    private fun recoverControlConnection(context: Context) {
        val dir = SoloistRuntime.home(context)
        if (deviceId == null) {
            deviceId = File(dir, "data/.device_id").takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotBlank() }
        }
        if (socket == null) {
            val port = File(dir, "data/ws.port").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
            if (port != null && port > 0) {
                Log.i(TAG, "recoverControlConnection: connecting to ws.port=$port")
                connect(port)
            }
        }
        if (!_state.value.loggedIn && deviceId != null && process?.isAlive == true) {
            _state.value = _state.value.copy(loggedIn = true, running = true)
        }
    }

    /**
     * A song's length out of Soloist's entity envelope: the playback decoration's
     * `duration_ms`, else one on the item itself, else 0. `optLong` answers 0 for
     * a missing key rather than null, so the two are tried in turn explicitly.
     */
    private fun durationOf(item: JSONObject?): Long {
        item ?: return 0L
        val decorated = item.optJSONObject("decorations")?.optJSONObject("playback")?.optLong("duration_ms", 0L) ?: 0L
        return if (decorated > 0L) decorated else item.optLong("duration_ms", 0L)
    }

    /** Keeps the lengths of the songs in a queue array (`previous` or `upcoming`). */
    private fun rememberDurations(entries: JSONArray?) {
        if (entries == null) return
        for (i in 0 until entries.length()) {
            val item = entries.optJSONObject(i)?.optJSONObject("item") ?: continue
            val uri = item.optString("uri").takeIf(String::isNotBlank) ?: continue
            val duration = durationOf(item)
            if (duration > 0L) knownDurations[uri] = duration
        }
    }

    /**
     * A queue array as entries: the uid Spotify gave each place, what it came
     * from (context, queue, autoplay) and the track it holds. Used both to
     * show what is next and to name places when a reordered queue is sent back
     * with a Connect `set_queue`.
     */
    private fun entries(list: JSONArray?): List<QueueEntry> =
        (0 until (list?.length() ?: 0)).mapNotNull { i ->
            val entry = list!!.optJSONObject(i) ?: return@mapNotNull null
            val item = entry.optJSONObject("item") ?: return@mapNotNull null
            val uri = item.optString("uri").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val source = entry.optString("source").takeIf(String::isNotBlank) ?: "context"
            QueueEntry(entry.optString("uid", "$i:$uri"), source, uri)
        }

    private var queueAskedAt = 0L

    /** Asks Soloist for the whole queue; a broadcast is cut at ten entries. */
    fun askQueue() {
        val now = System.currentTimeMillis()
        if (now - queueAskedAt < 1_000L) return
        queueAskedAt = now
        command("get_queue", "limit" to 0)
    }

    /**
     * The moment a position was true. Soloist sends it as `timestamp_ms`; it is
     * believed only when it is a plausible recent time on this clock (a stale or
     * future stamp would move the bar the wrong way), otherwise it is now.
     */
    private fun stampOf(position: JSONObject?): Long {
        val now = System.currentTimeMillis()
        val told = position?.optLong("timestamp_ms", 0L) ?: 0L
        return if (told in (now - 8_000L)..now) told else now
    }

    private fun acceptEvent(event: JSONObject) {
        when (event.optString("type")) {
            "auth_state" -> _state.value = _state.value.copy(
                loggedIn = event.optBoolean("logged_in"),
                active = event.optBoolean("is_active", _state.value.active),
            )
            "state", "playback_state", "get_state" -> {
                val item = event.optJSONObject("item")
                val position = event.optJSONObject("position")
                val reportedPos = position?.takeIf { it.has("position_ms") }?.optLong("position_ms")
                val cur = _state.value
                val uri = item?.optString("uri")?.takeIf(String::isNotBlank)
                val changed = uri != cur.uri
                val status = event.optString("status", cur.status)
                // A zero while a song is playing, with no new song, is a race between the
                // log and the socket, not the song starting over: keep counting from
                // the position we had.
                val keepPosition = reportedPos == null ||
                    (!changed && reportedPos <= 0L && cur.status == "playing" && cur.positionMs > 0L && status == "playing")
                val nextPos = if (keepPosition) cur.positionMs else reportedPos ?: 0L
                val nextAt = if (keepPosition) cur.positionAtMs else stampOf(position)
                val reportedDur = durationOf(item)
                if (uri != null && reportedDur > 0L) knownDurations[uri] = reportedDur
                // Its own length, else one learned from the queue, else the song playing
                // before only if it is still the same song: never the last song's.
                val duration = when {
                    reportedDur > 0L -> reportedDur
                    uri != null && knownDurations[uri] != null -> knownDurations.getValue(uri)
                    !changed -> cur.durationMs
                    else -> 0L
                }
                _state.value = cur.copy(
                    loggedIn = true,
                    active = event.optBoolean("is_active", cur.active),
                    status = status,
                    uri = uri,
                    durationMs = duration,
                    positionMs = nextPos,
                    positionAtMs = nextAt,
                )
            }
            "track_changed" -> {
                val item = event.optJSONObject("item")
                val uri = item?.optString("uri")?.takeIf(String::isNotBlank)
                val reportedDur = durationOf(item)
                if (uri != null && reportedDur > 0L) knownDurations[uri] = reportedDur
                _state.value = _state.value.copy(
                    uri = uri,
                    positionMs = 0L,
                    positionAtMs = System.currentTimeMillis(),
                    durationMs = when {
                        reportedDur > 0L -> reportedDur
                        uri != null -> knownDurations[uri] ?: 0L
                        else -> 0L
                    },
                )
            }
            "position_sync" -> event.optJSONObject("position")?.let { position ->
                val pos = position.optLong("position_ms")
                val cur = _state.value
                if (pos > 0L || cur.status != "playing" || cur.positionMs <= 0L) {
                    _state.value = cur.copy(positionMs = pos, positionAtMs = stampOf(position))
                }
            }
            // The queue (asked for on connect, and broadcast when it changes) names the
            // songs coming with their lengths: learned now, so each is known before it plays.
            "queue_changed" -> {
                val previous = entries(event.optJSONArray("previous"))
                val upcoming = entries(event.optJSONArray("upcoming"))
                rememberDurations(event.optJSONArray("previous"))
                rememberDurations(event.optJSONArray("upcoming"))
                val cur = _state.value
                val known = cur.uri?.let { knownDurations[it] }
                _state.value = cur.copy(
                    previous = previous,
                    upcoming = upcoming,
                    durationMs = if (known != null && cur.durationMs <= 0L) known else cur.durationMs,
                )
                // The broadcast is cut at ten either way; ask for the whole
                // queue once more whenever it went past that.
                if (previous.size >= 10 || upcoming.size >= 10) askQueue()
            }
            "playback_changed" -> _state.value = _state.value.copy(
                status = event.optString("status", _state.value.status),
            )
            "device_changed" -> _state.value = _state.value.copy(active = event.optBoolean("is_active"))
            "error" -> {
                val message = event.optString("message")
                Log.w(TAG, "Soloist: $message")
            }
        }
    }

    private fun command(name: String, vararg fields: Pair<String, Any>) {
        val body = JSONObject().put("type", "command").put("command", name)
        fields.forEach { (key, value) -> body.put(key, value) }
        if (socket?.send(body.toString()) != true) Log.w(TAG, "No Soloist socket for command $name")
    }

    suspend fun playList(uris: List<String>, index: Int, positionMs: Long, paused: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val device = deviceId ?: run {
                _state.value = _state.value.copy(error = "Spotify Soloist has not registered its Connect device yet.")
                return@withContext false
            }
            if (uris.isEmpty() || index !in uris.indices) return@withContext false
            // The Connect command goes out over the native core's own session, which only
            // exists once NativeBridge.start has run. Control-only and hidden: Soloist stays
            // the audio player; see NativeControl.
            if (!NativeControl.ensureStarted()) {
                _state.value = _state.value.copy(
                    error = "Spotify control session could not start: ${NativeControl.lastError ?: "unknown error"}",
                )
                return@withContext false
            }
            // Send through the Connect/remote command path (like Square) instead of Web API
            // /me/player/play to avoid 429 rate limits and match Spotify Connect behavior.
            //
            // Spotify 9.2.8 no longer opens a list under an app's own internal name
            // ("Link is not a valid list uri 'spotify:internal:bitchord'"), so the
            // picked song goes on its own — as a song picked from search does — and
            // the rest of the queue follows through `set_queue` once Soloist plays
            // it. This is how Square 2.13 plays a list of its own.
            val at = index.coerceIn(uris.indices)
            val track = uris[at]
            val context = JSONObject()
                .put("uri", track)
                .put("url", "context://$track?spotify-apply-lenses=autoplay")
                .put("metadata", JSONObject())
            val body = JSONObject().put(
                "command",
                JSONObject()
                    .put("endpoint", "play")
                    .put("context", context)
                    .put("play_origin", JSONObject().put("feature_identifier", "bitchord").put("feature_version", "1"))
                    .put(
                        "options",
                        JSONObject()
                            .put("skip_to", JSONObject().put("track_index", 0).put("track_uri", track))
                            .put("seek_to", positionMs.coerceAtLeast(0L))
                            .put("initially_paused", paused)
                            .put(
                                "player_options_override",
                                JSONObject()
                                    .put("shuffling_context", false)
                                    .put("repeating_context", false)
                                    .put("repeating_track", false),
                            ),
                    ),
            )
            var started = false
            for (attempt in 0 until 8) {
                val sent = runCatching {
                    dev.lelonio.square.nativecore.NativeBridge.remoteCommand(device, body.toString())
                }
                if (sent.isSuccess) {
                    _state.value = _state.value.copy(error = null)
                    started = true
                    break
                }
                val message = sent.exceptionOrNull()?.message.orEmpty()
                Log.w(TAG, "play did not reach Soloist (try ${attempt + 1}): $message")
                if (attempt == 7) _state.value = _state.value.copy(error = "Spotify playback failed: $message")
                // The core was torn down underneath us: start it again rather than retry blind.
                if (message.contains("engine not started")) {
                    NativeControl.reset()
                    NativeControl.ensureStarted()
                }
                delay(minOf(750L * (attempt + 1), 3_000L))
            }
            if (!started) return@withContext false
            queueAfter(track, uris.drop(at + 1))
            true
        }

    /**
     * Puts [rest] in Soloist's queue after [track] has started, so the list of
     * our own keeps going in the order BitChord shows it. Called from
     * [playList] once the play was accepted. Blocking.
     */
    private suspend fun queueAfter(track: String, rest: List<String>) {
        if (rest.isEmpty()) return
        val until = System.currentTimeMillis() + 8_000L
        while (_state.value.uri != track && System.currentTimeMillis() < until) delay(150L)
        if (_state.value.uri != track) {
            Log.w(TAG, "queue not set: $track never started")
            return
        }
        // Once the play is Soloist's on the account (its queue revision comes from there).
        delay(500L)
        val next = rest.map { QueueEntry("bc${UUID.randomUUID().toString().replace("-", "").take(12)}", "queue", it) }
        if (!setQueue(emptyList(), next)) Log.w(TAG, "queue not set after $track")
    }

    fun resume() = command("play")
    fun pause() = command("pause")
    fun next() = command("skip_next")
    fun previous() = command("skip_prev")
    fun seek(positionMs: Long) = command("seek", "position_ms" to positionMs.coerceAtLeast(0L))
    fun setShuffle(enabled: Boolean) = command("set_shuffle", "enabled" to enabled)
    fun setRepeat(mode: Int) {
        command("set_repeat_track", "enabled" to (mode == androidx.media3.common.Player.REPEAT_MODE_ONE))
        command("set_repeat_context", "enabled" to (mode == androidx.media3.common.Player.REPEAT_MODE_ALL))
    }

    /** Shows an edited queue at once, until Soloist reports the change back. */
    fun expectQueue(upcoming: List<QueueEntry>) {
        _state.value = _state.value.copy(upcoming = upcoming)
    }

    /**
     * Soloist's queue in a new order, or with songs taken out: a Connect
     * `set_queue` to its device, as the Spotify app sends when its queue is
     * edited. [previous] oldest first, [next] next first. Blocking; call it
     * off the main thread.
     *
     * The app owns the order it draws (see [QueueShuffle]), so a shuffle or a
     * queue edit changes the list under a song that is still playing. Sending
     * the running order keeps what Soloist plays next in step with what the
     * listener sees, without reloading the song.
     */
    fun setQueue(previous: List<QueueEntry>, next: List<QueueEntry>): Boolean {
        val device = deviceId ?: return false
        val revision = runCatching {
            JSONObject(dev.lelonio.square.nativecore.NativeBridge.remoteState())
                .takeIf { it.optString("activeDevice") == device }
                ?.optString("queueRevision")
        }.getOrNull().orEmpty()
        fun tracks(entries: List<QueueEntry>) = JSONArray().apply {
            entries.forEach { entry ->
                put(
                    JSONObject()
                        .put("uri", entry.uri)
                        .put("uid", entry.uid)
                        .put("provider", entry.source)
                        .put(
                            "metadata",
                            JSONObject().apply { if (entry.source == "queue") put("is_queued", "true") },
                        ),
                )
            }
        }
        val body = JSONObject().put(
            "command",
            JSONObject()
                .put("endpoint", "set_queue")
                .put("next_tracks", tracks(next))
                .put("prev_tracks", tracks(previous))
                .put("queue_revision", revision)
                .put("logging_params", JSONObject()),
        )
        val sent = runCatching {
            dev.lelonio.square.nativecore.NativeBridge.remoteCommand(device, body.toString())
        }
        return sent.fold(
            onSuccess = {
                Log.i(TAG, "queue set: ${previous.size} before, ${next.size} next")
                expectQueue(next)
                true
            },
            onFailure = {
                Log.w(TAG, "queue not set: ${it.message}")
                false
            },
        )
    }
}
