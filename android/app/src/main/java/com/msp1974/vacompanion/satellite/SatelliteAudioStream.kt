package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.wyoming.WyomingPacket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One inbound audio stream (audio-start, audio-chunk..., audio-stop) from Home Assistant, played
 * through the voice player. It is independent of any pipeline. It ends on audio-stop, or when no
 * audio-chunk has arrived for [CHUNK_TIMEOUT_MS].
 */
abstract class SatelliteAudioStream(
    val scope: CoroutineScope,
    val mediaManager: SatelliteMediaManager,
) {
    companion object {
        const val CHUNK_TIMEOUT_MS = 5000L
    }

    private val finished = CompletableDeferred<Unit>()

    @Volatile private var started = false
    @Volatile private var streaming = false
    @Volatile private var ending = false
    @Volatile private var lastActivity = System.currentTimeMillis()

    /** True from a successful audio-start until the stream has finished playing. */
    val isActive: Boolean
        get() = started && !finished.isCompleted

    /** True once audio is actually being played. */
    val isStreaming: Boolean
        get() = streaming && isActive

    /** Audio-start accepted and the player is ready for data. */
    abstract fun onStreamStarted()

    /** The stream has played out (or timed out) and is finished. Not called when aborted. */
    abstract fun onStreamEnded()

    suspend fun audioStart(msg: WyomingPacket) {
        val rate = msg.getProp("rate").toInt()
        val width = msg.getProp("width").toInt()
        val channels = msg.getProp("channels").toInt()
        try {
            withTimeout(1.seconds) {
                mediaManager.voicePlayer.start()
                while (!mediaManager.voicePlayer.isRunning()) {
                    delay(50.milliseconds)
                }
            }
            withTimeout(1.seconds) {
                mediaManager.voicePlayer.play(rate, width, channels)
                while (!mediaManager.voicePlayer.isReady()) {
                    delay(50.milliseconds)
                }
            }
        } catch (_: Exception) {
            return
        }
        lastActivity = System.currentTimeMillis()
        started = true
        onStreamStarted()
        watchForChunks()
    }

    fun audioChunk(event: WyomingPacket) {
        if (!isActive || ending) return
        lastActivity = System.currentTimeMillis()
        streaming = true

        if (mediaManager.voicePlayer.isReady()) {
            try {
                mediaManager.voicePlayer.writeData(event.payload)
            } catch (_: Exception) {
                Timber.e("Error writing audio data")
            }
        }
    }

    fun audioStop(releaseAudioFocus: Boolean = true) {
        if (!isActive || ending) return
        ending = true
        scope.launch {
            try {
                if (streaming && mediaManager.voicePlayer.isPlaying()) {
                    // We send 'played' but we DON'T stop immediately, to allow draining.
                    // The next synthesizer or a reset will stop it properly.
                    mediaManager.voicePlayer.flush()
                    withTimeout(1.seconds) {
                        while (mediaManager.voicePlayer.isPlaying()) {
                            delay(100.milliseconds)
                        }
                    }
                }
                // Force stop audio as something is wrong
                mediaManager.voicePlayer.forceStop(releaseAudioFocus)
            } catch (_: Exception) {
                Timber.d("Audio stop timed out")
            } finally {
                withContext(NonCancellable) {
                    finished.complete(Unit)
                    onStreamEnded()
                }
            }
        }
    }

    /**
     * Ends the stream at once without draining and without [onStreamEnded]. Pass
     * [forceStopPlayer] = false when a new stream is about to take over the player.
     */
    fun abort(forceStopPlayer: Boolean = true) {
        if (finished.isCompleted) return
        ending = true
        finished.complete(Unit)
        if (started && forceStopPlayer) mediaManager.voicePlayer.forceStop()
    }

    private fun watchForChunks() {
        scope.launch {
            while (!finished.isCompleted && !ending) {
                delay(250.milliseconds)
                if (System.currentTimeMillis() - lastActivity > CHUNK_TIMEOUT_MS) {
                    Timber.d("No audio received for ${CHUNK_TIMEOUT_MS}ms, ending audio stream")
                    audioStop()
                    break
                }
            }
        }
    }
}
