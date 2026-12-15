package com.music.bitchord.playback.stems

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class FftTest {
    @Test
    fun radixTwoRoundTripPreservesSignal() {
        assertRoundTrip(4096)
    }

    @Test
    fun mixedRadixRoundTripPreservesSignal() {
        assertRoundTrip(6144)
    }

    private fun assertRoundTrip(size: Int) {
        val random = Random(0x51A7)
        val expectedReal = FloatArray(size) { random.nextFloat() * 2f - 1f }
        val expectedImaginary = FloatArray(size) { random.nextFloat() * 2f - 1f }
        val real = expectedReal.copyOf()
        val imaginary = expectedImaginary.copyOf()
        val fft = Fft(size)

        fft.transform(real, imaginary, inverse = false)
        fft.transform(real, imaginary, inverse = true)

        var worst = 0f
        for (i in 0 until size) {
            worst = maxOf(
                worst,
                abs(real[i] / size - expectedReal[i]),
                abs(imaginary[i] / size - expectedImaginary[i]),
            )
        }
        assertTrue("FFT round-trip error for $size points was $worst", worst < 0.0001f)
    }
}
