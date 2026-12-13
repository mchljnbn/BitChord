package com.music.bitchord.playback

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.FloatAudioProcessor
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Karaoke AI: genuine neural vocal/instrumental separation using Spleeter 2-stems
 * (Deezer, MIT-licensed) running on-device via ONNX Runtime.
 *
 * Unlike [KaraokeProcessor]'s centre-channel cancellation (which removes
 * everything in the middle of the stereo field, including reverb and
 * off-centre instruments), AI separation uses a trained U-Net to estimate the
 * vocal stem and the accompaniment stem separately, then mixes them according
 * to the listener's chosen vocal level.
 *
 * Inference never runs on the real-time audio callback. A background
 * inference thread reads PCM from an input queue, runs the two ONNX graphs
 * (vocals + accompaniment), and writes separated stems to an output queue.
 * [process] mixes the separated output according to [vocalLevel] and writes
 * it to the audio buffer. If the inference thread falls behind, [process]
 * passes the input through unchanged rather than blocking the callback.
 *
 * The model is loaded lazily via [KaraokeAIModels] and released when AI mode
 * is switched off, freeing its ~70 MB of RAM.
 *
 * Model files: vocals.fp16.onnx + accompaniment.fp16.onnx
 *   from https://github.com/k2-fsa/sherpa-onnx/releases/tag/source-separation-models
 *   (Deezer Spleeter 2-stems, MIT licence; ONNX export Apache-2.0)
 */
class KaraokeProcessorAI : FloatAudioProcessor {

    /** 0f = off, 1f = maximum vocal reduction (pure accompaniment). */
    @Volatile var amount: Float = 0f

    /** How much of the vocal remains in the mix: 0f = muted, 1f = as recorded. */
    @Volatile var vocalLevel: Float = 1f

    /** Whether AI separation is active. When false, basic centre-channel
     * cancellation in [KaraokeProcessor] handles the mix instead. */
    @Volatile var enabled: Boolean = false

    private var sampleRate: Int = 0
    private var channelCount: Int = 0

    /** The ONNX environment, shared across sessions. */
    private val environment = OrtEnvironment.getEnvironment()

    /** Sessions for the two stems, created lazily on first use. */
    @Volatile private var vocalsSession: OrtSession? = null
    @Volatile private var accompanimentSession: OrtSession? = null

    /** Input/output chunk size in samples (per channel). Spleeter works on
     * ~1-second chunks; we use 44100 samples = 1 second at 44.1 kHz. */

    /** Circular buffers for chunked inference. */
    private val inputBuffer = FloatArray(CHUNK_SAMPLES * 2)
    private var inputRead = 0
    private var inputWrite = 0
    private var inputFilled = 0

    private val outputBuffer = FloatArray(CHUNK_SAMPLES * 2)
    private var outputRead = 0
    private var outputWrite = 0
    private var outputFilled = 0

    private val bufferLock = Any()

    /** Background inference thread. */
    @Volatile private var inferenceThread: Thread? = null
    @Volatile private var inferenceRunning = false

    /** Whether the model is loaded and ready. */
    @Volatile var modelReady: Boolean = false
        private set

