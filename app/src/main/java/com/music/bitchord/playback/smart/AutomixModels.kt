package com.music.bitchord.playback.smart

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
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

/**
 * Automix's two ONNX models, fetched once from a GitHub release instead of
 * riding in every APK.
 *
 * They are 31 MB between them, and most installs never turn Automix on, so
 * shipping them made every download and every update a third larger for a
 * feature few use. They are fetched the first time Automix is switched on (or
 * at launch, if it already is) into the same `filesDir` paths the APK used to
 * unpack them to — so anyone who had Automix running before keeps their copies
 * and downloads nothing.
 *
 * Until both are on disk the trackers simply find no model, and Automix falls
 * back to plain crossfades, exactly as it does for any other analysis failure.
 */
object AutomixModels {

    class Model(val fileName: String, val bytes: Long, val sha256: String)

    /**
     * The weights come from the latest app release, attached as
     * `model_<file>` so they list below the APKs. Every release must attach
     * both files under those names, or Automix cannot download them until one
     * does (the update checker only picks up `.apk` assets, so they never
     * confuse it). A copy is only kept if it matches the size and SHA-256
     * below, so new weights need a new app version, not just new assets. On
     * disk they keep the plain names.
     */
    private const val RELEASE_URL =
        "https://github.com/kushagrasinghx/BitChord/releases/latest/download/model_"

    val BEAT = Model(
        BeatTracker.MODEL_ASSET,
        23_138_816,
        "7801f9c1adfd5ff193f37ececa3320bf1fda1ddee2bf7de341cea4c25ffd0acd",
    )
    val VOCALS = Model(
        VocalTracker.MODEL_ASSET,
        9_054_206,
        "a2be987b55a29bc149d3a6ae99b08175d81f85ee292a8ea21f96c3a473bc94cb",
    )
    private val ALL = listOf(BEAT, VOCALS)

    /** Both models together, for the settings line that says what is being fetched. */
    val totalBytes: Long = ALL.sumOf { it.bytes }

    sealed interface State {
        data object Ready : State
        /** Not on disk, and nothing fetching them: Automix is off, or has not asked yet. */
        data object Missing : State
        data class Downloading(val fraction: Float) : State
        data object Failed : State
    }

    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Vocal-only download state for Karaoke; it must not pull the 23 MB beat model. */
    private val _vocalState = MutableStateFlow<State>(State.Missing)
    val vocalState: StateFlow<State> = _vocalState.asStateFlow()

    private const val TAG = "AutomixModels"

    /** After a failed fetch, how long an analysis pass waits before trying again on its own. */
    private const val RETRY_AFTER_MS = 2 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var filesDir: File? = null
    @Volatile private var appContext: Context? = null
    private var job: Job? = null
    private var failedAt = 0L

    /**
     * Called once at launch. Settles whether the models are already here and,
     * whenever Automix is (or becomes) on without them, starts fetching them.
     */
    fun install(context: Context) {
        synchronized(lock) {
            if (filesDir != null) return
            appContext = context.applicationContext
            filesDir = context.applicationContext.filesDir
        }
        if (ALL.all(::isPresent)) _state.value = State.Ready
        _vocalState.value = if (isPresent(VOCALS) || restoreBundledAsset(VOCALS)) State.Ready else State.Missing
        scope.launch {
            AppSettings.smartFadeEnabled.collect { on ->
                // Switching Automix on is the user asking for it now, so a
                // recent failure does not hold this attempt back.
                if (on) request(force = true)
            }
        }
    }

    /**
     * The path of [model] on disk, for a tracker about to open it.
     *
     * Throws [FileNotFoundException] while it is not there — the trackers treat
     * that like any unreadable model and produce nothing — and makes sure a
     * fetch is under way so a later pass finds it.
     */
    fun path(model: Model): String {
        val file = fileFor(model) ?: throw FileNotFoundException("AutomixModels.install was never called")
        if (isPresent(model) || restoreBundledAsset(model)) {
            if (model === VOCALS) _vocalState.value = State.Ready
            return file.absolutePath
        }
        request(force = false, models = listOf(model))
        throw FileNotFoundException("${model.fileName} has not been downloaded yet")
    }

    /**
     * Some builds already ship a verified model in app/src/main/assets. Prefer
     * that local copy before starting a network download: Karaoke must not
     * silently fall back to centre cancellation merely because the release
     * asset has not been fetched yet.
     *
     * The copy is lazy (only when the model is first requested), streamed to a
     * temporary file, and accepted only when both the published size and hash
     * match. Missing assets simply return false so release downloading remains
     * the normal fallback for models that are not bundled.
     */
    private fun restoreBundledAsset(model: Model): Boolean {
        val context = appContext ?: return false
        val target = fileFor(model) ?: return false
        if (isPresent(model)) return true
        val part = File(target.parentFile, "${model.fileName}.asset.part")
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            context.assets.open(model.fileName).use { input ->
                part.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        copied += count
                        if (copied > model.bytes) throw IOException("${model.fileName} asset is larger than expected")
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (copied != model.bytes || hash != model.sha256) {
                throw IOException("${model.fileName} bundled asset failed verification")
            }
            if (!part.renameTo(target)) throw IOException("Could not install bundled ${model.fileName}")
            Log.i(TAG, "Restored verified bundled model ${model.fileName}")
            true
        }.getOrElse {
            part.delete()
            if (it !is FileNotFoundException) Log.w(TAG, "Bundled model unavailable: ${model.fileName}", it)
            false
        }
    }

