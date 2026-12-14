package com.music.bitchord.playback

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** One separated window: the vocal and the instrumental, each as long as the audio that went in. */
internal class SeparatedWindow(
    val vocalLeft: FloatArray,
    val vocalRight: FloatArray,
    val instrumentalLeft: FloatArray,
    val instrumentalRight: FloatArray,
)

/**
 * Vocal separation for a stream that only ever arrives at the speed it is played.
 *
 * A separation model works on a stretch of audio at a time and wants context on both sides of
 * what it is separating, so this holds the stream back, cuts it into overlapping windows, has a
 * worker separate each one, and joins the results with a crossfade through every overlap. What
 * comes out is the same audio, later, as two stems; [poll] mixes them at whatever level the
 * listener has set at that moment, `instrumental + vocal * level`, so a slider answers at once
 * instead of a window late.
 *
 * The first windows are short (3 s, then 5 s) so a track starts after a few seconds and not after
 * a full window, and the rest are 8 s, each overlapping the last by 1 s. The model's cost per
 * window is the same whatever its length (it takes a fixed width), so longer windows are the
 * cheaper ones, and the ramp is the start-up delay traded against that.
 *
 * Every pushed frame comes out of [poll] exactly once and in order: that is the invariant the
 * rest is built on. A window that fails comes out unprocessed rather than missing, [requestFlush]
 * releases what is held back when no more audio is coming, and [abandon] gives up on the model
 * altogether and returns everything still waiting as it arrived.
 *
 * All of it is safe to call from different threads. Separation runs on [executor]; assembling
 * the results happens inside [poll], on the caller's thread.
 *
 * @param separate cuts one window apart, or returns null if it cannot. Called on [executor].
 */
