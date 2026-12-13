package com.music.bitchord.playback

import kotlin.math.PI
import kotlin.math.exp

/**
 * Vocal reduction for a finished stereo mix, cheap enough to run inline on the
 * thread that feeds the speaker.
 *
 * A lead vocal is almost always mixed dead centre, so it lives in the mid
 * signal (L + R) / 2 and not in the side signal (L - R) / 2. This takes the
 * mid signal down above a low cutoff and leaves everything else as it was:
 *
 *  - the side signal is untouched, so the stereo instruments, the reverb and
 *    the width of the mix stay;
 *  - the mid signal below [CUTOFF_HZ] is untouched, so the kick and the bass,
 *    which are also centred, stay instead of leaving a thin, hollow track;
 *  - the output is still stereo (mid + side, mid - side), where plain
 *    "subtract the channels" folds the whole track to mono.
 *
 * What this is not: AI separation. A voice that is panned off centre, doubled
 * wide or buried in reverb is reduced less, and any other instrument sharing
 * the centre goes down with it. It is the lightweight mode, and the app says
 * so.
 *
 * [process] changes nothing at all while the amount is zero and has settled,
 * so with Karaoke off the samples leave here exactly as they arrived.
 */
class VocalReducer {

    private var sampleRate = 44_100
    private var lowpass1 = 0f
    private var lowpass2 = 0f

    /** The amount the samples are actually being processed at, glided to the target. */
    private var applied = 0f

    /** True while a reduction is still being faded out, so the caller keeps feeding it. */
    val isFading: Boolean get() = applied >= SETTLED

    /** Sets the stream's rate and forgets all filter state. */
    fun configure(rate: Int) {
        sampleRate = rate.coerceAtLeast(8_000)
        reset()
    }

    /** Forgets filter state and starts from no reduction, so it fades in rather than clicks in. */
    fun reset() {
        lowpass1 = 0f
        lowpass2 = 0f
        applied = 0f
    }

    /**
     * Reduces the vocal in place.
     *
     * @param samples interleaved stereo floats, the left sample of each frame first.
     * @param frames how many stereo frames of [samples] to process.
     * @param amount 0f leaves the mix alone, 1f takes the centre out entirely.
     *   Changes glide over about 20 ms, so moving a slider does not zipper.
     */
    fun process(samples: FloatArray, frames: Int, amount: Float) {
        val target = amount.coerceIn(0f, 1f)
        if (target <= 0f && applied < SETTLED) {
            applied = 0f
            return
        }
        val count = frames.coerceAtMost(samples.size / 2)
        val filter = 1f - exp(-2.0 * PI * CUTOFF_HZ / sampleRate).toFloat()
        val glide = 1f - exp(-1.0 / (GLIDE_SECONDS * sampleRate)).toFloat()
        var low1 = lowpass1
        var low2 = lowpass2
        var level = applied
        var index = 0
        for (frame in 0 until count) {
            val left = samples[index]
            val right = samples[index + 1]
            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f
            // Two one-pole stages: 12 dB an octave, so a centred voice at 1 kHz
            // keeps about 3% of itself in the low band, and a 60 Hz bass keeps ~90%.
            low1 += filter * (mid - low1)
            low2 += filter * (low1 - low2)
            level += (target - level) * glide
            val reducedMid = low2 + (mid - low2) * (1f - level)
            samples[index] = reducedMid + side
            samples[index + 1] = reducedMid - side
            index += 2
        }
        lowpass1 = low1
        lowpass2 = low2
        applied = level
    }

    companion object {
        /** Below this the mid signal is left alone, to keep the kick and the bass. */
        const val CUTOFF_HZ = 200.0

        private const val GLIDE_SECONDS = 0.02

        /** An applied amount under this, with a target of zero, counts as off. */
        private const val SETTLED = 0.0005f
    }
}
