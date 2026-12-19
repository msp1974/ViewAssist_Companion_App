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
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    fun sendMessage(packet: WyomingPacket)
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
    val mediaManager: SatelliteMediaManager,
    // The shared microphone stream - subscribed to only while this pipeline is listening.
    val microphone: Flow<ShortArray>,
): IAudioPipeline {

    companion object {
        val CONTINUATION_STOP_WORDS = listOf("never mind")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private var pipelineRunning = CompletableDeferred<PipelineEndReason>()
    private var micJob: Job? = null
    private val audioDSP = AudioDSP()
    private var lastRequestTranscript = ""
    private var result: PipelineEndReason = PipelineEndReason.NONE
    private var shouldContinueConversation = config.continueConversation
    // Set by the satellite once the TTS audio stream has begun, which can take longer than the
    // time allowed in AWAITING_TTS.
    @Volatile var ttsStreamActive = false
    var stageStartTime: Long = System.currentTimeMillis()
    var pipelineStartMode: PipelineStartMode = PipelineStartMode.WAKE_WORD_DETECTED
    var pipelineStage = PipelineStage.INIT
        set(value) {
            // Only allow increasing statuses
            if (value.ordinal > pipelineStage.ordinal) {
                field = value
                stageStartTime = System.currentTimeMillis()
                updateMicSubscription(value)
                onStateChange(value)
            }
        }

    val isListening
        get() = pipelineStage == PipelineStage.LISTENING || pipelineStage == PipelineStage.VOICE_STARTED

    // Stages only ever increase, so the microphone is subscribed to once on entering LISTENING
    // and released for good as soon as the pipeline moves past VOICE_STARTED (or ends).
    private fun updateMicSubscription(stage: PipelineStage) {
        if (stage == PipelineStage.LISTENING && micJob == null) {
            Timber.d("Pipeline [$pipelineId] subscribing to microphone")
            micJob = scope.launch(Dispatchers.Default) {
                microphone.collect { frame ->
                    sendMessage(buildAudioPacketMessage(audioDSP.shortArrayToByteBuffer(frame)))
                    if (config.diagnosticsEnabled) {
                        onAudioLevel(audioDSP.audioLevel(audioDSP.normaliseAudioBuffer(frame)))
                    }
                }
            }
        } else if (stage.ordinal > PipelineStage.VOICE_STARTED.ordinal) {
            if (micJob != null) Timber.d("Pipeline [$pipelineId] unsubscribing from microphone at stage $stage")
            micJob?.cancel()
            micJob = null
        }
    }

    private val isContinuation
        get() = pipelineStartMode == PipelineStartMode.CONTINUE_CONVERSATION

    fun run(startStage: PipelineStartMode = PipelineStartMode.WAKE_WORD_DETECTED) {
        scope.launch {
            start(startStage)
        }
    }

    fun watchDogTimer() {
        scope.launch {
            while (pipelineStage != PipelineStage.ENDED) {
                if (hasExceededTimeInStage()) {
                    stop(PipelineEndReason.TIMED_OUT)
                    break
                }
                delay(200.milliseconds)
            }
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

    suspend fun start(startMode: PipelineStartMode) {
        pipelineStartMode = startMode
        val job = scope.launch(Dispatchers.Default) {
            try {
                pipelineStage = PipelineStage.STARTING
                watchDogTimer()
                pipelineStage = PipelineStage.STARTED

                Timber.d("Starting listening pipeline at stage $pipelineStartMode: [$pipelineId]")

                when(pipelineStartMode) {
                    PipelineStartMode.WAKE_WORD_DETECTED -> {
                        sendMessage(buildDetectionMessage())
                        sendMessage(buildRunPipelineMessage(pipelineStartMode))
                    }
                    PipelineStartMode.CONTINUE_CONVERSATION -> {
                        sendMessage(buildRunPipelineMessage(pipelineStartMode))
                    }
                    PipelineStartMode.REQUESTED_BY_SERVER -> {
                        shouldContinueConversation = false
                    }
                }

                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    val msg = when (result) {
                        PipelineEndReason.END_OF_PIPELINE -> { "Pipeline ended normally" }
                        PipelineEndReason.FORCE_STOPPED -> { "Pipeline was terminated" }
                        PipelineEndReason.ERRORED -> { "Pipeline ended with an error" }
                        PipelineEndReason.TIMED_OUT -> { "Pipeline timed out at stage: $pipelineStage" }
                        PipelineEndReason.DUPLICATE_WAKEUP -> { "Pipeline ended due to duplicate wake up" }
                        else -> { "Pipeline ended for unknown reason" }
                    }
                    Timber.d("$msg [$pipelineId]")
                    pipelineStage = PipelineStage.ENDED
                    onFinish(result, shouldContinueConversation)
                }
            }
        }
        result = pipelineRunning.await()
        job.cancelAndJoin()
        Timber.d("Pipeline stopped [$pipelineId] -> $result.")
    }

    fun stop(endReason: PipelineEndReason = PipelineEndReason.FORCE_STOPPED) {
        if (pipelineStage != PipelineStage.ENDED) sendMessage(buildAudioStopMessage())
        shouldContinueConversation = false
        pipelineRunning.complete(endReason)
    }

    fun processAudioPipelineMessage(packet: WyomingPacket) {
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
        pipelineStage = PipelineStage.LISTENING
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
            onResponseTranscript(pipelineId, text)
        }
    }

    internal fun handlePipelineEnded() {
        pipelineRunning.complete(PipelineEndReason.END_OF_PIPELINE)
    }

    internal fun handlePipelineError(event: WyomingPacket) {
        val code = event.getProp("code")
        val text = event.getProp("text")

        onErrorMessage(pipelineId, text)

        val isDuplicateWakeUp = code == "duplicate_wake_up_detected"

        if (isDuplicateWakeUp) {
            Timber.d("Speech-to-text cancelled to avoid duplicate wake-up. Handled gracefully.")
            pipelineRunning.complete(PipelineEndReason.DUPLICATE_WAKEUP)
            return
        }

        val toastMessage = text.ifEmpty { "Error: $code" }
        config.eventBroadcaster.notifyEvent(Event("recognitionError", toastMessage, code))
        shouldContinueConversation = false

        sendMessage(buildAudioStopMessage())
        pipelineRunning.complete(PipelineEndReason.ERRORED)
    }


    /**
     * Notifies of wake word detection.
     */
    internal fun buildDetectionMessage(): WyomingPacket {
        val detectionPacket = WyomingPacket(
            "detection",
            buildJsonObject {
                put("name", config.wakeWord)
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
