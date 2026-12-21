package com.msp1974.vacompanion.satellite

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineMicrophoneTest {
    @Test
    fun negotiatedRunSendsControlPacketsBeforePcmAndTranscribeDoesNotStartAgain() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val frameSent = CompletableDeferred<Unit>()
        val collectorStopped = CompletableDeferred<Unit>()
        val mic = PipelineMicrophone(
            this,
            flow {
                try {
                    emit(shortArrayOf(123))
                    awaitCancellation()
                } finally {
                    collectorStopped.complete(Unit)
                }
            },
            negotiated = true,
            release = { events += "release" },
            sendFrame = {
                events += "pcm:${it.single()}"
                frameSent.complete(Unit)
                true
            },
            onFrameSent = {},
            onInputLost = { events += "lost" },
        )
        try {
            assertFalse(mic.allowsContinuation)
            mic.sendRun(
                sendPackets = {
                    events += "detection"
                    events += "run-pipeline"
                    true
                },
                listen = mic::start,
            )
            withTimeout(2000) { frameSent.await() }
            mic.transcribe { error("Negotiated run already started collecting") }
            assertTrue(mic.allowsContinuation)
        } finally {
            mic.close()
        }
        withTimeout(2000) { collectorStopped.await() }
        mic.close()
        assertEquals(listOf("detection", "run-pipeline", "pcm:123", "release"), events)
    }

    @Test
    fun quietRejectionDoesNotAllowContinuationAndReleasesOnlyItsOwnInput() = runBlocking {
        var releases = 0
        val mic = PipelineMicrophone(
            this, flow { awaitCancellation() }, true,
            release = { releases++ }, sendFrame = { true }, onFrameSent = {}, onInputLost = {},
        )
        mic.sendRun({ true }, mic::start)
        mic.close()
        mic.transcribe { error("Closed run cannot listen") }
        assertFalse(mic.allowsContinuation)
        assertEquals(1, releases)
    }

    @Test
    fun legacyRunWaitsForTranscribe() = runBlocking {
        val frameSent = CompletableDeferred<Unit>()
        val mic = PipelineMicrophone(
            this, flow { emit(shortArrayOf(1)) }, false,
            release = {}, sendFrame = { frameSent.complete(Unit) }, onFrameSent = {}, onInputLost = {},
        )
        try {
            mic.sendRun({ true }) { error("Legacy run must wait for transcribe") }
            assertFalse(frameSent.isCompleted)
            mic.transcribe(mic::start)
            withTimeout(2000) { frameSent.await() }
            assertTrue(mic.allowsContinuation)
        } finally {
            mic.close()
        }
    }

    @Test
    fun earlyLegacyTranscribeCannotStartPcmBeforeRunIsSent() = runBlocking {
        val frameSent = CompletableDeferred<Unit>()
        val mic = PipelineMicrophone(
            this, flow { emit(shortArrayOf(1)) }, false,
            release = {}, sendFrame = { frameSent.complete(Unit) }, onFrameSent = {}, onInputLost = {},
        )
        try {
            mic.transcribe { error("run-pipeline has not been sent") }
            mic.sendRun({
                assertFalse(frameSent.isCompleted)
                true
            }, mic::start)
            withTimeout(2000) { frameSent.await() }
        } finally {
            mic.close()
        }
    }

    @Test
    fun failedRunEnqueueDoesNotStartNegotiatedPcm() = runBlocking {
        val mic = PipelineMicrophone(
            this, flow { error("PCM must not start") }, true,
            release = {}, sendFrame = { true }, onFrameSent = {}, onInputLost = {},
        )
        assertFalse(mic.sendRun({ false }) { error("The run was not queued") })
        assertFalse(mic.close())
        assertFalse(mic.sendRun({ error("Closed run must not enqueue") }, mic::start))
    }

    @Test
    fun rejectedPcmEnqueueEndsNegotiatedInputWithoutSendingLaterFrames() = runBlocking {
        val lost = CompletableDeferred<Unit>()
        val frames = CopyOnWriteArrayList<Short>()
        val mic = PipelineMicrophone(
            this, flow {
                emit(shortArrayOf(1))
                emit(shortArrayOf(2))
            }, true,
            release = {},
            sendFrame = { frame ->
                frames += frame.single()
                false
            },
            onFrameSent = { error("The PCM was not queued") },
            onInputLost = { lost.complete(Unit) },
        )
        try {
            assertTrue(mic.sendRun({ true }, mic::start))
            withTimeout(2000) { lost.await() }
            assertEquals(listOf(1.toShort()), frames)
        } finally {
            mic.close()
        }
    }
}
