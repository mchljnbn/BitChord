package com.music.bitchord.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.sin

class StreamingSeparatorTest {

    private val rate = 8_000

    /** Runs each window on the calling thread, so results are there the moment a window is cut. */
    private val inline = Executor { it.run() }

    /** A stand-in for the model: 40% of the signal is "vocal", 60% is "instrumental". */
    private val fortySixty: (FloatArray, FloatArray, Int) -> SeparatedWindow? = { l, r, _ ->
        SeparatedWindow(
            vocalLeft = FloatArray(l.size) { l[it] * 0.4f },
            vocalRight = FloatArray(r.size) { r[it] * 0.4f },
            instrumentalLeft = FloatArray(l.size) { l[it] * 0.6f },
            instrumentalRight = FloatArray(r.size) { r[it] * 0.6f },
        )
    }

    private fun signal(frames: Int): FloatArray {
        val x = FloatArray(frames * 2)
        for (i in 0 until frames) {
            x[i * 2] = sin(i * 0.013f) * 0.5f + sin(i * 0.31f) * 0.2f
            x[i * 2 + 1] = sin(i * 0.017f) * 0.4f - sin(i * 0.27f) * 0.1f
        }
        return x
    }

    /** Pushes [x] in awkward chunk sizes, then flushes, collecting everything that comes out. */
    private fun run(
        separator: StreamingSeparator,
        x: FloatArray,
        gain: Float,
        chunk: Int = 1_237,
    ): FloatArray {
        val frames = x.size / 2
        val out = ArrayList<Float>(x.size)
        val buffer = FloatArray(4_096 * 2)
        fun drain() {
            while (true) {
                val n = separator.poll(buffer, 4_096, gain)
                if (n == 0) break
                for (i in 0 until n * 2) out.add(buffer[i])
            }
        }
        var at = 0
        while (at < frames) {
            val n = minOf(chunk, frames - at)
            separator.push(x.copyOfRange(at * 2, (at + n) * 2), n)
            drain()
            at += n
        }
        separator.requestFlush()
        drain()
        return out.toFloatArray()
    }

