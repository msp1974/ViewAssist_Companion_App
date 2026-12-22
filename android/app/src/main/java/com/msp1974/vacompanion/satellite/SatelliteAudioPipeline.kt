package com.msp1974.vacompanion.satellite

import android.content.Context
import com.msp1974.vacompanion.audio.AudioDSP
import com.msp1974.vacompanion.satellite.Satellite.Companion.isoNow
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.wyoming.WyomingEvent
import com.msp1974.vacompanion.wyoming.WyomingPacket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

enum class PipelineStage {
    INIT,
    STARTING,
    STARTED,
    LISTENING,
    VOICE_STARTED,
    VOICE_STOPPED,
    AWAITING_RESPONSE,
    ENDED,
}

enum class PipelineStartMode {
    WAKE_WORD_DETECTED,
    REQUESTED_BY_SERVER,
    CONTINUE_CONVERSATION,
}

enum class PipelineEndReason {
    NONE,
    END_OF_PIPELINE,
    FORCE_STOPPED,
    TIMED_OUT,
    ERRORED,
    DUPLICATE_WAKEUP
}

interface IAudioPipeline {
    fun sendMessage(packet: WyomingPacket): Boolean
    fun onStateChange(state: PipelineStage)

    fun onRequestTranscript(pipelineId: Long, text: String)

    fun onResponseTranscript(pipelineId: Long, text: String)

    fun onErrorMessage(pipelineId: Long, text: String)

    // Level (linear 0..1) of the audio being streamed, only reported while diagnostics are on.
    fun onAudioLevel(level: Float)

    fun onFinish(reason: PipelineEndReason, continueConversation: Boolean)
}

