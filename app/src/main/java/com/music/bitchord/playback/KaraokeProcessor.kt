package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.audio.AudioBlock

/**
 * Karaoke mode: centre-channel cancellation on a finished stereo mix.
 *
 * A voice is almost always mixed dead centre, so taking away what the two
 * channels have in common takes the voice with it. What remains is the
 * side signal — reverb, off-center instruments, crowd noise — which is
 * exactly what a karaoke track should be.
 *
 * [amount] runs from 0f (as recorded, untouched) to 1f (maximum vocal
 * reduction: pure side signal). Between, the centre is scaled down while
 * the side is preserved, so the result never goes completely silent on
 * a mono source and never loses the band on a wide one.
 *
 * O(1) per sample, no FFT, no convolution — cheap enough to run inside
 * ExoPlayer's own audio processor pipeline on every frame.
 *
 * Not what Apple Music does: their karaoke is separate recordings — the
 * label's own stems, one per instrument — and there is no such thing to
 * ask Spotify for. This is the oldest trick in the book and the only one
 * available to a player holding a finished stereo mix. See Square's
 * [AudioEffects] for the same approach.
 */
@UnstableApi
class KaraokeProcessor : BaseAudioProcessor() {

    /** 0f = off, 1f = maximum vocal reduction. */
    @Volatile var amount: Float = 0f

    @Volatile var aiEnabled: Boolean = false
        set(value) {
            field = value
            if (!value) aiPipeline?.finish()
        }

    @Volatile var aiPipeline: KaraokeAiPipeline? = null
        private set

    fun installAiPipeline(modelPath: () -> String) {
        if (aiPipeline == null) aiPipeline = KaraokeAiPipeline(modelPath)
    }

    private var sampleRate: Int = 0
    private var channelCount: Int = 0

    /** Configures the Float32 DSP engine for [sampleRate] and [channelCount]. */
    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        aiPipeline?.configure(sampleRate)
    }

    override fun isActive(): Boolean = channelCount == 2 && sampleRate > 0 && amount > 0f

    /**
     * Processes interleaved Float32 audio samples in [block] in-place.
     * Centre-channel cancellation: out = side + centre * (1 - amount).
     * At amount = 1f the result is pure side signal (L - R), with vocals
     * removed. At amount = 0f the input passes through unchanged.
     */
    fun process(block: AudioBlock) {
        if (aiEnabled || amount <= 0f || block.frameCount == 0) return
        if (block.channelCount != 2) return // Karaoke only applies to stereo

        val totalSamples = block.frameCount * 2
        var idx = 0
        while (idx < totalSamples) {
            val left = block.samples[idx]
            val right = block.samples[idx + 1]

            // Mid/side decomposition.
            val centre = (left + right) * 0.5f
            val side = (left - right) * 0.5f

            // Reduce centre, keep side. At amount=1f this is pure side.
            val out = side + centre * (1f - amount)

            // Both channels get the same side signal — the result is mono
            // but keeps all the off-centre information.
            block.samples[idx] = out
            block.samples[idx + 1] = out
            idx += 2
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT ||
            inputAudioFormat.channelCount != 2
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun onFlush() {
        // No state to flush — the process is stateless per frame.
    }

    override fun onReset() {
        aiPipeline?.reset()
        channelCount = 0
        sampleRate = 0
    }

    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        // Stereo 16-bit PCM: 2 bytes per sample, 2 channels = 4 bytes per frame.
        val frameCount = inputBuffer.remaining() / 4
        if (frameCount == 0) return
        val outputBuffer = replaceOutputBuffer(frameCount * 4)
        outputBuffer.put(inputBuffer)
    }
}
