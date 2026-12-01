package com.music.bitchord.playback

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import java.io.File

/**
 * Android runtime for Spotify's official Soloist ARM64 player.
 *
 * Soloist is Spotify's Linux binary. The small glibc compatibility runtime is
 * fetched from the pinned Square source revision at build time; Spotify's
 * executable itself is downloaded from Spotify's CDN on the device.
 */
internal object SoloistRuntime {
    private const val TAG = "SoloistRuntime"

    fun home(context: Context) = File(context.filesDir, "soloist")
    fun binary(context: Context) = File(home(context), "soloist")
    fun isInstalled(context: Context) = binary(context).isFile

    fun isSupported(context: Context): Boolean =
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
            File(context.applicationInfo.nativeLibraryDir, "libsqlaunch.so").isFile

    fun key(context: Context): String =
        File(home(context), "key").takeIf(File::isFile)?.readText()?.trim().orEmpty()

    fun setKey(context: Context, value: String) {
        val file = File(home(context).apply { mkdirs() }, "key")
        if (value.isBlank()) file.delete() else file.writeText(value.trim())
    }

    private val links = linkedMapOf(
        "ld-linux-aarch64.so.1" to "libsqld.so",
        "libc.so.6" to "libsqc.so",
        "libm.so.6" to "libsqm.so",
        "libpthread.so.0" to "libsqpthread.so",
        "libdl.so.2" to "libsqdl.so",
        "librt.so.1" to "libsqrt.so",
        "libgcc_s.so.1" to "libsqgcc.so",
        "libatomic.so.1" to "libsqatomic.so",
        "libpulse.so.0" to "libsqpulse.so",
    )

    fun install(context: Context): File {
        val dir = home(context).apply { mkdirs() }
        val native = File(context.applicationInfo.nativeLibraryDir)
        val lib = File(dir, "lib")
        val marker = File(dir, "runtime.version")
        if (!marker.isFile || marker.readText() != native.absolutePath || !File(lib, "libc.so.6").exists()) {
            lib.deleteRecursively()
            lib.mkdirs()
            links.forEach { (name, installed) ->
                val target = File(native, installed)
                check(target.isFile) { "Soloist runtime library is missing: $installed" }
                runCatching { android.system.Os.symlink(target.absolutePath, File(lib, name).absolutePath) }
                    .onFailure { Log.w(TAG, "Could not link $name", it) }
            }
            marker.writeText(native.absolutePath)
        }
        File(dir, "data").mkdirs()
        File(dir, "cache").mkdirs()
        writeCertificates(dir)
        writeResolver(context, dir)
        writeQuality(dir, level = 5, normalise = true)
        return dir
    }

    fun command(context: Context, dir: File): List<String> {
        val native = File(context.applicationInfo.nativeLibraryDir)
        return listOf(
            File(native, "libsqlaunch.so").absolutePath,
            binary(context).absolutePath,
            File(native, "libsqld.so").absolutePath,
            "--library-path",
            File(dir, "lib").absolutePath,
            "@BIN",
        )
    }

    fun environment(context: Context, dir: File, env: MutableMap<String, String>) {
        val native = File(context.applicationInfo.nativeLibraryDir)
        env["GLIBC_TUNABLES"] = "glibc.pthread.rseq=0"
        env["SQ_LD_AUDIT"] = File(native, "libsqaudit.so").absolutePath
        env["SQ_LD_PRELOAD"] = File(native, "libsqguard.so").absolutePath
        env["SSL_CERT_FILE"] = File(dir, "ca.pem").absolutePath
        env["HOME"] = dir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
    }

    fun writeResolver(context: Context, dir: File) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val servers = runCatching {
            manager?.getLinkProperties(manager.activeNetwork)?.dnsServers
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
        }.getOrNull().orEmpty().ifEmpty { listOf("1.1.1.1", "1.0.0.1") }
        File(dir, "r").writeText(servers.joinToString("") { "nameserver $it\n" })
    }

    /** Persist Soloist's highest available stream quality and loudness normalization. */
    fun writeQuality(dir: File, level: Int, normalise: Boolean = true) {
        val users = File(dir, "data/settings/Users")
        val wanted = linkedMapOf(
            "audio.play_bitrate_enumeration" to "$level",
            "audio.play_bitrate_non_metered_enumeration" to "$level",
            "audio.play_bitrate_non_metered_migrated" to "true",
            "audio.normalize_v2" to "$normalise",
        )
        users.listFiles().orEmpty().map { File(it, "prefs") }.filter { it.isFile }.forEach { prefs ->
            val kept = prefs.readLines().filter { it.isNotBlank() && it.substringBefore('=') !in wanted.keys }
            prefs.writeText((kept + wanted.map { (key, value) -> "$key=$value" }).joinToString("\n", postfix = "\n"))
        }
    }

    private fun writeCertificates(dir: File) {
        val output = File(dir, "ca.pem")
        val dirs = listOf(
            File("/apex/com.android.conscrypt/cacerts"),
            File("/system/etc/security/cacerts"),
        )
        val source = dirs.firstOrNull { it.isDirectory && !it.list().isNullOrEmpty() } ?: return
        val newest = source.listFiles().orEmpty().maxOfOrNull { it.lastModified() } ?: 0L
        if (output.isFile && output.length() > 0 && output.lastModified() >= newest) return
        val pem = StringBuilder()
        source.listFiles().orEmpty().sortedBy { it.name }.forEach { file ->
            val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
            val begin = text.indexOf("-----BEGIN CERTIFICATE-----")
            val end = text.indexOf("-----END CERTIFICATE-----")
            if (begin >= 0 && end > begin) pem.append(text, begin, end + 25).append('\n')
        }
        if (pem.isNotEmpty()) output.writeText(pem.toString())
    }
}