internal class StreamingSeparator(
    private val separate: (left: FloatArray, right: FloatArray, rate: Int) -> SeparatedWindow?,
    private val executor: Executor = defaultExecutor(),
    private val clock: () -> Long = System::nanoTime,
) {
    private class Job(val start: Long, val length: Int, val final: Boolean)

    private class Result(
        val rawLeft: FloatArray,
        val rawRight: FloatArray,
        val window: SeparatedWindow?,
    )

    private class Tail(
        val vocalLeft: FloatArray,
        val vocalRight: FloatArray,
        val instrumentalLeft: FloatArray,
        val instrumentalRight: FloatArray,
    ) {
        val length: Int get() = vocalLeft.size
    }

    private val lock = Any()
    private val results = ConcurrentHashMap<Long, Result>()
    private val jobs = HashMap<Int, Job>()
    private val input = FrameStore()
    private val output = StemQueue()

    private var rate = 44_100
    private var generation = 0

    /** Frames pushed and frames handed out, from the start of this session. */
    private var pushed = 0L
    private var polled = 0L

    private var nextStart = 0L
    private var submitted = 0
    private var assembled = 0

    /** The index of the first window since the last flush, which the length ramp counts from. */
    private var segmentFirst = 0
    private var tail: Tail? = null
    private var flushing = false
    private var abandoned = false
    private var lastPush = clock()
    private var lastGain = 1f

    /** False until the first poll of a session, which starts at the level asked for. */
    private var gainStarted = false

    /** Windows in a row the model could not separate. */
    @Volatile var consecutiveFailures = 0
        private set

    /** True once [abandon] has been called: from here on everything passes through untouched. */
    val isAbandoned: Boolean get() = synchronized(lock) { abandoned }

    /** Sets the stream's sample rate. A different rate than before starts the session over. */
    fun configure(sampleRate: Int) = synchronized(lock) {
        if (sampleRate <= 0 || sampleRate == rate) return@synchronized
        resetLocked()
        rate = sampleRate
    }

    /** Frames pushed that have not come out of [poll] yet. */
    fun bufferedFrames(): Long = synchronized(lock) { pushed - polled }

    /** Whether anything pushed is still on its way out. */
    fun isBusy(): Boolean = synchronized(lock) { pushed > polled }

    /** Adds [frames] stereo frames of interleaved audio to the end of the stream. */
    fun push(samples: FloatArray, frames: Int) = synchronized(lock) {
        if (frames <= 0 || samples.size < frames * 2) return@synchronized
        lastPush = clock()
        pushed += frames
        if (abandoned) {
            output.addRaw(samples, frames)
            return@synchronized
        }
        input.append(samples, frames)
        scheduleLocked()
    }

    /**
     * Releases the audio held back for the next window, for when no more is coming: the end of
     * the queue, or a pause. What is left is separated as one last, shorter window.
     */
    fun requestFlush() = synchronized(lock) { requestFlushLocked() }

    /** [requestFlush], if nothing has been pushed for [idleNanos] and something is waiting. */
    fun flushIfIdle(idleNanos: Long) = synchronized(lock) {
        if (!abandoned && !flushing && pushed > polled && clock() - lastPush > idleNanos) {
            requestFlushLocked()
        }
    }

    /**
     * Fills [out] with up to [maxFrames] frames of interleaved stereo, mixed as
     * `instrumental + vocal * gain`, and returns how many. 0 means nothing is ready yet.
     *
     * [gain] is 1 for the song as it was and 0 for the vocal gone. It is eased in over the frames
     * returned, so moving a slider does not click.
     */
    fun poll(out: FloatArray, maxFrames: Int, gain: Float): Int = synchronized(lock) {
        drainLocked()
        val count = min(min(maxFrames, output.size), out.size / 2)
        if (count <= 0) return@synchronized 0
        val target = gain.coerceIn(0f, 1f)
        // A session's first audio is at the level asked for: easing in from the last
        // session's level would let a little of the vocal through at the start of a track.
        if (!gainStarted) {
            lastGain = target
            gainStarted = true
        }
        val from = lastGain
        for (i in 0 until count) {
            val g = from + (target - from) * ((i + 1).toFloat() / count)
            out[i * 2] = output.instrumentalLeft(i) + g * output.vocalLeft(i)
            out[i * 2 + 1] = output.instrumentalRight(i) + g * output.vocalRight(i)
        }
        output.drop(count)
        polled += count
        lastGain = target
        input.dropBefore(polled)
        count
    }

    /**
     * Gives up on separating: everything still waiting comes out as it went in, in order, and so
     * does everything pushed after. For when the model cannot keep up or keeps failing, so that
     * playback goes on without a gap while the caller moves to something cheaper.
     */
    fun abandon() = synchronized(lock) {
        if (abandoned) return@synchronized
        abandoned = true
        generation++
        results.clear()
        jobs.clear()
        output.clear()
        tail = null
        flushing = false
        // The store starts at the first frame not yet handed out, so all of it is still owed.
        val owed = (pushed - polled).toInt()
        if (owed > 0) {
            val left = FloatArray(owed)
            val right = FloatArray(owed)
            input.copy(polled, owed, left, right)
            output.addRaw(left, right, owed)
        }
        input.clear()
    }

    /** Throws away everything and starts a new session, for a seek or a new track. */
    fun reset() = synchronized(lock) { resetLocked() }

    /** Stops the worker; the instance is finished. */
    fun shutdown() {
        synchronized(lock) { resetLocked() }
        (executor as? java.util.concurrent.ExecutorService)?.shutdownNow()
    }

    // --- scheduling ---------------------------------------------------------------------------

    private fun overlapFrames(): Int = (OVERLAP_SECONDS * rate).toInt()

    private fun windowFrames(index: Int): Int {
        val seconds = when (index - segmentFirst) {
            0 -> FIRST_SECONDS
            1 -> SECOND_SECONDS
            else -> WINDOW_SECONDS
        }
        return (seconds * rate).toInt()
    }

    private fun scheduleLocked() {
        while (true) {
            val length = windowFrames(submitted)
            if (pushed - nextStart < length) return
            submitLocked(nextStart, length, final = false)
            nextStart += length - overlapFrames()
        }
    }

    private fun submitLocked(start: Long, length: Int, final: Boolean) {
        val index = submitted++
        val left = FloatArray(length)
        val right = FloatArray(length)
        input.copy(start, length, left, right)
        jobs[index] = Job(start, length, final)
        val owner = generation
        val sampleRate = rate
        val key = keyOf(owner, index)
        executor.execute {
            val window = try {
                separate(left, right, sampleRate)?.takeIf {
                    it.vocalLeft.size == length && it.vocalRight.size == length &&
                        it.instrumentalLeft.size == length && it.instrumentalRight.size == length
                }
            } catch (t: Throwable) {
                null
            }
            results[key] = Result(left, right, window)
        }
    }

    private fun requestFlushLocked() {
        if (abandoned || flushing || pushed <= polled) return
        flushing = true
        val remaining = pushed - nextStart
        val overlap = if (tail != null) overlapFrames() else 0
        if (remaining > overlap && remaining >= minFrames()) {
            submitLocked(nextStart, remaining.toInt(), final = true)
        } else if (remaining > overlap) {
            // Too short for the model to say anything: out as it came.
            val length = remaining.toInt()
            val left = FloatArray(length)
            val right = FloatArray(length)
            input.copy(nextStart, length, left, right)
            // Order matters: the tail, if any, comes out before these frames.
            jobs[submitted] = Job(nextStart, length, final = true)
            results[keyOf(generation, submitted)] = Result(left, right, null)
            submitted++
        }
    }

    private fun minFrames(): Int = rate / 4

    // --- assembly -----------------------------------------------------------------------------

    private fun drainLocked() {
        while (true) {
            val key = keyOf(generation, assembled)
            val result = results.remove(key) ?: break
            val job = jobs.remove(assembled) ?: break
            assembled++
            assembleLocked(job, result)
        }
        if (flushing && assembled == submitted) {
            tail?.let {
                output.add(it.vocalLeft, it.vocalRight, it.instrumentalLeft, it.instrumentalRight, 0, it.length)
            }
            tail = null
            flushing = false
            // The next window starts where the audio now ends, with no overlap to join.
            nextStart = pushed
            segmentFirst = submitted
        }
        if (results.size > MAX_STALE_RESULTS) {
            results.keys.removeAll { (it shr 32).toInt() != generation }
        }
    }

    private fun assembleLocked(job: Job, result: Result) {
        val length = job.length
        val window = result.window
        if (window == null) {
            consecutiveFailures++
        } else {
            consecutiveFailures = 0
        }
        // A window the model could not separate is the audio as it came: all instrumental.
        val vocalLeft = window?.vocalLeft ?: FloatArray(length)
        val vocalRight = window?.vocalRight ?: FloatArray(length)
        val instrumentalLeft = window?.instrumentalLeft ?: result.rawLeft
        val instrumentalRight = window?.instrumentalRight ?: result.rawRight

        var from = 0
        val held = tail
        if (held != null) {
            val n = min(held.length, length)
            for (k in 0 until n) {
                val toward = (k + 0.5f) / n
                val away = 1f - toward
                output.add(
                    held.vocalLeft[k] * away + vocalLeft[k] * toward,
                    held.vocalRight[k] * away + vocalRight[k] * toward,
                    held.instrumentalLeft[k] * away + instrumentalLeft[k] * toward,
                    held.instrumentalRight[k] * away + instrumentalRight[k] * toward,
                )
            }
            from = n
        }
        val coreEnd = if (job.final) length else max(from, length - overlapFrames())
        output.add(vocalLeft, vocalRight, instrumentalLeft, instrumentalRight, from, coreEnd)
        tail = if (job.final || coreEnd >= length) {
            null
        } else {
            Tail(
                vocalLeft.copyOfRange(coreEnd, length),
                vocalRight.copyOfRange(coreEnd, length),
                instrumentalLeft.copyOfRange(coreEnd, length),
                instrumentalRight.copyOfRange(coreEnd, length),
            )
        }
    }

    private fun resetLocked() {
        generation++
        results.clear()
        jobs.clear()
        input.clear()
        output.clear()
        pushed = 0
        polled = 0
        nextStart = 0
        submitted = 0
        assembled = 0
        segmentFirst = 0
        tail = null
        flushing = false
        abandoned = false
        lastGain = 1f
        gainStarted = false
        lastPush = clock()
        consecutiveFailures = 0
    }

    private fun keyOf(owner: Int, index: Int): Long = (owner.toLong() shl 32) or (index.toLong() and 0xffffffffL)

    companion object {
        const val OVERLAP_SECONDS = 1.0
        const val FIRST_SECONDS = 3.0
        const val SECOND_SECONDS = 5.0
        const val WINDOW_SECONDS = 8.0
        private const val MAX_STALE_RESULTS = 32

        private fun defaultExecutor(): Executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "BitChord-Karaoke-Separator").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
    }
}

