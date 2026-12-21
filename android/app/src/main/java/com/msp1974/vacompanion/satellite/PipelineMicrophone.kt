package com.msp1974.vacompanion.satellite

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

internal class PipelineMicrophone(
    private val scope: CoroutineScope,
    private val frames: Flow<ShortArray>,
    private val negotiated: Boolean,
    waitsForRun: Boolean = true,
    private val release: () -> Unit,
    private val sendFrame: (ShortArray) -> Boolean,
    private val onFrameSent: (ShortArray) -> Unit,
    private val onInputLost: () -> Unit,
) {
    private var job: Job? = null
    private var closed = false
    private var runSent = !waitsForRun
    @Volatile private var transcribeReceived = false

    val allowsContinuation get() = !negotiated || transcribeReceived

    @Synchronized
    fun sendRun(sendPackets: () -> Boolean, listen: () -> Unit): Boolean {
        if (closed) return false
        if (runSent) return true
        if (!sendPackets()) return false
        runSent = true
        if (negotiated || transcribeReceived) listen()
        return true
    }

    @Synchronized
    fun transcribe(listen: () -> Unit) {
        if (closed) return
        transcribeReceived = true
        if (runSent && !negotiated) listen()
    }

    @Synchronized
    fun start() {
        if (closed || !runSent || job != null) return
        job = scope.launch(Dispatchers.Default) {
            try {
                frames.collect { frame ->
                    val sent = synchronized(this@PipelineMicrophone) {
                        if (closed) throw CancellationException()
                        sendFrame(frame)
                    }
                    if (sent) {
                        onFrameSent(frame)
                    } else if (negotiated) {
                        throw CancellationException("Negotiated PCM could not be queued")
                    }
                }
            } finally {
                // A negotiated stream that loses capture cannot resume with a gap in its PCM.
                if (negotiated && synchronized(this@PipelineMicrophone) { !closed }) onInputLost()
            }
        }
    }

    @Synchronized
    fun close(): Boolean {
        if (!closed) {
            closed = true
            job?.cancel()
            release()
        }
        return runSent
    }
}
