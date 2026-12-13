package com.music.bitchord.playback

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.music.bitchord.data.settings.AppSettings
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** Reads Soloist's libpulse PCM FIFO and writes it to Android's media output. */
internal object SoloistAudio {
    private const val TAG = "SoloistAudio"
    @Volatile private var reader: Thread? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var sampleRate = 44100
    @Volatile private var channels = 2
    @Volatile private var trackRate = 0
    @Volatile private var trackChannels = 0
    @Volatile private var playing = false

    /**
     * Karaoke for Spotify. Everything Soloist plays is written to the
     * [AudioTrack] below from this pump and goes through no other audio
     * pipeline, so the app's DSP chain never sees it; the vocal reduction has
     * to be applied here, to the PCM on its way to the speaker.
     */
    private val vocalReducer = VocalReducer()

    fun prepare(fifo: File) {
        reader?.let { old ->
            old.interrupt()
            old.join(2_000)
        }
        reader = null
        runCatching { track?.pause(); track?.flush(); track?.release() }
        track = null
        trackRate = 0
        trackChannels = 0
        playing = false
        fifo.parentFile?.mkdirs()
        if (fifo.exists()) fifo.delete()
        android.system.Os.mkfifo(fifo.absolutePath, 384)
    }

    fun open(fifo: File) {
        reader = thread(name = "bitchord-soloist-audio", isDaemon = true) {
            try {
                DataInputStream(BufferedInputStream(FileInputStream(fifo), 64 * 1024)).use { stream -> pump(stream) }
            } catch (t: Throwable) {
                if (!Thread.currentThread().isInterrupted) Log.w(TAG, "PCM reader stopped: ${t.message}")
            } finally {
                runCatching { track?.pause(); track?.flush(); track?.release() }
                track = null
                playing = false
            }
        }
    }

    fun close() {
        reader?.interrupt()
        reader = null
        runCatching { track?.pause(); track?.flush(); track?.release() }
        track = null
        trackRate = 0
        trackChannels = 0
        playing = false
    }

    private fun ensureTrack() {
        val existing = track
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED &&
            trackRate == sampleRate && trackChannels == channels
        ) return
        runCatching { existing?.pause(); existing?.flush(); existing?.release() }
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minimum = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(mask)
                    .build(),
            )
            .setBufferSizeInBytes((minimum * 2).coerceAtLeast(8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = created
        trackRate = sampleRate
        trackChannels = channels
        if (playing) runCatching { created.play() }
    }

    private fun pump(input: DataInputStream) {
        val header = ByteArray(12)
        var isFloat = false
        var data = ByteArray(64 * 1024)
        var shorts = ByteArray(64 * 1024)
        var floats = FloatArray(16 * 1024)
        while (!Thread.currentThread().isInterrupted) {
            input.readFully(header)
            check(header[0] == 'S'.code.toByte() && header[1] == 'Q'.code.toByte() &&
                header[2] == 'P'.code.toByte() && header[3] == 'C'.code.toByte()
            ) { "Invalid Soloist PCM packet" }
            val length = ByteBuffer.wrap(header, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            require(length in 0..(8 * 1024 * 1024)) { "Invalid Soloist PCM packet length: $length" }
            when (header[4].toInt().toChar()) {
                'H' -> {
                    val format = ByteArray(length)
                    input.readFully(format)
                    if (length >= 8) {
                        val b = ByteBuffer.wrap(format).order(ByteOrder.LITTLE_ENDIAN)
                        sampleRate = b.int.coerceIn(8_000, 192_000)
                        channels = b.int.coerceIn(1, 2)
                        isFloat = length >= 12 && b.int == 2
                    }
                    ensureTrack()
                    vocalReducer.configure(sampleRate)
                    Log.i(TAG, "Soloist PCM: $sampleRate Hz, $channels channels, ${if (isFloat) "float" else "16-bit"}")
                }
                'A' -> {
                    if (length > data.size) {
                        data = ByteArray(length)
                        shorts = ByteArray(length)
                    }
                    input.readFully(data, 0, length)
                    ensureTrack()
                    // The Karaoke amount: 0 while it is off, otherwise how much of
                    // the centre to take out. Read per packet so the slider is live.
                    val karaoke = if (channels == 2) AppSettings.karaokeAmount.value else 0f
                    val payload: ByteArray
                    val byteCount: Int
                    if (isFloat) {
                        val count = length / 4
                        if (floats.size < count) floats = FloatArray(count)
                        ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer().get(floats, 0, count)
                        vocalReducer.process(floats, count / 2, karaoke)
                        val target = ByteBuffer.wrap(shorts).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until count) {
                            target.putShort((floats[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                        }
                        payload = shorts
                        byteCount = length / 2
                    } else if (karaoke > 0f || vocalReducer.isFading) {
                        // 16-bit stereo: to float, reduced, and back. Only while Karaoke is
                        // on (or finishing its fade out), so the stream is otherwise untouched.
                        val count = length / 2
                        if (floats.size < count) floats = FloatArray(count)
                        val source = ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until count) floats[i] = source.short / 32768f
                        vocalReducer.process(floats, count / 2, karaoke)
                        val target = ByteBuffer.wrap(shorts).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until count) {
                            target.putShort((floats[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                        }
                        payload = shorts
                        byteCount = length
                    } else {
                        payload = data
                        byteCount = length
                    }
                    val audio = track ?: continue
                    var offset = 0
                    while (offset < byteCount && !Thread.currentThread().isInterrupted) {
                        val count = audio.write(payload, offset, byteCount - offset)
                        if (count <= 0) break
                        offset += count
                    }
                    if (playing && audio.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        runCatching { audio.play() }
                    }
                }
                'R' -> {
                    playing = true
                    ensureTrack()
                    runCatching { track?.play() }
                }
                'P' -> {
                    playing = false
                    runCatching { track?.pause() }
                }
                'F' -> {
                    vocalReducer.reset()
                    runCatching { track?.pause(); track?.flush() }
                }
                else -> {
                    var left = length
                    while (left > 0) {
                        val skipped = input.skipBytes(left)
                        if (skipped <= 0) break
                        left -= skipped
                    }
                }
            }
        }
    }
}
