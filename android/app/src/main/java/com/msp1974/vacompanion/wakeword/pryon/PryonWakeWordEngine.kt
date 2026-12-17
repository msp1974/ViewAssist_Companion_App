package com.msp1974.vacompanion.wakeword.pryon

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.msp1974.vacompanion.audio.AudioDSP
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PryonWakeWordEngine(
    val context: Context,
    val deviceManager: DeviceManager,
    activeWakeWords: List<String>,
    val availableWakeWords: List<WakeWordWithId>,
    private val audio: Flow<ShortArray>,
    muted: Boolean = false
) : WakeWordEngineProvider() {

    companion object {
        const val SOCKET_PATH = "/dev/socket/pryond"
    }

    private val config: APPConfig = deviceManager.config
    private val audioDSP = AudioDSP()

    private val _activeWakeWords = MutableStateFlow(activeWakeWords)
    override fun setActiveWakeWords(value: List<String>) {
        _activeWakeWords.value = value
    }

    private val _muted = MutableStateFlow(muted)
    val muted = _muted.asStateFlow()
    override fun setMuted(value: Boolean) {
        _muted.value = value
    }

    override fun isMuted(): Boolean = _muted.value

    @Volatile
    private var activeSocket: LocalSocket? = null

    private fun resolveModels(words: List<String>): String {
        val availMap = availableWakeWords.associateBy { it.id.lowercase() }
        val resolved = words.mapNotNull { w ->
            availMap[w.lowercase()]?.wakeWord?.model ?: w.uppercase().takeIf { it.isNotBlank() && it != "NONE" }
        }.distinct()
        return if (resolved.isNotEmpty()) resolved.joinToString(",") else "ALEXA"
    }

    private fun writeFrame(out: OutputStream, type: Char, payload: ByteArray) {
        val header = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
        header.put(type.code.toByte())
        header.putInt(payload.size)
        out.write(header.array())
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun start() = muted.flatMapLatest { isMuted ->
        if (isMuted) {
            emptyFlow()
        } else {
            flow {
                var socket: LocalSocket? = null
                val lines = Channel<String>(Channel.UNLIMITED)
                try {
                    val modelsCsv = resolveModels(_activeWakeWords.value)
                    Timber.i("Connecting to pryond for models: $modelsCsv")

                    socket = withContext(Dispatchers.IO) {
                        LocalSocket(LocalSocket.SOCKET_STREAM).apply {
                            connect(LocalSocketAddress(SOCKET_PATH, LocalSocketAddress.Namespace.FILESYSTEM))
                        }
                    }
                    activeSocket = socket
                    val out = socket.outputStream
                    val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))

                    // Read hello line
                    val hello = withContext(Dispatchers.IO) { reader.readLine() }
                    Timber.d("pryond hello: $hello")

                    coroutineScope {
                        // Structured reader job: if pryond closes the socket or dies while
                        // idle, throwing here immediately cancels audio.collect and triggers recovery.
                        launch(Dispatchers.IO) {
                            try {
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    lines.trySend(line)
                                }
                                throw IllegalStateException("pryond closed connection unexpectedly")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                throw IllegalStateException("pryond reader failed: ${e.message}", e)
                            } finally {
                                lines.close()
                            }
                        }

                        // Send Start frame
                        withContext(Dispatchers.IO) {
                            writeFrame(out, 'S', modelsCsv.toByteArray(Charsets.UTF_8))
                        }

                        // Wait for started event
                        var started = false
                        for (line in lines) {
                            val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                            val ev = obj["event"]?.jsonPrimitive?.content
                            if (ev == "started") {
                                started = true
                                break
                            } else if (ev == "error") {
                                throw IllegalStateException("pryond error: ${obj["message"]?.jsonPrimitive?.content}")
                            }
                        }
                        if (!started) throw IllegalStateException("pryond closed before starting")

                        emit(AudioResult.EngineStatus("Started"))

                        val byteBuf = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
                        var lastAudioPlayerState: Int? = null

                        audio.collect { frame ->
                            val frameTimestamp = System.currentTimeMillis()

                            val playerState = if (config.sendspinPlaying) 1 else 0
                            if (playerState != lastAudioPlayerState) {
                                lastAudioPlayerState = playerState
                                withContext(Dispatchers.IO) {
                                    writeFrame(out, 'P', "AudioPlayerState=$playerState".toByteArray(Charsets.UTF_8))
                                }
                            }

                            if (config.diagnosticsEnabled) {
                                emit(AudioResult.AudioLevel(audioDSP.audioLevel(audioDSP.normaliseAudioBuffer(frame))))
                            }
                            if (config.recordingWakewordEnabled) {
                                emit(AudioResult.Audio(frame, timestamp = frameTimestamp))
                            }

                            // Send audio frame to pryond
                            val needed = frame.size * 2
                            val pcmBytes = if (needed <= byteBuf.capacity()) {
                                byteBuf.clear()
                                byteBuf.asShortBuffer().put(frame)
                                byteBuf.array().copyOf(needed)
                            } else {
                                ByteBuffer.allocate(needed).order(ByteOrder.LITTLE_ENDIAN).apply {
                                    asShortBuffer().put(frame)
                                }.array()
                            }

                            withContext(Dispatchers.IO) {
                                writeFrame(out, 'A', pcmBytes)
                            }

                            // Drain any detection events from pryond
                            while (true) {
                                val line = lines.tryReceive().getOrNull() ?: break
                                val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                                if (obj["event"]?.jsonPrimitive?.content == "detection") {
                                    val model = obj["model"]?.jsonPrimitive?.content ?: continue
                                    val keyword = obj["keyword"]?.jsonPrimitive?.content ?: model
                                    val score = obj["score"]?.jsonPrimitive?.floatOrNull ?: 0f
                                    val accepted = obj["accepted"]?.jsonPrimitive?.booleanOrNull ?: false
                                    if (keyword.equals("STOP", ignoreCase = true)) {
                                        // Pryon's standalone STOP scores ~0.20-0.41 (pryond accepts from 0.18).
                                        // Require 0.28-0.45 so TTS speaker echo doesn't false-trigger while
                                        // a spoken "stop" still works reliably.
                                        val stopThreshold = maxOf(config.wakeWordThreshold * 0.45f, 0.28f).coerceAtMost(0.45f)
                                        Timber.d("pryond STOP candidate: score=$score, threshold=$stopThreshold, accepted=$accepted")
                                        if (accepted && score >= stopThreshold) {
                                            emit(
                                                AudioResult.StopDetected(
                                                    WakeWordDetection(
                                                        wakeWordId = "stop",
                                                        wakeWord = "stop",
                                                        detected = true,
                                                        score = score,
                                                        timestamp = frameTimestamp
                                                    )
                                                )
                                            )
                                        }
                                    } else if (accepted) {
                                        emit(
                                            AudioResult.WakeDetected(
                                                WakeWordDetection(
                                                    wakeWordId = model.lowercase(),
                                                    wakeWord = keyword.lowercase(),
                                                    detected = true,
                                                    score = score,
                                                    timestamp = frameTimestamp
                                                )
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "PryonWakeWordEngine error")
                    throw RuntimeException("PryonWakeWordEngine failed: ${e.message}", e)
                } finally {
                    Timber.i("Stopping PryonWakeWordEngine")
                    lines.close()
                    runCatching { socket?.close() }
                    activeSocket = null
                }
            }
        }
    }

    override fun release() {
        runCatching { activeSocket?.close() }
        activeSocket = null
    }
}
