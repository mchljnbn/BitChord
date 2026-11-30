package com.music.bitchord.playback

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer

/**
 * Minimal PCM output for the native librespot sink. Methods are called from
 * native code via JNI reflection; names/signatures must match native/src/sink.rs.
 */
class NativeAudioOutput {
    @Volatile private var track: AudioTrack? = null
    @Volatile private var playing = false
    private var sampleRate = 44100
    private var channels = 2

    @Synchronized
    private fun ensureTrack(sr: Int, ch: Int) {
        if (track != null && sampleRate == sr && channels == ch) return
        runCatching { track?.release() }
        sampleRate = sr
        channels = ch
        val channelMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sr, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes((minBuf * 2).coerceAtLeast(minBuf))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (playing) runCatching { track?.play() }
    }

    fun start() {
        playing = true
        synchronized(this) { runCatching { track?.play() } }
    }

    fun stop() {
        playing = false
        synchronized(this) {
            runCatching {
                track?.pause()
                track?.flush()
            }
        }
    }

    fun write(buffer: ByteBuffer, size: Int, sampleRate: Int, channels: Int) {
        ensureTrack(sampleRate, channels)
        val t = track ?: return
        val bytes = ByteArray(size)
        val dup = buffer.duplicate()
        dup.position(0)
        dup.limit(size)
        dup.get(bytes)
        var off = 0
        while (off < bytes.size) {
            val n = t.write(bytes, off, bytes.size - off)
            if (n <= 0) break
            off += n
        }
    }

    fun writeVoice(buffer: ByteBuffer, size: Int, sampleRate: Int, channels: Int) {
        write(buffer, size, sampleRate, channels)
    }

    fun release() {
        stop()
        synchronized(this) {
            runCatching { track?.release() }
            track = null
        }
    }
}
