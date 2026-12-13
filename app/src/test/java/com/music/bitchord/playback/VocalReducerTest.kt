package com.music.bitchord.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class VocalReducerTest {

    private val rate = 44_100

    /** Runs [seconds] of the given tone through the reducer in 1024-frame blocks and returns the last half second. */
    private fun run(
        amount: Float,
        hz: Double,
        leftGain: Float,
        rightGain: Float,
        seconds: Int = 2,
    ): Pair<FloatArray, FloatArray> {
        val reducer = VocalReducer().apply { configure(rate) }
        val total = rate * seconds
        val keep = rate / 2
        val outLeft = FloatArray(keep)
        val outRight = FloatArray(keep)
        var frame = 0
        while (frame < total) {
            val n = minOf(1024, total - frame)
            val block = FloatArray(n * 2)
            for (i in 0 until n) {
                val v = sin(2.0 * PI * hz * (frame + i) / rate).toFloat() * 0.5f
                block[i * 2] = v * leftGain
                block[i * 2 + 1] = v * rightGain
            }
            reducer.process(block, n, amount)
            for (i in 0 until n) {
                val at = frame + i - (total - keep)
                if (at >= 0) {
                    outLeft[at] = block[i * 2]
                    outRight[at] = block[i * 2 + 1]
                }
            }
            frame += n
        }
        return outLeft to outRight
    }

    private fun rms(x: FloatArray): Double = sqrt(x.sumOf { (it * it).toDouble() } / x.size)

    private val inputRms = 0.5 / sqrt(2.0)

    @Test
    fun `a centred voice-band tone is taken well down at full reduction`() {
        val (left, right) = run(amount = 1f, hz = 1_000.0, leftGain = 1f, rightGain = 1f)
        assertTrue("left ${rms(left)}", rms(left) < inputRms * 0.1)
        assertTrue("right ${rms(right)}", rms(right) < inputRms * 0.1)
    }

    @Test
    fun `a centred bass note is kept`() {
        val (left, _) = run(amount = 1f, hz = 60.0, leftGain = 1f, rightGain = 1f)
        assertTrue("left ${rms(left)}", rms(left) > inputRms * 0.8)
    }

    @Test
    fun `an instrument panned hard to one side is mostly kept`() {
        val (left, _) = run(amount = 1f, hz = 1_000.0, leftGain = 1f, rightGain = 0f)
        // Half the signal is mid and goes; the side half stays.
        assertTrue("left ${rms(left)}", rms(left) > inputRms * 0.4)
    }

    @Test
    fun `the output stays stereo`() {
        val (left, right) = run(amount = 1f, hz = 1_000.0, leftGain = 1f, rightGain = 0.2f)
        var differs = false
        for (i in left.indices) if (kotlin.math.abs(left[i] - right[i]) > 1e-3f) differs = true
        assertTrue(differs)
    }

    @Test
    fun `half reduction sits between none and full`() {
        val full = rms(run(1f, 1_000.0, 1f, 1f).first)
        val half = rms(run(0.5f, 1_000.0, 1f, 1f).first)
        assertTrue("half $half full $full", half > full && half < inputRms * 0.7)
    }

    @Test
    fun `zero amount leaves the samples exactly as they were`() {
        val reducer = VocalReducer().apply { configure(rate) }
        val block = FloatArray(2048) { sin(it * 0.01f) * 0.4f }
        val copy = block.copyOf()
        reducer.process(block, 1024, 0f)
        assertArrayEquals(copy, block, 0f)
    }

    @Test
    fun `reset starts from no reduction`() {
        val reducer = VocalReducer().apply { configure(rate) }
        val warm = FloatArray(8192) { 0.3f }
        reducer.process(warm, 4096, 1f)
        reducer.reset()
        val block = FloatArray(2) { 0.3f }
        reducer.process(block, 1, 1f)
        // The first frame after a reset is essentially untouched: it fades in.
        assertTrue(kotlin.math.abs(block[0] - 0.3f) < 0.01f)
    }
}
