package com.music.bitchord.playback

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** Downloads Spotify's own Soloist executable; it is not bundled in the APK. */
internal object SoloistDownload {
    private const val TAG = "SoloistDownload"
    private const val URL = "https://soloist-builds.spotifycdn.com/soloist_release_arm64.tar.gz"
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    suspend fun fetch(context: Context, force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val target = SoloistRuntime.binary(context)
        val prefs = context.getSharedPreferences("bitchord_soloist", Context.MODE_PRIVATE)
        if (target.isFile && !force &&
            System.currentTimeMillis() - prefs.getLong("last_checked", 0L) < 24L * 60 * 60 * 1000
        ) return@withContext true

        val request = Request.Builder().url(URL).apply {
            prefs.getString("last_modified", null)?.takeIf { target.isFile }?.let {
                header("If-Modified-Since", it)
            }
        }.build()

        try {
            client.newCall(request).execute().use { response ->
                if (response.code == 304 && target.isFile) {
                    prefs.edit().putLong("last_checked", System.currentTimeMillis()).apply()
                    return@withContext true
                }
                check(response.isSuccessful) { "Spotify Soloist download failed (HTTP \${response.code})" }
                val body = response.body ?: error("Spotify returned an empty Soloist archive")
                val temp = File(SoloistRuntime.home(context).apply { mkdirs() }, "soloist.download")
                check(untar(GZIPInputStream(body.byteStream()), temp)) {
                    "Spotify's Soloist archive did not contain its executable"
                }
                check(temp.setExecutable(true, true)) { "Could not mark Soloist executable" }
                if (target.exists() && !target.delete()) error("Could not replace the previous Soloist binary")
                check(temp.renameTo(target)) { "Could not install the Soloist executable" }
                prefs.edit()
                    .putLong("last_checked", System.currentTimeMillis())
                    .putString("last_modified", response.header("Last-Modified"))
                    .apply()
                Log.i(TAG, "Installed Spotify Soloist (\${target.length()} bytes)")
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Soloist download failed", t)
            false
        }
    }

    private fun untar(input: InputStream, output: File): Boolean {
        input.use { tar ->
            val header = ByteArray(512)
            while (readFully(tar, header)) {
                if (header.all { it == 0.toByte() }) return false
                val name = String(header, 0, 100).trimEnd('\u0000').removePrefix("./")
                val size = String(header, 124, 12).trim('\u0000', ' ').toLongOrNull(8) ?: 0L
                val type = header[156].toInt().toChar()
                val padded = ((size + 511L) / 512L) * 512L
                if (name == "soloist" && (type == '0' || type == '\u0000')) {
                    output.outputStream().use { out ->
                        var left = size
                        val buffer = ByteArray(64 * 1024)
                        while (left > 0) {
                            val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (count < 0) return false
                            out.write(buffer, 0, count)
                            left -= count
                        }
                    }
                    return output.length() > 0L
                }
                var skip = padded
                while (skip > 0L) {
                    val count = tar.skip(skip)
                    if (count <= 0L) {
                        if (tar.read() < 0) return false
                        skip--
                    } else skip -= count
                }
            }
        }
        return false
    }

    private fun readFully(input: InputStream, bytes: ByteArray): Boolean {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) return false
            offset += count
        }
        return true
    }
}
