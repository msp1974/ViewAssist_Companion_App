package com.msp1974.vacompanion.audio

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/** A microphone read with its position in the capture stream, in mono samples. */
class MicFrame internal constructor(val startSample: Long, val samples: ShortArray) {
    val endSample: Long get() = startSample + samples.size
}

/** Keeps an owned PCM history and joins it to future reads under the capture lock. */
internal class WakeAudioBuffer {
    private val history = ArrayDeque<MicFrame>()
    private var nextSample = 0L
    private var activeRun: Run? = null

    @Synchronized
    fun append(samples: ShortArray, reliable: Boolean = true): MicFrame {
        val frame = MicFrame(nextSample, samples.copyOf())
        nextSample = frame.endSample
        if (!reliable) {
            discontinuity()
            return frame
        }
        history.addLast(frame)
        while (history.first().endSample <= nextSample - HISTORY_SAMPLES) {
            history.removeFirst()
        }
        activeRun?.let {
            if (!it.offer(frame.samples)) {
                it.cancel()
                activeRun = null
            }
        }
        return frame
    }

    @Synchronized
    fun discontinuity() {
        history.clear()
        activeRun?.cancel()
        activeRun = null
    }

    @Synchronized
    fun open(boundary: Long): Run? {
        val first = history.firstOrNull()?.startSample ?: return null
        if (boundary > nextSample || boundary - first < MIN_PREFIX_SAMPLES) return null
        val start = maxOf(first, boundary - MAX_PREFIX_SAMPLES)
        val run = Run((boundary - start).toInt())
        for (frame in history) {
            if (frame.endSample <= start) continue
            val offset = (start - frame.startSample).coerceAtLeast(0).toInt()
            if (!run.offer(if (offset == 0) frame.samples else frame.samples.copyOfRange(offset, frame.samples.size))) {
                run.cancel()
                return null
            }
        }
        activeRun?.cancel()
        activeRun = run
        return run
    }

    class Run internal constructor(val boundarySamples: Int) {
        private val channel = Channel<ShortArray>(DetectionBuffer.DEFAULT_CAPACITY_FRAMES)
        val frames = channel.receiveAsFlow()
        @Volatile var isCancelled = false
            private set

        internal fun keepCaptureOpen(job: Job) {
            channel.invokeOnClose { job.cancel() }
        }

        internal fun offer(samples: ShortArray) = channel.trySend(samples).isSuccess

        fun cancel() {
            isCancelled = true
            channel.cancel()
        }
    }

    private companion object {
        const val MIN_PREFIX_SAMPLES = 25_600 // 1.6 s at 16 kHz
        const val MAX_PREFIX_SAMPLES = 32_000 // 2 s
        const val HISTORY_SAMPLES = 40_000 // allow 0.5 s of inference/dispatch latency
    }
}
