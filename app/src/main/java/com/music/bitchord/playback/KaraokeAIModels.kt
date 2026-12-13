package com.music.bitchord.playback

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.security.MessageDigest

object KaraokeAIModels {

    class Model(val fileName: String, val bytes: Long, val sha256: String?)

    private const val RELEASE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/source-separation-models/sherpa-onnx-spleeter-2stems-fp16.tar.bz2"

    val TARBALL = Model(
        "karaoke_spleeter_2stems_fp16.tar.bz2",
        35_271_738,
        null
    )

    val VOCALS = Model("vocals.fp16.onnx", 0, null)
    val ACCOMPANIMENT = Model("accompaniment.fp16.onnx", 0, null)

    private val ALL = listOf(TARBALL)
    val totalBytes: Long = ALL.sumOf { it.bytes }

    sealed interface State {
        data object Ready : State
        data object Missing : State
        data class Downloading(val fraction: Float) : State
        data object Failed : State
    }

    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()

    private const val TAG = "KaraokeAIModels"
    private const val RETRY_AFTER_MS = 2 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var filesDir: File? = null
    private var job: Job? = null
    private var failedAt = 0L

    fun install(context: Context) {
        synchronized(lock) {
            if (filesDir != null) return
            filesDir = context.applicationContext.filesDir
        }
        if (isReady()) _state.value = State.Ready
        scope.launch {
            AppSettings.karaokeAIEnabled.collect { on ->
                if (on) request(force = true)
            }
        }
    }

    fun download() = request(force = true)

    fun delete(): Boolean {
        synchronized(lock) {
            if (job?.isActive == true) return false
            for (model in ALL) {
                fileFor(model)?.delete()
            }
            removeUnpacked()
            failedAt = 0L
            _state.value = State.Missing
        }
        Log.i(TAG, "Karaoke AI model deleted")
        return true
    }

    fun tarballPath(): String {
        val file = fileFor(TARBALL) ?: throw FileNotFoundException("KaraokeAIModels.install was never called")
        if (isPresent(TARBALL)) return file.absolutePath
        request(force = false)
        throw FileNotFoundException("${TARBALL.fileName} has not been downloaded yet")
    }

    fun vocalsPath(): String {
        val file = fileFor(VOCALS)
        if (file != null && file.exists()) return file.absolutePath
        unpackIfNeeded()
        val f = fileFor(VOCALS)!!
        if (f.exists()) return f.absolutePath
        throw FileNotFoundException("vocals.fp16.onnx is not available yet")
    }

    fun accompanimentPath(): String {
        val file = fileFor(ACCOMPANIMENT)
        if (file != null && file.exists()) return file.absolutePath
        unpackIfNeeded()
        val f = fileFor(ACCOMPANIMENT)!!
        if (f.exists()) return f.absolutePath
        throw FileNotFoundException("accompaniment.fp16.onnx is not available yet")
    }

    fun isReady(): Boolean = fileFor(VOCALS)?.exists() == true && fileFor(ACCOMPANIMENT)?.exists() == true

    private fun fileFor(model: Model): File? = filesDir?.let { File(it, model.fileName) }

    private fun isPresent(model: Model): Boolean = fileFor(model)?.length() == model.bytes

    private fun request(force: Boolean) {
        synchronized(lock) {
            if (filesDir == null || job?.isActive == true) return
            if (isReady()) {
                _state.value = State.Ready
                return
            }
            if (!force && failedAt != 0L && SystemClock.elapsedRealtime() - failedAt < RETRY_AFTER_MS) return
            job = scope.launch { fetchMissing() }
        }
    }

    private fun fetchMissing() {
        _state.value = State.Downloading(0f)
        try {
            fetchTarball()
            unpackIfNeeded()
            synchronized(lock) { failedAt = 0L }
            _state.value = State.Ready
            Log.i(TAG, "Karaoke AI model ready")
        } catch (e: Exception) {
            Log.w(TAG, "Karaoke AI model download failed", e)
            synchronized(lock) { failedAt = SystemClock.elapsedRealtime() }
            _state.value = State.Failed
        }
    }

    private fun fetchTarball() {
        val target = fileFor(TARBALL) ?: return
        val part = File(target.parentFile, "${TARBALL.fileName}.part")
        val request = Request.Builder().url(RELEASE_URL).build()
        Log.i(TAG, "Fetching $RELEASE_URL")
        Http.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for karaoke AI model")
            val body = response.body ?: throw IOException("Empty body for karaoke AI model")
            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        read += n
                        if (read > TARBALL.bytes) throw IOException("${TARBALL.fileName} is larger than expected")
                        if (read - lastReport >= 256 * 1024) {
                            lastReport = read
                            _state.value = State.Downloading((read / TARBALL.bytes.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (read != TARBALL.bytes) throw IOException("${TARBALL.fileName} size mismatch ($read bytes)")
            Log.i(TAG, "Karaoke AI tarball downloaded ($read bytes, sha256 $hash)")
        }
        if (!part.renameTo(target)) {
            part.delete()
            throw IOException("Could not move ${TARBALL.fileName} into place")
        }
    }

    private fun unpackIfNeeded() {
        val vocals = fileFor(VOCALS)!!
        val acc = fileFor(ACCOMPANIMENT)!!
        if (vocals.exists() && acc.exists()) return

        val tarball = fileFor(TARBALL) ?: throw FileNotFoundException("Karaoke AI tarball not downloaded")
        FileInputStream(tarball).use { fis ->
            BufferedInputStream(fis).use { bis ->
                BZip2CompressorInputStream(bis).use { bzis ->
                    TarArchiveInputStream(bzis).use { tar ->
                        var entry: TarArchiveEntry?
                        while { entry = tar.nextTarEntry } != null {
                            if (entry.isDirectory) continue
                            val name = entry.name
                            val outFile = when {
                                name.endsWith("vocals.fp16.onnx") -> vocals
                                name.endsWith("accompaniment.fp16.onnx") -> acc
                                else -> continue
                            }
                            tar.entry.outputStream?.let { entryOutput ->
                                outFile.outputStream().use { fileOutput ->
                                    tar.copy(entryOutput, fileOutput)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun removeUnpacked() {
        fileFor(VOCALS)?.delete()
        fileFor(ACCOMPANIMENT)?.delete()
    }

    fun release() {
    }
}