    @Test
    fun `at full level the stream comes out as it went in, across every overlap and the flush`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        val x = signal(rate * 31)
        val y = run(separator, x, gain = 1f)
        assertEquals(x.size, y.size)
        var worst = 0f
        for (i in x.indices) worst = maxOf(worst, abs(x[i] - y[i]))
        assertTrue("worst error $worst", worst < 1e-5f)
        assertFalse(separator.isBusy())
    }

    @Test
    fun `with the vocal fully down only the instrumental is left`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        val x = signal(rate * 20)
        val y = run(separator, x, gain = 0f)
        assertEquals(x.size, y.size)
        var worst = 0f
        for (i in x.indices) worst = maxOf(worst, abs(x[i] * 0.6f - y[i]))
        assertTrue("worst error $worst", worst < 1e-5f)
    }

    @Test
    fun `half the vocal sits between the two`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        val x = signal(rate * 12)
        val y = run(separator, x, gain = 0.5f)
        var worst = 0f
        for (i in x.indices) worst = maxOf(worst, abs(x[i] * (0.6f + 0.2f) - y[i]))
        assertTrue("worst error $worst", worst < 1e-5f)
    }

    @Test
    fun `a stream shorter than the first window still comes out whole`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        val x = signal(rate * 2)
        val y = run(separator, x, gain = 1f)
        assertEquals(x.size, y.size)
        for (i in x.indices) assertEquals(x[i], y[i], 1e-5f)
    }

    @Test
    fun `a window the model cannot separate comes out as the audio it was, not as a gap`() {
        val separator = StreamingSeparator({ _, _, _ -> null }, inline).apply { configure(rate) }
        val x = signal(rate * 15)
        val y = run(separator, x, gain = 0f)
        assertEquals(x.size, y.size)
        var worst = 0f
        for (i in x.indices) worst = maxOf(worst, abs(x[i] - y[i]))
        assertTrue("worst error $worst", worst < 1e-5f)
        assertTrue(separator.consecutiveFailures >= 2)
    }

    @Test
    fun `a model that throws is a failed window, not a crash`() {
        val separator = StreamingSeparator({ _, _, _ -> error("model gone") }, inline).apply { configure(rate) }
        val x = signal(rate * 8)
        val y = run(separator, x, gain = 0f)
        assertEquals(x.size, y.size)
    }

    @Test
    fun `a result of the wrong length is treated as a failure`() {
        val separator = StreamingSeparator(
            { _, _, _ -> SeparatedWindow(FloatArray(3), FloatArray(3), FloatArray(3), FloatArray(3)) },
            inline,
        ).apply { configure(rate) }
        val x = signal(rate * 8)
        val y = run(separator, x, gain = 0f)
        assertEquals(x.size, y.size)
    }

    @Test
    fun `abandoning hands back everything still owed, as it arrived, and passes the rest through`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        val x = signal(rate * 14)
        val frames = x.size / 2
        val out = ArrayList<Float>()
        val buffer = FloatArray(2_000 * 2)

        // Push 10 s, take only part of it back, then give up.
        val first = rate * 10
        separator.push(x.copyOfRange(0, first * 2), first)
        val some = separator.poll(buffer, 2_000, 1f)
        for (i in 0 until some * 2) out.add(buffer[i])
        separator.abandon()
        assertTrue(separator.isAbandoned)

        // And what comes next goes straight through.
        separator.push(x.copyOfRange(first * 2, x.size), frames - first)
        while (true) {
            val n = separator.poll(buffer, 2_000, 0f)
            if (n == 0) break
            for (i in 0 until n * 2) out.add(buffer[i])
        }
        assertEquals(x.size, out.size)
        // The first part was processed at full level, so it is the song as it was; the rest is raw.
        for (i in x.indices) assertEquals("sample $i", x[i], out[i], 1e-5f)
    }

    @Test
    fun `reset forgets everything`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        separator.push(signal(rate * 5), rate * 5)
        assertTrue(separator.isBusy())
        separator.reset()
        assertFalse(separator.isBusy())
        assertEquals(0L, separator.bufferedFrames())
        val buffer = FloatArray(1_000 * 2)
        assertEquals(0, separator.poll(buffer, 1_000, 1f))
    }

    @Test
    fun `a stream that goes quiet is flushed once it has been idle long enough`() {
        var now = 0L
        val separator = StreamingSeparator(fortySixty, inline, clock = { now }).apply { configure(rate) }
        val x = signal(rate * 2)
        separator.push(x, rate * 2)
        val buffer = FloatArray(4_096 * 2)
        // A window is 3 s and only 2 s are there: nothing comes out while it waits.
        assertEquals(0, separator.poll(buffer, 4_096, 1f))

        separator.flushIfIdle(500_000_000L)
        assertEquals(0, separator.poll(buffer, 4_096, 1f))

        now += 1_000_000_000L
        separator.flushIfIdle(500_000_000L)
        var total = 0
        while (true) {
            val n = separator.poll(buffer, 4_096, 1f)
            if (n == 0) break
            total += n
        }
        assertEquals(rate * 2, total)
    }

    @Test
    fun `audio pushed after a flush carries on from where it ended`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        val a = signal(rate * 4)
        val b = signal(rate * 9)
        val buffer = FloatArray(4_096 * 2)
        val out = ArrayList<Float>()
        fun drain() {
            while (true) {
                val n = separator.poll(buffer, 4_096, 1f)
                if (n == 0) break
                for (i in 0 until n * 2) out.add(buffer[i])
            }
        }
        separator.push(a, rate * 4)
        separator.requestFlush()
        drain()
        separator.push(b, rate * 9)
        separator.requestFlush()
        drain()
        assertEquals(a.size + b.size, out.size)
        for (i in a.indices) assertEquals(a[i], out[i], 1e-5f)
        for (i in b.indices) assertEquals(b[i], out[a.size + i], 1e-5f)
    }

    @Test
    fun `a change of level is eased in rather than stepped`() {
        val separator = StreamingSeparator(fortySixty, inline).apply { configure(rate) }
        val frames = rate * 4
        val x = FloatArray(frames * 2) { 0.5f }
        separator.push(x, frames)
        val buffer = FloatArray(2_000 * 2)
        // The session starts at full level; then the listener drags the vocal down.
        assertEquals(100, separator.poll(buffer, 100, 1f))
        val n = separator.poll(buffer, 2_000, 0f)
        assertTrue(n > 100)
        // 0.6 * 0.5 + gain * 0.4 * 0.5: from 0.5 down to 0.3 over this chunk, never jumping.
        var biggestStep = 0f
        for (i in 1 until n) biggestStep = maxOf(biggestStep, abs(buffer[i * 2] - buffer[(i - 1) * 2]))
        assertTrue("step $biggestStep", biggestStep < 0.01f)
        assertTrue(buffer[(n - 1) * 2] < 0.31f)
    }
}
