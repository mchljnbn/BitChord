package com.music.bitchord.playback

import android.os.Process
import android.util.Log
import com.music.bitchord.playback.stems.StemSeparator
import com.music.bitchord.playback.stems.Stems
import kotlin.math.min

/**
 * The on-device vocal separation ([Stems]), run on the PCM Spotify plays.
 *
 * Everything Soloist plays reaches the speaker through [SoloistAudio]'s pump and no other audio
 * pipeline, so the separation that works on ExoPlayer's audio never sees it. This puts the same
 * [StemSeparator] behind the pump, in three parts that never wait on one another:
 *
 *  - the **pump** only feeds it ([feed]): it reads the stream as fast as the model takes it, up to
 *    [MAX_HELD_FRAMES] ahead of what is being heard, so the model always has its next block of
 *    music to work on;
 *  - the **model** separates a block at a time on its own thread;
 *  - a **player thread** of ours takes what is finished, mixed at the listener's level at that
 *    moment, and writes it to the speaker.
 *
 * With the three in one thread, as this first was, the pump stopped to play each block the model
 * handed back, so for that long nothing fed the model, and when the block ran out the next was
 * not ready: the audio ran for a few seconds, stopped, and ran again. Separated, the model works
 * during playback and a cushion of finished audio builds up ahead of the speaker.
 *
 * Playback starts only once there is a cushion ([PREBUFFER_FRAMES] held, which is a few seconds of
 * it separated), so a start takes a few seconds, and a model that stalls for longer than the
 * speaker's own buffer covers waits for the cushion to build again rather than stuttering. A
 * model that keeps stalling ([MAX_UNDERRUNS] in a minute) is given up on until the next seek or
 * track ([disabled]) and the caller carries on with the basic reduction.
 *
 * The audio is counted in and out so that exactly what went in comes out, in order: [finish] plays
 * out what is still held when no more is coming, and nothing the separator is padded with to do it
 * is ever played.
 *
 * @param amount the vocal reduction wanted right now, 0 for none to 1 for all of it.
 * @param playing whether the user wants sound right now; held audio waits while paused.
 * @param speaker takes little-endian 16-bit stereo bytes and their count, and may block.
 * @param speakerBufferFrames how much the speaker itself holds, for [delayFrames].
 */