    /** Settings' Download / Retry: fetch whatever is missing now, whether or not Automix is on. */
    fun download() = request(force = true)

    /** Downloads only the 9 MB vocal model used by Karaoke. */
    fun downloadVocals() = request(force = true, models = listOf(VOCALS))

    /**
     * Settings' Delete: removes both models (and any half-finished download)
     * to free the space. Refused while a download is running. The caller turns
     * Automix off first, or the next analysis pass would fetch them straight back.
     */
    fun delete(): Boolean {
        synchronized(lock) {
            if (job?.isActive == true) return false
            for (model in ALL) {
                fileFor(model)?.let { file ->
                    file.delete()
                    File(file.parentFile, "${model.fileName}.part").delete()
                }
            }
            failedAt = 0L
            _state.value = State.Missing
            _vocalState.value = State.Missing
        }
        Log.i(TAG, "Automix models deleted")
        return true
    }

    private fun fileFor(model: Model): File? = filesDir?.let { File(it, model.fileName) }

    /**
     * A file of exactly the published size is taken as the model. Every copy
     * this class writes is checked against its SHA-256 before it is renamed
     * into place, and the copies older versions unpacked from the APK are the
     * same bytes; a copy cut short by a crash mid-unpack is the wrong size and
     * gets fetched again.
     */
    private fun isPresent(model: Model): Boolean = fileFor(model)?.length() == model.bytes

    private fun request(force: Boolean, models: List<Model> = ALL) {
        synchronized(lock) {
            if (filesDir == null || job?.isActive == true) return
            if (models.all(::isPresent)) {
                if (models.contains(VOCALS)) _vocalState.value = State.Ready
                if (ALL.all(::isPresent)) _state.value = State.Ready
                return
            }
            if (!force && failedAt != 0L && SystemClock.elapsedRealtime() - failedAt < RETRY_AFTER_MS) return
            job = scope.launch { fetchMissing(models) }
        }
    }

    private fun fetchMissing(requested: List<Model>) {
        val missing = requested.filterNot(::isPresent)
        val total = missing.sumOf { it.bytes }.toFloat().coerceAtLeast(1f)
        var done = 0L
        if (requested == ALL) _state.value = State.Downloading(0f)
        if (requested.contains(VOCALS)) _vocalState.value = State.Downloading(0f)
        try {
            for (model in missing) {
                fetch(model) { read ->
                    if (requested == ALL) {
                        _state.value = State.Downloading(((done + read) / total).coerceIn(0f, 1f))
                    }
                    if (model === VOCALS) {
                        _vocalState.value = State.Downloading((read.toFloat() / model.bytes).coerceIn(0f, 1f))
                    }
                }
                done += model.bytes
                if (model === VOCALS) _vocalState.value = State.Ready
            }
            synchronized(lock) { failedAt = 0L }
            if (ALL.all(::isPresent)) _state.value = State.Ready
            else if (requested == ALL) _state.value = State.Missing
            if (requested.contains(VOCALS)) _vocalState.value = State.Ready
            Log.i(TAG, "Requested model(s) ready: ${missing.joinToString { it.fileName }}")
        } catch (e: Exception) {
            Log.w(TAG, "Model download failed", e)
            synchronized(lock) { failedAt = SystemClock.elapsedRealtime() }
            if (requested == ALL) _state.value = State.Failed
            if (requested.contains(VOCALS)) _vocalState.value = State.Failed
        }
    }

    private fun fetch(model: Model, progress: (Long) -> Unit) {
        val target = fileFor(model) ?: return
        val part = File(target.parentFile, "${model.fileName}.part")
        val url = RELEASE_URL + model.fileName
        val request = Request.Builder().url(url).build()
        Log.i(TAG, "Fetching $url")
        Http.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for ${model.fileName}")
            val body = response.body ?: throw IOException("Empty body for ${model.fileName}")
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
                        if (read > model.bytes) throw IOException("${model.fileName} is larger than expected")
                        if (read - lastReport >= 256 * 1024) {
                            lastReport = read
                            progress(read)
                        }
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (read != model.bytes || hash != model.sha256) {
                part.delete()
                throw IOException("${model.fileName} failed verification ($read bytes, sha256 $hash)")
            }
        }
        if (!part.renameTo(target)) {
            part.delete()
            throw IOException("Could not move ${model.fileName} into place")
        }
        progress(model.bytes)
    }
}