/** The input stream, kept from the first frame not yet handed out, as two growable channels. */
private class FrameStore {
    private var left = FloatArray(1 shl 16)
    private var right = FloatArray(1 shl 16)
    private var head = 0
    private var size = 0

    /** The absolute index of the frame at [head]. */
    private var base = 0L

    fun append(interleaved: FloatArray, frames: Int) {
        ensure(frames)
        val end = head + size
        for (i in 0 until frames) {
            left[end + i] = interleaved[i * 2]
            right[end + i] = interleaved[i * 2 + 1]
        }
        size += frames
    }

    fun copy(startAbsolute: Long, length: Int, outLeft: FloatArray, outRight: FloatArray) {
        val offset = (startAbsolute - base).toInt()
        if (offset < 0) return
        val available = (size - offset).coerceAtLeast(0)
        val n = min(length, available)
        System.arraycopy(left, head + offset, outLeft, 0, n)
        System.arraycopy(right, head + offset, outRight, 0, n)
    }

    fun dropBefore(absolute: Long) {
        val drop = (absolute - base).toInt().coerceIn(0, size)
        head += drop
        size -= drop
        base += drop
    }

    fun clear() {
        head = 0
        size = 0
        base = 0
    }

    private fun ensure(extra: Int) {
        if (head + size + extra <= left.size) return
        if (size + extra <= left.size && head > left.size / 2) {
            System.arraycopy(left, head, left, 0, size)
            System.arraycopy(right, head, right, 0, size)
            head = 0
            return
        }
        var capacity = left.size
        while (capacity < size + extra) capacity *= 2
        val newLeft = FloatArray(capacity)
        val newRight = FloatArray(capacity)
        System.arraycopy(left, head, newLeft, 0, size)
        System.arraycopy(right, head, newRight, 0, size)
        left = newLeft
        right = newRight
        head = 0
    }
}

