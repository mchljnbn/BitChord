package com.music.bitchord.playback

import android.util.Log
import com.music.bitchord.playback.stems.StemSeparator
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.min

/** Adapter for Square's streaming StemSeparator; decoder PCM stays Float32. */
internal class KaraokeAiPipeline(private val separatorProvider: () -> StemSeparator?) {
    data class OutputWindow(
        val left: FloatArray,
        val right: FloatArray,
        val presentationTimeUs: Long,
        var offsetFrames: Int = 0,
    )

    private val ready = ConcurrentLinkedQueue<OutputWindow>()
    private val lock = Any()
    @Volatile private var separator: StemSeparator? = null
    @Volatile private var sampleRate = 44_100
    @Volatile private var reduction = 1f
    private var basePresentationTimeUs = 0L
    private var receivedFrames = 0L
    private var emittedFrames = 0L
    private var finishRequested = false

    @Volatile var lastFailure: String? = null
        private set

    fun configure(rate: Int) {
        if (rate <= 0) return
        synchronized(lock) {
            if (sampleRate == rate) return
            sampleRate = rate
            resetLocked()
        }
    }

    /** Do not consume decoder PCM until the selected Square model is ready. */
    fun canAccept(frames: Int): Boolean {
        if (frames <= 0) return true
        synchronized(lock) {
            if (finishRequested && emittedFrames >= receivedFrames && ready.isEmpty()) resetLocked()
            if (finishRequested) return false
        }
        return runCatching { getSeparator() != null }.getOrDefault(false)
    }

    fun enqueue(samples: FloatArray, frames: Int, presentationTimeUs: Long, vocalLevel: Float): Boolean =
        synchronized(lock) {
            if (frames <= 0 || samples.size < frames * 2 || finishRequested) return false
            val engine = getSeparator() ?: return false
            if (receivedFrames == 0L) basePresentationTimeUs = presentationTimeUs
            reduction = (1f - vocalLevel).coerceIn(0f, 1f)
            val pcm = ShortArray(frames * 2)
            for (i in pcm.indices) pcm[i] = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            try {
                engine.push(pcm, frames)
                receivedFrames += frames
                drainReadyLocked(engine)
                lastFailure = null
                true
            } catch (t: Throwable) {
                lastFailure = t.message ?: t.javaClass.simpleName
                Log.e(TAG, "Square stem separator rejected an audio block", t)
                false
            }
        }

    private fun getSeparator(): StemSeparator? {
        separator?.let { return it }
        val created = separatorProvider() ?: return null
        synchronized(lock) {
            separator?.let { return it }
            separator = created
            return created
        }
    }

    private fun drainReadyLocked(engine: StemSeparator) {
        while (emittedFrames < receivedFrames) {
            val count = min(8192L, receivedFrames - emittedFrames).toInt()
            val pcm = ShortArray(count * 2)
            val pulled = engine.pull(pcm, count, reduction)
            if (pulled <= 0) return
            val left = FloatArray(pulled)
            val right = FloatArray(pulled)
            for (i in 0 until pulled) {
                left[i] = pcm[i * 2] / 32768f
                right[i] = pcm[i * 2 + 1] / 32768f
            }
            val pts = basePresentationTimeUs + emittedFrames * 1_000_000L / sampleRate
            ready.offer(OutputWindow(left, right, pts))
            emittedFrames += pulled
        }
    }

    /** Pad look-ahead at EOF so the last real audio block is emitted. */
    fun finish() = synchronized(lock) {
        if (finishRequested) return
        val engine = separator ?: return
        if (receivedFrames == 0L) return
        finishRequested = true
        runCatching {
            val paddingFrames = (engine.targetLatencyFrames + 44_100L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            engine.push(ShortArray(paddingFrames * 2), paddingFrames)
        }.onFailure {
            lastFailure = it.message ?: it.javaClass.simpleName
            Log.e(TAG, "Could not flush final karaoke audio", it)
        }
        Unit
    }

    fun poll(): OutputWindow? {
        synchronized(lock) { separator?.let { drainReadyLocked(it) } }
        return ready.poll()
    }

    fun hasPending(): Boolean = synchronized(lock) {
        ready.isNotEmpty() || emittedFrames < receivedFrames
    }

    /** Wait only at end-of-stream while Square's worker completes its padded tail. */
    fun awaitWorker() {
        val deadline = System.nanoTime() + 120_000_000_000L
        while (true) {
            val done = synchronized(lock) {
                separator?.let { drainReadyLocked(it) }
                emittedFrames >= receivedFrames
            }
            if (done || System.nanoTime() >= deadline) return
            Thread.sleep(5)
        }
    }

    fun reset() = synchronized(lock) { resetLocked() }

    /** Recreate the stream when the user switches between Square's two models. */
    fun reload() = synchronized(lock) {
        separator?.close()
        separator = null
        ready.clear()
        receivedFrames = 0L
        emittedFrames = 0L
        basePresentationTimeUs = 0L
        finishRequested = false
        lastFailure = null
    }

    private fun resetLocked() {
        ready.clear()
        separator?.reset()
        receivedFrames = 0L
        emittedFrames = 0L
        basePresentationTimeUs = 0L
        finishRequested = false
        lastFailure = null
    }

    companion object { private const val TAG = "KaraokeAiPipeline" }
}