    /** Configure the processor for [sampleRate] and [channelCount]. */
    override fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
    }

    private fun isActive(): Boolean = enabled && channelCount == 2 && sampleRate > 0 && modelReady

    /** Process one audio block in-place on the real-time thread. */
    override fun process(block: AudioBlock) {
        if (!isActive() || block.frameCount == 0) return
        if (block.channelCount != 2) return

        synchronized(bufferLock) {
            val total = block.frameCount * 2
            var idx = 0
            while (idx < total) {
                inputBuffer[inputWrite] = block.samples[idx]
                inputWrite = (inputWrite + 1) % inputBuffer.size
                idx += 1
            }
            inputFilled = min(inputFilled + total, inputBuffer.size)
            inputRead = (inputRead + total) % inputBuffer.size

            var outIdx = 0
            while (outIdx < total && outputFilled > 0) {
                val vocal = outputBuffer[outputRead]
                val acc = outputBuffer[(outputRead + 1) % outputBuffer.size]
                outputRead = (outputRead + 2) % outputBuffer.size
                outputFilled -= 2

                val mix = vocal * vocalLevel + acc * (1f - vocalLevel)
                block.samples[outIdx] = mix
                block.samples[outIdx + 1] = mix
                outIdx += 2
            }

            while (outIdx < total) {
                outIdx += 2
            }
        }

        if (inputFilled >= CHUNK_SAMPLES * 2 && !inferenceRunning) {
            startInference()
        }
    }

    private fun startInference() {
        if (inferenceThread != null && inferenceThread!!.isAlive) return
        inferenceRunning = true
        inferenceThread = Thread({
            try {
                inferenceLoop()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Karaoke AI inference thread error", e)
            } finally {
                inferenceRunning = false
            }
        }, "KaraokeAI-Inference")
        inferenceThread!!.start()
    }

    private fun inferenceLoop() {
        val vs = vocalsSession ?: return
        val as = accompanimentSession ?: return
        val env = environment

        val inputName = vs.inputNames.first()
        val accInputName = as.inputNames.first()

        while (inferenceRunning) {
            synchronized(bufferLock) {
                if (inputFilled < CHUNK_SAMPLES * 2) {
                    inferenceRunning = false
                    return
                }

                val chunk = FloatArray(CHUNK_SAMPLES * 2)
                var idx = 0
                while (idx < chunk.size) {
                    chunk[idx] = inputBuffer[inputRead]
                    inputRead = (inputRead + 1) % inputBuffer.size
                    inputFilled -= 1
                    idx += 1
                }

                val vocalShape = longArrayOf(1, 2, CHUNK_SAMPLES.toLong())
                val vocalTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(chunk), vocalShape)
                val vocalOutput = vs.run(mapOf(inputName to vocalTensor))
                vocalTensor.close()
                val vocalData = (vocalOutput.get(0).value.value as Array<FloatArray>)[0]
                vocalOutput.close()

                val accTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(chunk), vocalShape)
                val accOutput = as.run(mapOf(accInputName to accTensor))
                accTensor.close()
                val accData = (accOutput.get(0).value.value as Array<FloatArray>)[0]
                accOutput.close()

                var outIdx = 0
                while (outIdx < CHUNK_SAMPLES * 2) {
                    outputBuffer[outputWrite] = vocalData[outIdx]
                    outputWrite = (outputWrite + 1) % outputBuffer.size
                    outputBuffer[outputWrite] = accData[outIdx]
                    outputWrite = (outputWrite + 1) % outputBuffer.size
                    outIdx += 2
                }
                outputFilled = min(outputFilled + CHUNK_SAMPLES * 2, outputBuffer.size)
            }
        }
    }

    fun loadModel(vocalsPath: String, accPath: String) {
        release()
        try {
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
            }
            vocalsSession = environment.createSession(vocalsPath, options)
            accompanimentSession = environment.createSession(accPath, options)
            modelReady = true
            android.util.Log.i(TAG, "Karaoke AI model loaded")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Karaoke AI model load failed", e)
            modelReady = false
            release()
        }
    }

    fun release() {
        inferenceRunning = false
        inferenceThread?.join(1000)
        inferenceThread = null
        vocalsSession?.close()
        vocalsSession = null
        accompanimentSession?.close()
        accompanimentSession = null
        modelReady = false
        synchronized(bufferLock) {
            inputRead = 0
            inputWrite = 0
            inputFilled = 0
            outputRead = 0
            outputWrite = 0
            outputFilled = 0
        }
    }

    override fun flush() {
        synchronized(bufferLock) {
            inputRead = 0
            inputWrite = 0
            inputFilled = 0
            outputRead = 0
            outputWrite = 0
            outputFilled = 0
        }
    }

    override fun reset() {
        sampleRate = 0
        channelCount = 0
        release()
    }

    private companion object {
        private const val TAG = "KaraokeProcessorAI"
        private const val CHUNK_SAMPLES = 44100
    }
}