internal class SoloistStems(
    private val amount: () -> Float,
    private val playing: () -> Boolean,
    private val speaker: (ByteArray, Int) -> Unit,
    private val speakerBufferFrames: () -> Int,
) {

    @Volatile private var engine: StemSeparator? = null

    /** Whether the player thread is wanted: set when it starts, cleared by [close], and so restartable. */
    @Volatile private var running = false
    @Volatile private var generation = 0
    @Volatile private var finishing = false
    @Volatile private var padded = false
    @Volatile private var dry = false

    /** True once the model could not keep up: the caller uses the basic reduction until [reset]. */
    @Volatile var disabled = false
        private set

    /** Frames handed in and frames played, guarded by [counters]. */
    private val counters = Any()
    private var pushed = 0L
    private var pulled = 0L

    private var pcm = ShortArray(CHUNK_FRAMES * 2)
    private val ready = ShortArray(CHUNK_FRAMES * 2)
    private val bytes = ByteArray(CHUNK_FRAMES * 4)
    private val underruns = ArrayDeque<Long>()
    @Volatile private var player: Thread? = null

    /** Whether the model is downloaded and loaded, and has not been given up on. */
    fun available(): Boolean =
        !disabled && Stems.state.value == Stems.State.READY && Stems.current() != null

    /** Whether any audio handed in has not been played yet. */
    fun hasPending(): Boolean = synchronized(counters) { pushed > pulled }

    /**
     * How far behind the decoder what is heard now is, in frames: the audio held back while the
     * model works, and what is queued in the speaker. The playback position is the decoder's, so
     * this is what it is ahead by.
     */
    fun delayFrames(): Long {
        val held = engine ?: return 0L
        if (!hasPending()) return 0L
        return held.latencyFrames().coerceAtLeast(0L) + speakerBufferFrames().coerceAtLeast(0)
    }

    /** A buffer for [frames] stereo frames of 16-bit audio, to be filled and handed to [feed]. */
    fun buffer(frames: Int): ShortArray {
        if (pcm.size < frames * 2) pcm = ShortArray(frames * 2)
        return pcm
    }

    /** Forgets that the model was given up on, for when Karaoke has been turned off and on again. */
    fun clearDisabled() {
        if (disabled && !hasPending()) {
            synchronized(counters) {
                disabled = false
                underruns.clear()
            }
        }
    }

    /**
     * Hands in [frames] frames of interleaved 16-bit stereo from [samples] (normally [buffer]).
     * Returns at once unless the stream is already [MAX_HELD_FRAMES] ahead of what is heard, in
     * which case it waits for the player to catch up a little: the decoder is held back there
     * rather than read ahead without limit.
     */
    fun feed(samples: ShortArray, frames: Int) {
        val separator = separatorFor() ?: return
        startPlayer()
        val owner = generation
        separator.push(samples, frames)
        synchronized(counters) { if (generation == owner) pushed += frames }
        // Held back only while the player is taking audio: paused, nothing would ever make room,
        // and the pump must stay free to read the resume.
        while (running && generation == owner && !finishing && playing() &&
            separator.latencyFrames() > MAX_HELD_FRAMES
        ) {
            sleep(8)
        }
    }

    /**
     * Plays out everything still held, then starts afresh: for when no more audio is coming (the
     * end of the queue) or Karaoke has been turned off or given up, so that what was held is heard
     * before anything newer. With no vocal to take out, or no model to take it out with, what is
     * held comes out as it went in; otherwise it is run through the model with silence behind it,
     * so the last of the song is separated too.
     */
    fun finish() {
        val separator = engine ?: return
        if (!hasPending()) {
            reset(keepDisabled = true)
            return
        }
        val owner = generation
        if (amount() <= 0f || !available()) {
            dry = true
        } else if (!padded) {
            padded = true
            val padding = (separator.targetLatencyFrames + 44_100L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            separator.push(ShortArray(padding * 2), padding)
        }
        finishing = true
        val deadline = System.nanoTime() + FINISH_TIMEOUT_NANOS
        while (running && generation == owner && hasPending() && System.nanoTime() < deadline) {
            // Paused: what is held waits for the resume; the pump has to be free to read it.
            if (!playing()) return
            sleep(10)
        }
        // Having given up on the model stays given up on: only a seek or Karaoke being turned
        // off and on again tries it again.
        if (generation == owner) reset(keepDisabled = true)
    }

    /** A seek or a new track: nothing held is wanted any more. */
    fun reset(keepDisabled: Boolean = false) {
        synchronized(counters) {
            generation++
            engine?.reset()
            pushed = 0L
            pulled = 0L
            finishing = false
            padded = false
            dry = false
            if (!keepDisabled) {
                disabled = false
                underruns.clear()
            }
        }
    }

    fun close() {
        running = false
        player?.interrupt()
        player = null
        synchronized(counters) {
            generation++
            engine?.close()
            engine = null
            pushed = 0L
            pulled = 0L
            finishing = false
            padded = false
            dry = false
        }
    }

    /** The separator for the model in use, a new one when the listener has chosen the other model. */
    private fun separatorFor(): StemSeparator? {
        val net = Stems.current() ?: return null
        val existing = engine
        if (existing != null && existing.model === net) return existing
        synchronized(counters) {
            generation++
            existing?.close()
            pushed = 0L
            pulled = 0L
            finishing = false
            padded = false
            dry = false
        }
        return Stems.separator()?.also { engine = it }
    }

    private fun startPlayer() {
        if (player != null) return
        synchronized(this) {
            if (player != null) return
            running = true
            player = Thread({ playLoop() }, "BitChord-Karaoke-Player").apply {
                isDaemon = true
                start()
            }
        }
    }

    /**
     * Takes finished audio and writes it to the speaker. Never waits on the model: if there is
     * nothing finished it waits for the cushion, and the model carries on meanwhile.
     */
    private fun playLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var started = false
        var seen = -1
        var starvedSince = 0L
        while (running && !Thread.currentThread().isInterrupted) {
            val owner = generation
            if (owner != seen) {
                seen = owner
                started = false
                starvedSince = 0L
            }
            val separator = engine
            val todo = synchronized(counters) { pushed - pulled }
            if (separator == null || todo <= 0L) {
                started = false
                starvedSince = 0L
                sleep(5)
                continue
            }
            val want = min(CHUNK_FRAMES.toLong(), todo).toInt()
            if (dry) {
                val n = synchronized(counters) {
                    if (generation != owner) 0 else separator.drainDry(ready, want).also { pulled += it }
                }
                if (n > 0) emit(n) else sleep(5)
                continue
            }
            if (!started) {
                if (!finishing && separator.latencyFrames() < PREBUFFER_FRAMES) {
                    sleep(5)
                    continue
                }
                started = true
                starvedSince = 0L
            }
            if (!playing()) {
                sleep(10)
                continue
            }
            val n = synchronized(counters) {
                if (generation != owner) 0 else separator.pull(ready, want, amount()).also { pulled += it }
            }
            if (n > 0) {
                emit(n)
                starvedSince = 0L
                continue
            }
            val now = System.nanoTime()
            if (starvedSince == 0L) {
                starvedSince = now
            } else if (!finishing && now - starvedSince > STARVE_NANOS) {
                // The model has fallen further behind than the speaker's own buffer covers.
                started = false
                starvedSince = 0L
                noteUnderrun(now)
            }
            sleep(3)
        }
    }

    private fun noteUnderrun(now: Long) {
        val recent = synchronized(counters) {
            underruns.addLast(now)
            while (underruns.isNotEmpty() && now - underruns.first() > UNDERRUN_WINDOW_NANOS) underruns.removeFirst()
            underruns.size
        }
        Log.w(TAG, "model behind the music: $recent stall(s) in the last minute")
        if (recent >= MAX_UNDERRUNS) {
            Log.w(TAG, "AI vocal separation is too slow on this phone; using the basic reduction")
            disabled = true
        }
    }

    private fun emit(frames: Int) {
        var at = 0
        for (i in 0 until frames * 2) {
            val v = ready[i].toInt()
            bytes[at++] = v.toByte()
            bytes[at++] = (v shr 8).toByte()
        }
        speaker(bytes, frames * 4)
    }

    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val TAG = "SoloistStems"

        /** About 46 ms at 44.1 kHz: what is written to the speaker at a time. */
        const val CHUNK_FRAMES = 2_048

        /**
         * Playback starts once this much is held: the music being worked on plus what the model
         * has finished of it, which is a cushion of two or more seconds of separated audio.
         */
        const val PREBUFFER_FRAMES = 5 * 44_100L

        /** The stream is read no further than this ahead of what is heard. */
        const val MAX_HELD_FRAMES = 7 * 44_100L

        /** Nothing finished for this long: beyond what the speaker's buffer covers. */
        const val STARVE_NANOS = 600_000_000L

        const val MAX_UNDERRUNS = 2
        const val UNDERRUN_WINDOW_NANOS = 60_000_000_000L
        const val FINISH_TIMEOUT_NANOS = 20_000_000_000L
    }
}