abstract class SatelliteAudioPipeline(
    val context: Context,
    val scope: CoroutineScope,
    val config: APPConfig,
    val pipelineId: Long,
    // The shared microphone stream - subscribed to only while this pipeline is listening.
    microphone: Flow<ShortArray>,
    private val pipelineStartMode: PipelineStartMode,
    private val wakeWordAudio: WakeWordAudio? = null,
    // The wake word that started this pipeline, sent to HA when no negotiated wake audio names it.
    private val wakeWordName: String? = null,
    internal val isConnectionBound: Boolean = false,
    releaseMicrophone: () -> Unit = {},
): IAudioPipeline {

    companion object {
        val CONTINUATION_STOP_WORDS = listOf("never mind")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val pipelineRunning = CompletableDeferred<PipelineEndReason>()
    private val audioDSP = AudioDSP()
    private val mic = PipelineMicrophone(
        scope, microphone, negotiated = wakeWordAudio != null,
        waitsForRun = pipelineStartMode == PipelineStartMode.WAKE_WORD_DETECTED ||
            pipelineStartMode == PipelineStartMode.CONTINUE_CONVERSATION,
        release = releaseMicrophone,
        sendFrame = { sendMessage(buildAudioPacketMessage(audioDSP.shortArrayToByteBuffer(it))) },
        onFrameSent = {
            if (config.diagnosticsEnabled) onAudioLevel(audioDSP.audioLevel(audioDSP.normaliseAudioBuffer(it)))
        },
        onInputLost = { stop() },
    )
    private var lastRequestTranscript = ""
    private var shouldContinueConversation =
        pipelineStartMode != PipelineStartMode.REQUESTED_BY_SERVER && config.continueConversation
    @Volatile var expectsTts = false
        private set
    @Volatile var ttsStreamStarted = false
    @Volatile private var stageStartTime: Long = System.currentTimeMillis()
    @Volatile var pipelineStage = PipelineStage.INIT
        set(value) {
            // Only allow increasing statuses
            if (value.ordinal > pipelineStage.ordinal) {
                field = value
                stageStartTime = System.currentTimeMillis()
                updateMicSubscription(value)
                onStateChange(value)
            }
        }

    internal val isNegotiatedWake get() = wakeWordAudio != null

    val isListening
        get() = pipelineStage == PipelineStage.LISTENING || pipelineStage == PipelineStage.VOICE_STARTED

    // Stages only ever increase, so the microphone is subscribed to once on entering LISTENING
    // and released for good as soon as the pipeline moves past VOICE_STARTED (or ends).
    private fun updateMicSubscription(stage: PipelineStage) {
        if (stage == PipelineStage.LISTENING) {
            mic.start()
        } else if (stage.ordinal > PipelineStage.VOICE_STARTED.ordinal) {
            mic.close()
        }
    }

    private val isContinuation
        get() = pipelineStartMode == PipelineStartMode.CONTINUE_CONVERSATION

    fun run() {
        scope.launch(Dispatchers.Default) {
            val watchdog = launch { watchDogTimer() }
            var result = PipelineEndReason.NONE
            try {
                if (!pipelineRunning.isCompleted) {
                    pipelineStage = PipelineStage.STARTING
                    pipelineStage = PipelineStage.STARTED
                    Timber.d("Starting listening pipeline at stage $pipelineStartMode: [$pipelineId]")
                    startRemoteRun()
                }
                result = pipelineRunning.await()
            } finally {
                watchdog.cancel()
                pipelineStage = PipelineStage.ENDED
                onFinish(result, shouldContinueConversation && mic.allowsContinuation)
                Timber.d("Pipeline stopped [$pipelineId] -> $result.")
            }
        }
    }

    private suspend fun watchDogTimer() {
        while (pipelineStage != PipelineStage.ENDED) {
            if (hasExceededTimeInStage()) {
                stop(PipelineEndReason.TIMED_OUT)
                return
            }
            delay(200.milliseconds)
        }
    }

    fun hasExceededTimeInStage(): Boolean {
        val timeInStage: Int = ((System.currentTimeMillis() - stageStartTime) / 1000).toInt()

        return when(pipelineStage) {
            PipelineStage.STARTED -> timeInStage >  5
            PipelineStage.LISTENING -> timeInStage > if (isContinuation) 5 else 5
            PipelineStage.VOICE_STARTED -> timeInStage > 20
            else -> false
        }
    }

    private fun startRemoteRun() {
        if (pipelineStartMode == PipelineStartMode.REQUESTED_BY_SERVER) return
        val queued = mic.sendRun(
            sendPackets = {
                val detectionQueued = pipelineStartMode != PipelineStartMode.WAKE_WORD_DETECTED ||
                    sendMessage(buildDetectionMessage())
                detectionQueued && sendMessage(buildRunPipelineMessage(pipelineStartMode))
            },
            // HA can require the wake PCM before it emits Transcribe.
            listen = { pipelineStage = PipelineStage.LISTENING },
        )
        if (!queued) finish(PipelineEndReason.ERRORED)
    }

    fun stop(endReason: PipelineEndReason = PipelineEndReason.FORCE_STOPPED) {
        finish(endReason, sendStop = true)
    }

    @Synchronized
    private fun finish(reason: PipelineEndReason, sendStop: Boolean = false) {
        if (pipelineRunning.isCompleted) return
        val runSent = mic.close()
        if (reason != PipelineEndReason.END_OF_PIPELINE) shouldContinueConversation = false
        if (sendStop && runSent) sendMessage(buildAudioStopMessage())
        pipelineRunning.complete(reason)
    }

    fun processAudioPipelineMessage(packet: WyomingPacket) {
        if (pipelineRunning.isCompleted) return
        when (packet.type) {
            WyomingEvent.TRANSCRIBE -> handleTranscribe()
            WyomingEvent.VOICE_STARTED -> handleVoiceStarted()
            WyomingEvent.VOICE_STOPPED -> handleVoiceStopped()
            WyomingEvent.TRANSCRIPT -> handleTranscript(packet)
            WyomingEvent.HANDLED -> handleHandled(packet)
            WyomingEvent.SYNTHESIZE -> handleSynthesize(packet)
            WyomingEvent.PIPELINE_ENDED -> handlePipelineEnded()
            WyomingEvent.ERROR -> handlePipelineError(packet)
        }
    }

    internal fun handleTranscribe() {
        mic.transcribe { pipelineStage = PipelineStage.LISTENING }
        if (isNegotiatedWake && pipelineStage == PipelineStage.LISTENING) {
            // The command's silence timeout starts when HA accepts the wake word.
            stageStartTime = System.currentTimeMillis()
        }
    }

    internal fun handleVoiceStarted() {
        pipelineStage = PipelineStage.VOICE_STARTED
    }

    internal fun handleVoiceStopped() {
        pipelineStage = PipelineStage.VOICE_STOPPED
    }

    internal fun handleTranscript(packet: WyomingPacket) {
        val text = packet.getProp("text")
        lastRequestTranscript = text
        onRequestTranscript(pipelineId, text)
        // Handle pipeline cancel words
        if (isContinuation && text.lowercase().replace(".", "") in CONTINUATION_STOP_WORDS) {
            stop()
            return
        }
        pipelineStage = PipelineStage.AWAITING_RESPONSE
    }

    internal fun handleHandled(packet: WyomingPacket) {
        if (shouldContinueConversation) return

        if (packet.getProp("context") != "") {
            val context = json.parseToJsonElement(packet.getProp("context")).jsonObject
            val intentOutput = context["intent_output"]?.jsonObject
            if (intentOutput != null) {
                shouldContinueConversation = intentOutput["continue_conversation"]?.jsonPrimitive?.boolean ?: false
            }
            Timber.d("Continue conversation: $shouldContinueConversation")
        }
    }

    internal fun handleSynthesize(packet: WyomingPacket) {
        val text = packet.getProp("text")
        if (text.isNotEmpty()) {
            expectsTts = true
            onResponseTranscript(pipelineId, text)
        }
    }

    internal fun handlePipelineEnded() {
        finish(PipelineEndReason.END_OF_PIPELINE)
    }

    internal fun handlePipelineError(event: WyomingPacket) {
        val code = event.getProp("code")
        val text = event.getProp("text")

        onErrorMessage(pipelineId, text)

        val isDuplicateWakeUp = code == "duplicate_wake_up_detected"

        if (isDuplicateWakeUp) {
            Timber.d("Speech-to-text cancelled to avoid duplicate wake-up. Handled gracefully.")
            finish(PipelineEndReason.DUPLICATE_WAKEUP)
            return
        }

        val toastMessage = text.ifEmpty { "Error: $code" }
        config.eventBroadcaster.notifyEvent(Event("recognitionError", toastMessage, code))
        finish(PipelineEndReason.ERRORED, sendStop = true)
    }


    /**
     * Notifies of wake word detection.
     */
    internal fun buildDetectionMessage(): WyomingPacket {
        val detectionPacket = WyomingPacket(
            "detection",
            buildJsonObject {
                put("name", wakeWordAudio?.phrase ?: wakeWordName ?: config.wakeWord)
                put("timestamp", isoNow())
                put("speaker", "")
            },
        )
        return detectionPacket
    }

    /**
     * Initiates a pipeline run.
     */
    internal fun buildRunPipelineMessage(startStage: PipelineStartMode): WyomingPacket {
        val packet = WyomingPacket(
            WyomingEvent.RUN_PIPELINE,
            buildJsonObject {
                put("name", "VACA ${config.uuid}")
                put("start_stage", if (startStage == PipelineStartMode.WAKE_WORD_DETECTED || startStage == PipelineStartMode.CONTINUE_CONVERSATION) "asr" else "tts")
                put("end_stage", "tts")
                put("restart_on_end", false)
                if (startStage == PipelineStartMode.WAKE_WORD_DETECTED && wakeWordAudio != null) {
                    putJsonObject("wake_word_audio") {
                        put("phrase", wakeWordAudio.phrase)
                        put("boundary_samples", wakeWordAudio.boundarySamples)
                    }
                }
                putJsonObject("snd_format") {
                    put("rate", config.sampleRate)
                    put("width", config.audioWidth)
                    put("channels", config.audioChannels)
                }
            }
        )
        return packet
    }

    internal fun buildAudioPacketMessage(audio: ByteArray): WyomingPacket {
        val packet = WyomingPacket(
            WyomingEvent.AUDIO_CHUNK,
            buildJsonObject {
                put("rate", config.sampleRate)
                put("width", config.audioWidth)
                put("channels", config.audioChannels)
            },
            audio
        )
        return packet
    }

    internal fun buildAudioStopMessage(): WyomingPacket {
        val packet = WyomingPacket(
            WyomingEvent.AUDIO_STOP,
            buildJsonObject { put("timestamp", isoNow()) },
            ByteArray(0),
        )
        return packet
    }
}
