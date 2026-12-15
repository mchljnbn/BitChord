package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.stems.StemSeparator

/**
 * Karaoke state and lifecycle for the AI stem separator.
 *
 * Vocal removal is performed by [KaraokeAiPipeline] using Square's MDX-Net
 * or Spleeter model. There is deliberately no centre-channel fallback: when
 * a selected model is unavailable, the source remains untouched.
 */
@UnstableApi
class KaraokeProcessor : BaseAudioProcessor() {

    /** 0f = off, 1f = maximum vocal reduction. */
    @Volatile var amount: Float = 0f

    @Volatile var aiEnabled: Boolean = false
        set(value) {
            val wasEnabled = field
            field = value
            if (wasEnabled && !value) aiPipeline?.finish()
        }

    @Volatile internal var aiPipeline: KaraokeAiPipeline? = null
        private set

    internal fun installAiPipeline(separatorProvider: () -> StemSeparator?) {
        if (aiPipeline == null) aiPipeline = KaraokeAiPipeline(separatorProvider)
    }

    internal fun reloadAiPipeline() {
        aiPipeline?.reload()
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

    /** AI vocal processing is exclusively handled by the streaming stem pipeline. */
    fun process(block: AudioBlock) = Unit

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