/** The finished stems waiting to be played, four growable channels read from the front. */
private class StemQueue {
    private var vl = FloatArray(1 shl 16)
    private var vr = FloatArray(1 shl 16)
    private var il = FloatArray(1 shl 16)
    private var ir = FloatArray(1 shl 16)
    private var head = 0
    var size = 0
        private set

    fun vocalLeft(i: Int) = vl[head + i]
    fun vocalRight(i: Int) = vr[head + i]
    fun instrumentalLeft(i: Int) = il[head + i]
    fun instrumentalRight(i: Int) = ir[head + i]

    fun add(a: Float, b: Float, c: Float, d: Float) {
        ensure(1)
        val at = head + size
        vl[at] = a
        vr[at] = b
        il[at] = c
        ir[at] = d
        size++
    }

    fun add(
        vocalLeft: FloatArray,
        vocalRight: FloatArray,
        instrumentalLeft: FloatArray,
        instrumentalRight: FloatArray,
        from: Int,
        to: Int,
    ) {
        val n = to - from
        if (n <= 0) return
        ensure(n)
        val at = head + size
        System.arraycopy(vocalLeft, from, vl, at, n)
        System.arraycopy(vocalRight, from, vr, at, n)
        System.arraycopy(instrumentalLeft, from, il, at, n)
        System.arraycopy(instrumentalRight, from, ir, at, n)
        size += n
    }

    /** Audio that was not separated: all of it instrumental, none of it vocal. */
    fun addRaw(interleaved: FloatArray, frames: Int) {
        ensure(frames)
        val at = head + size
        for (i in 0 until frames) {
            vl[at + i] = 0f
            vr[at + i] = 0f
            il[at + i] = interleaved[i * 2]
            ir[at + i] = interleaved[i * 2 + 1]
        }
        size += frames
    }

    fun addRaw(left: FloatArray, right: FloatArray, frames: Int) {
        ensure(frames)
        val at = head + size
        java.util.Arrays.fill(vl, at, at + frames, 0f)
        java.util.Arrays.fill(vr, at, at + frames, 0f)
        System.arraycopy(left, 0, il, at, frames)
        System.arraycopy(right, 0, ir, at, frames)
        size += frames
    }

    fun drop(count: Int) {
        val n = min(count, size)
        head += n
        size -= n
        if (size == 0) head = 0
    }

    fun clear() {
        head = 0
        size = 0
    }

    private fun ensure(extra: Int) {
        if (head + size + extra <= vl.size) return
        if (size + extra <= vl.size && head > vl.size / 2) {
            System.arraycopy(vl, head, vl, 0, size)
            System.arraycopy(vr, head, vr, 0, size)
            System.arraycopy(il, head, il, 0, size)
            System.arraycopy(ir, head, ir, 0, size)
            head = 0
            return
        }
        var capacity = vl.size
        while (capacity < size + extra) capacity *= 2
        vl = grow(vl, capacity)
        vr = grow(vr, capacity)
        il = grow(il, capacity)
        ir = grow(ir, capacity)
        head = 0
    }

    private fun grow(source: FloatArray, capacity: Int): FloatArray {
        val bigger = FloatArray(capacity)
        System.arraycopy(source, head, bigger, 0, size)
        return bigger
    }
}
