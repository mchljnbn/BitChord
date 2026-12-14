package com.music.bitchord.playback

import android.util.Log
import com.music.bitchord.playback.smart.VocalTracker
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Buffered Open-Unmix separator for the decoded PCM path.
 *
 * The model is fixed at 960 STFT frames. We collect one model window, run
 * inference away from the audio callback, then hand the separated PCM back
 * to PrecisionAudioSink. Playback therefore starts after the first window
 * has been analysed; the audio callback never waits for ONNX.
 */
class KaraokeAiPipeline(
    modelPath: () -> String,
    inferenceThreads: () -> Int = { 2 },
) {
    data class OutputWindow(
        val left: FloatArray,
        val right: FloatArray,
        val presentationTimeUs: Long,
        var offsetFrames: Int = 0,
    )

    private data class InputWindow(
        val left: FloatArray,
        val right: FloatArray,
        val presentationTimeUs: Long,
        val vocalLevel: Float,
        val generation: Long,
        val sampleRate: Int,
    )

    private val tracker = VocalTracker(modelPath, inferenceThreads)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "BitChord-Karaoke-AI").apply { isDaemon = true }
    }
    private val ready = ConcurrentLinkedQueue<OutputWindow>()
    private val inFlight = AtomicInteger(0)
    private val lock = Any()

    @Volatile private var generation = 0L
    @Volatile private var sampleRate = 44_100
    private var windowFrames = 0
    private var writeLeft = FloatArray(0)
    private var writeRight = FloatArray(0)
    private var writeFrames = 0
    private var windowStartUs = 0L
    private var windowLevel = 0f

    /** Last inference failure; never silently disguise it as AI-separated audio. */
    @Volatile var lastFailure: String? = null
        private set

    fun configure(rate: Int) {
        if (rate <= 0) return
        synchronized(lock) {
            if (sampleRate == rate && windowFrames > 0) return
            resetLocked()
            sampleRate = rate
            windowFrames = (((VocalTracker.FIXED_FRAMES - 1) * 1024.0) * rate / 44_100.0).roundToInt()
            writeLeft = FloatArray(windowFrames)
            writeRight = FloatArray(windowFrames)
        }
    }

    /** True if accepting this block will not exceed the two-window worker backlog. */
    fun canAccept(frames: Int): Boolean = synchronized(lock) {
        if (windowFrames == 0 || frames <= 0) return true
        val completesWindow = writeFrames + frames >= windowFrames
        !completesWindow || inFlight.get() < MAX_IN_FLIGHT
    }

    /** Copies decoded stereo PCM; returns false without consuming it when the worker is full. */
    fun enqueue(
        samples: FloatArray,
        frames: Int,
        presentationTimeUs: Long,
        vocalLevel: Float,
    ): Boolean = synchronized(lock) {
        if (frames <= 0 || samples.size < frames * 2 || windowFrames <= 0) return false
        if (writeFrames + frames >= windowFrames && inFlight.get() >= MAX_IN_FLIGHT) return false

        var sourceFrame = 0
        while (sourceFrame < frames) {
            if (writeFrames == 0) {
                windowStartUs = presentationTimeUs +
                    sourceFrame * 1_000_000L / sampleRate
                windowLevel = vocalLevel.coerceIn(0f, 1f)
            }
            val count = minOf(frames - sourceFrame, windowFrames - writeFrames)
            for (i in 0 until count) {
                val source = (sourceFrame + i) * 2
                writeLeft[writeFrames + i] = samples[source]
                writeRight[writeFrames + i] = samples[source + 1]
            }
            writeFrames += count
            sourceFrame += count
            if (writeFrames == windowFrames) submitWindowLocked()
        }
        true
    }

    private fun submitWindowLocked() {
        val input = InputWindow(
            left = writeLeft,
            right = writeRight,
            presentationTimeUs = windowStartUs,
            vocalLevel = windowLevel,
            generation = generation,
            sampleRate = sampleRate,
        )
        writeLeft = FloatArray(windowFrames)
        writeRight = FloatArray(windowFrames)
        writeFrames = 0
        inFlight.incrementAndGet()
        executor.execute {
            val output = runCatching {
                tracker.separate(
                    input.left,
                    input.right,
                    input.sampleRate.toDouble(),
                    input.vocalLevel,
                )
            }.onFailure {
                lastFailure = it.message ?: it.javaClass.simpleName
                Log.e(TAG, "Open-Unmix inference failed; passing original audio through", it)
            }.getOrNull()
            if (output == null) {
                if (lastFailure == null) {
                    lastFailure = "Open-Unmix returned no separated audio"
                    Log.e(TAG, lastFailure!!)
                }
            } else {
                lastFailure = null
            }
            // Open-Unmix is the primary separator. If ONNX inference is unavailable,
            // reduce the centre channel instead of passing the untouched singer through.
            // lastFailure remains populated so diagnostics can distinguish this fallback.
            val (left, right) = output ?: fallbackCenterReduction(
                input.left,
                input.right,
                input.vocalLevel,
            )
            if (input.generation == generation) {
                ready.offer(OutputWindow(left, right, input.presentationTimeUs))
                inFlight.decrementAndGet()
            }
        }
    }

    /** Submit the last short window when a track reaches EOF. */
    fun finish() = synchronized(lock) {
        if (writeFrames <= 0) return
        val left = writeLeft.copyOf(writeFrames)
        val right = writeRight.copyOf(writeFrames)
        val input = InputWindow(left, right, windowStartUs, windowLevel, generation, sampleRate)
        writeFrames = 0
        inFlight.incrementAndGet()
        executor.execute {
            val output = runCatching {
                tracker.separate(input.left, input.right, input.sampleRate.toDouble(), input.vocalLevel)
            }.onFailure {
                lastFailure = it.message ?: it.javaClass.simpleName
                Log.e(TAG, "Open-Unmix final window failed; passing original audio through", it)
            }.getOrNull()
            if (output == null) {
                if (lastFailure == null) {
                    lastFailure = "Open-Unmix returned no separated audio"
                    Log.e(TAG, lastFailure!!)
                }
            } else {
                lastFailure = null
            }
            val (outLeft, outRight) = output ?: fallbackCenterReduction(
                input.left,
                input.right,
                input.vocalLevel,
            )
            if (input.generation == generation) {
                ready.offer(OutputWindow(outLeft, outRight, input.presentationTimeUs))
                inFlight.decrementAndGet()
            }
        }
    }

    fun poll(): OutputWindow? = ready.poll()

    fun hasPending(): Boolean = synchronized(lock) {
        inFlight.get() > 0 || ready.isNotEmpty() || writeFrames > 0
    }

    /** Waits only for inference; queued output is drained by the sink afterwards. */
    fun awaitWorker() {
        while (inFlight.get() > 0) Thread.sleep(5)
    }

    fun reset() = synchronized(lock) { resetLocked() }

    private fun resetLocked() {
        generation++
        ready.clear()
        inFlight.set(0)
        writeFrames = 0
        if (windowFrames > 0) {
            writeLeft = FloatArray(windowFrames)
            writeRight = FloatArray(windowFrames)
        }
    }

    private fun fallbackCenterReduction(
        left: FloatArray,
        right: FloatArray,
        vocalLevel: Float,
    ): Pair<FloatArray, FloatArray> {
        val outLeft = FloatArray(left.size)
        val outRight = FloatArray(right.size)
        for (i in left.indices) {
            val centre = (left[i] + right[i]) * 0.5f
            val side = (left[i] - right[i]) * 0.5f
            val value = side + centre * vocalLevel
            outLeft[i] = value
            outRight[i] = value
        }
        return outLeft to outRight
    }

    companion object {
        private const val TAG = "KaraokeAiPipeline"
        private const val MAX_IN_FLIGHT = 2
    }
}
