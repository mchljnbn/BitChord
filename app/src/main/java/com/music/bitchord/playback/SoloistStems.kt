package com.music.bitchord.playback

import com.music.bitchord.playback.stems.StemSeparator
import com.music.bitchord.playback.stems.Stems
import kotlin.math.min

/**
 * The on-device vocal separation ([Stems]), run on the PCM Spotify plays.
 *
 * Everything Soloist plays reaches the speaker through [SoloistAudio]'s pump and no other audio
 * pipeline, so the separation that works on ExoPlayer's audio never sees it. This puts the same
 * [StemSeparator] into the pump: each packet is pushed in, and whatever the model has finished is
 * pulled out, mixed at the listener's level at that moment, and written to the speaker. The
 * separator holds the music back about two seconds to give the model what it needs; it waits when
 * the model falls behind, so the music is slowed rather than the vocals skipped.
 *
 * Used from the pump's thread only, except [delayFrames], which is read from the UI to keep the
 * playback position true to what is heard.
 *
 * The audio is counted in and out so that exactly what went in comes out, in order: [finish] plays
 * out what is still held when no more is coming, and nothing the separator is padded with to do
 * it is ever played.
 */
internal class SoloistStems {

    @Volatile private var engine: StemSeparator? = null
    private var pushed = 0L
    private var pulled = 0L
    private var pcm = ShortArray(CHUNK_FRAMES * 2)
    private val ready = ShortArray(CHUNK_FRAMES * 2)
    private val bytes = ByteArray(CHUNK_FRAMES * 4)

    /** Whether the model is downloaded and loaded. Otherwise the caller falls back to the basic reduction. */
    fun available(): Boolean = Stems.state.value == Stems.State.READY && Stems.current() != null

    /** Whether any audio handed in has not come out yet. */
    fun hasPending(): Boolean = pushed > pulled

    /**
     * How far behind the decoder what is heard now is, in frames: the audio held while the model
     * works. The playback position is the decoder's, so this is what it is ahead by.
     */
    fun delayFrames(): Long {
        val held = engine ?: return 0L
        return if (pushed > pulled) held.latencyFrames().coerceAtLeast(0L) else 0L
    }

    /** A buffer for [frames] stereo frames of 16-bit audio, to be filled and handed to [feed]. */
    fun buffer(frames: Int): ShortArray {
        if (pcm.size < frames * 2) pcm = ShortArray(frames * 2)
        return pcm
    }

    /**
     * Pushes [frames] frames of interleaved 16-bit stereo from [samples] (normally [buffer]) and
     * writes what is ready. [amount] is how much of the vocal to take out: 1 all of it, 0 none.
     * [sink] takes little-endian 16-bit bytes and their count.
     */
    fun feed(samples: ShortArray, frames: Int, amount: Float, sink: (ByteArray, Int) -> Unit) {
        val separator = separatorFor() ?: return
        separator.push(samples, frames)
        pushed += frames
        pullReady(separator, amount, sink)
    }

    /**
     * Plays out everything still held, then starts afresh: for when no more audio is coming (the
     * end of the queue) or Karaoke has been turned off, so that what was held is heard before
     * anything newer. With no vocal to take out, or no model to take it out with, what is held
     * comes out as it went in; otherwise it is run through the model with silence behind it, so
     * the last of the song is separated too.
     */
    fun finish(amount: Float, sink: (ByteArray, Int) -> Unit) {
        val separator = engine ?: return
        if (pulled >= pushed) {
            reset()
            return
        }
        if (amount <= 0f || !available()) {
            while (pulled < pushed) {
                val want = min(CHUNK_FRAMES.toLong(), pushed - pulled).toInt()
                val n = separator.drainDry(ready, want)
                if (n <= 0) break
                write(n, sink)
                pulled += n
            }
        } else {
            val padding = (separator.targetLatencyFrames + 44_100L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            separator.push(ShortArray(padding * 2), padding)
            val deadline = System.nanoTime() + FINISH_TIMEOUT_NANOS
            while (pulled < pushed && System.nanoTime() < deadline && !Thread.currentThread().isInterrupted) {
                pullReady(separator, amount, sink)
                if (pulled < pushed) {
                    try {
                        Thread.sleep(5)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        reset()
    }

    /** A seek or a new track: nothing held is wanted any more. */
    fun reset() {
        engine?.reset()
        pushed = 0L
        pulled = 0L
    }

    fun close() {
        engine?.close()
        engine = null
        pushed = 0L
        pulled = 0L
    }

    /** The separator for the model in use, a new one when the listener has chosen the other model. */
    private fun separatorFor(): StemSeparator? {
        val net = Stems.current() ?: return null
        val existing = engine
        if (existing != null && existing.model === net) return existing
        existing?.close()
        pushed = 0L
        pulled = 0L
        return Stems.separator()?.also { engine = it }
    }

    private fun pullReady(separator: StemSeparator, amount: Float, sink: (ByteArray, Int) -> Unit) {
        while (pulled < pushed) {
            val want = min(CHUNK_FRAMES.toLong(), pushed - pulled).toInt()
            val n = separator.pull(ready, want, amount)
            if (n <= 0) return
            write(n, sink)
            pulled += n
        }
    }

    private fun write(frames: Int, sink: (ByteArray, Int) -> Unit) {
        var at = 0
        for (i in 0 until frames * 2) {
            val v = ready[i].toInt()
            bytes[at++] = v.toByte()
            bytes[at++] = (v shr 8).toByte()
        }
        sink(bytes, frames * 4)
    }

    private companion object {
        /** About 46 ms at 44.1 kHz: what is written to the speaker at a time. */
        const val CHUNK_FRAMES = 2_048
        const val FINISH_TIMEOUT_NANOS = 15_000_000_000L
    }
}
