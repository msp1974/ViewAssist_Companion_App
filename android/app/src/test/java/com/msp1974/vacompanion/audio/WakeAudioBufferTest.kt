package com.msp1974.vacompanion.audio

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeAudioBufferTest {
    @Test
    fun joinsOwnedPcmAcrossInFrameDetectionAndArbitration() = runBlocking {
        val buffer = WakeAudioBuffer()
        val input = ShortArray(1280)
        fun append(index: Int) {
            for (sample in input.indices) input[sample] = (index * input.size + sample).toShort()
            buffer.append(input)
            input.fill(-1)
        }

        repeat(27, ::append)
        val boundary = 33_333L
        val run = checkNotNull(buffer.open(boundary))
        append(27) // During arbitration.
        append(28) // While the listening pipeline is starting.

        val frames = run.frames.take(28).toList().flatMap { it.toList() }
        val start = boundary.toInt() - run.boundarySamples
        assertEquals(32_000, run.boundarySamples)
        assertEquals((start until 29 * 1280).map(Int::toShort), frames)
        assertEquals(boundary.toShort(), frames[run.boundarySamples])
        run.cancel()
    }

    @Test
    fun requiresEnoughRecentContiguousAudioAndDiscardsOnGap() {
        val buffer = WakeAudioBuffer()
        repeat(19) { buffer.append(ShortArray(1280)) }
        assertNull(buffer.open(19 * 1280L))
        val boundary = buffer.append(ShortArray(1280)).endSample
        val run = checkNotNull(buffer.open(boundary))
        assertEquals(25_600, run.boundarySamples)
        assertNull(buffer.open(boundary + 1))

        buffer.discontinuity()
        assertTrue(run.isCancelled)
        repeat(20) { buffer.append(ShortArray(1280)) }
        assertNull(buffer.open(boundary))
        assertEquals(25_600, buffer.open(boundary + 25_600)?.boundarySamples)
    }

    @Test
    fun overflowingRunIsCancelledAndDoesNotAffectItsReplacement() {
        val buffer = WakeAudioBuffer()
        repeat(25) { buffer.append(ShortArray(1280)) }
        val run = checkNotNull(buffer.open(32_000))
        repeat(DetectionBuffer.DEFAULT_CAPACITY_FRAMES) { buffer.append(ShortArray(1280)) }
        assertTrue(run.isCancelled)

        val boundary = buffer.append(ShortArray(1280)).endSample
        val replacement = checkNotNull(buffer.open(boundary))
        run.cancel()
        assertEquals(false, replacement.isCancelled)
        replacement.cancel()
    }
}
