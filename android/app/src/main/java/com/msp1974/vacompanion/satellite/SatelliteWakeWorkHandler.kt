package com.msp1974.vacompanion.satellite

import android.Manifest
import android.content.Context
import com.msp1974.vacompanion.audio.AudioThreads
import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.MicrophoneAudioStream
import com.msp1974.vacompanion.broadcasts.BroadcastSender
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Permissions
import com.msp1974.vacompanion.wakeword.DetectionRearmGate
import com.msp1974.vacompanion.wakeword.NearMissTracker
import com.msp1974.vacompanion.wakeword.WakeWordEngine
import com.msp1974.vacompanion.wakeword.WakeWordEngineModel
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.cancellable
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import kotlin.collections.set
import kotlin.time.Duration.Companion.milliseconds

enum class WakeWordHandlerState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING
}

interface IWakeWordHandler {
    fun onStateChange(state: WakeWordHandlerState)
    suspend fun onAudio(audio: WakeWordEngineProvider.AudioResult.Audio)
    suspend fun onWakeWordDetected(detection: WakeWordEngineProvider.WakeWordDetection)

    suspend fun onStopWordDetected(detection: WakeWordEngineProvider.WakeWordDetection)

    fun onDiagnostics(level: Float, lastDetectionLevel: Float)

    // A wake word that rose clearly but stayed under the threshold (its peak score), for tuning.
    // See NearMissTracker.
    fun onNearMiss(detection: WakeWordEngineProvider.WakeWordDetection) {}

    // Called when the wake word engine's audio/detection loop ends on its own (an uncancelled
    // exception), as opposed to being stopped deliberately via stop(). The caller decides
    // whether/how to recover (see issue #65 - previously nothing did, leaving capture dead).
    fun onEngineFailure(error: Throwable)
}

abstract class SatelliteWakeWorkHandler(
    val context: Context,
    val deviceManager: DeviceManager,
    val scope: CoroutineScope,
    val microphone: MicrophoneAudioStream,
): IWakeWordHandler {

    private val nearMisses = NearMissTracker()

    companion object {
        // Safety-net ceiling for stop() to actually observe the old engine's native teardown
        // (AudioRecord/detector/JNI microfrontend release) completing before returning. Should
        // comfortably cover normal teardown time; if it's hit, that's a real problem worth
        // surfacing (see stop()), not silently ignoring.
        private const val STOP_TIMEOUT_MS = 1000L
    }

    val config = deviceManager.config
    val deviceInfo = deviceManager.deviceInfo
    val firebase = FirebaseManager.getInstance(context)

    var state: WakeWordHandlerState = WakeWordHandlerState.STOPPED
        set(value) {
            field = value
            onStateChange(value)
        }

    // The coroutine running start()/awaitCancellation() - the handler's overall lifetime.
    private var handlerJob: Job? = null
    // The coroutine collecting the engine's audio/detection flow, launched from within handlerJob.
    private var wakeWordJob: Job? = null
    var engine: WakeWordEngine? = null
    private var holdDetectionLevelJob: Job? = null
    private var lastWakeWordDetectionScore = 0f
    private val detectionCooldowns = mutableMapOf<String, Long>()
    private val rearmGate = DetectionRearmGate() // REARM-FILTER
    private val detectionCooldownMs: Long = 2000L
    private var lastWakeDetectionTimestamp = 0L

    private fun hasRecordAudioPermission(): Boolean =
        Permissions(context, deviceManager).hasPermission(Manifest.permission.RECORD_AUDIO)

    suspend fun run() {
        if (config.wakeWordEngine != "none" && !hasRecordAudioPermission()) {
            Timber.w("Not starting wake word engine - RECORD_AUDIO permission not granted")
            state = WakeWordHandlerState.STOPPED
            return
        }
        val startTime = System.currentTimeMillis()
        handlerJob = scope.launch (context = Dispatchers.Default) {
            start()
        }
        withTimeout(5000.milliseconds) {
            try {
                while (state != WakeWordHandlerState.RUNNING) {
                    delay(100.milliseconds)
                }
                Timber.d("Wake word detection started in ${System.currentTimeMillis() - startTime}ms")
            } catch (e: Exception) {
                Timber.e("Error waiting for wake word detection to start: ${e.message.toString()}")
            }
        }
    }

    suspend fun start() {
        try {
            val wakeWords = config.activeWakeWords
            if (wakeWords.isNotEmpty() && !hasRecordAudioPermission()) {
                Timber.w("Not starting wake word engine - RECORD_AUDIO permission not granted")
            } else if (wakeWords.isNotEmpty()) {
                state = WakeWordHandlerState.STARTING
                engine = WakeWordEngine(context, deviceManager,
                    when (config.wakeWordEngine) {
                        "openwakeword" -> WakeWordEngineModel.OPENWAKEWORD
                        "openwakeword_rt" -> WakeWordEngineModel.OPENWAKEWORD_RT
                        else -> WakeWordEngineModel.MICROWAKEWORD
                    },
                    microphone.frames
                )
                engine?.setActiveWakeWords(wakeWords)
                engine?.setActiveStopWords(listOf("stop"))
                runWakeWordDetection()
            }
            state = WakeWordHandlerState.RUNNING
            awaitCancellation()
        } finally {
            terminateWakeWordDetection()
        }
    }

    suspend fun stop() {
        if (handlerJob != null && handlerJob!!.isActive) {
            state = WakeWordHandlerState.STOPPING

            try {
                withTimeout(STOP_TIMEOUT_MS.milliseconds) {
                    // Signal both jobs to cancel, then join() - join() suspends until each job
                    // has actually reached a terminal state, i.e. until its finally blocks
                    // (MicrophoneInput/detector close, WakeWordEngine.release()) have run.
                    // isActive is NOT a substitute for this: it flips false the instant cancel()
                    // is called (job enters the Cancelling state), long before cleanup finishes -
                    // polling on it let a new engine start while the old one's native audio
                    // resources were still being torn down on another thread, causing crashes.
                    wakeWordJob?.cancel()
                    handlerJob?.cancel()
                    wakeWordJob?.join()
                    handlerJob?.join()
                }
            } catch (e: Exception) {
                // The old engine's native teardown (AudioRecord/detector/JNI microfrontend) may
                // still be in flight - starting a new engine now risks the same race this timeout
                // exists to prevent, so this is flagged loudly rather than silently swallowed.
                Timber.e("Wake word engine did not stop within ${STOP_TIMEOUT_MS}ms - old engine resources may still be releasing: ${e.message}")
                firebase.logException(IllegalStateException("Wake word engine stop timed out (engine=${config.wakeWordEngine})", e))
                firebase.logEvent(FirebaseManager.WAKE_WORD_ENGINE_STOP_TIMEOUT, mapOf("engine" to config.wakeWordEngine))
            } finally {
                engine?.release()
                engine = null
                wakeWordJob = null
                handlerJob = null
                state = WakeWordHandlerState.STOPPED
                onDiagnostics(0f, 0f)
                Timber.d("Wake word detection stopped")
            }
        }
    }


    fun runWakeWordDetection() {
        if (!hasRecordAudioPermission()) {
            Timber.e("Unable to start wake word engine - no audio permission")
            return
        }

        //sendDiagnostics(0f, 0f)
        // The models run upstream of the collect below, so flowOn puts them on the audio-priority thread.
        val flow = engine?.start()?.flowOn(AudioThreads.inference) ?: return
        wakeWordJob = scope.launch {
            try {
                flow.cancellable().collect {
                    when (it) {
                        is WakeWordEngineProvider.AudioResult.WakeDetected -> {
                            holdLastDetectionLevel(it.detection.score)
                            if (!config.wakeLevelCalibration.isActive) {
                                nearMisses.onScore(it.detection, System.currentTimeMillis())?.let { miss -> onNearMiss(miss) }
                            }
                            // REARM-FILTER: the rest of a word that has already been detected is not a new detection.
                            val wakeWordId = it.detection.wakeWordId
                            val outcome = rearmGate.onScore(wakeWordId, it.detection.score, it.detection.detected, config.wakeWordThreshold)
                            if (outcome == DetectionRearmGate.Outcome.RESIDUAL && rearmGate.suppressed(wakeWordId) == 1) {
                                Timber.i("Ignoring the rest of the ${it.detection.wakeWord} detection already acted on (score ${it.detection.score}); further frames are not logged")
                            }
                            if (outcome == DetectionRearmGate.Outcome.FRESH) { // REARM-FILTER (was: if (it.detection.detected))
                                val ignored = rearmGate.takeSuppressed(wakeWordId)
                                if (ignored > 0) Timber.d("$ignored residual detection frame(s) of ${it.detection.wakeWord} ignored since the last detection")
                                val now = System.currentTimeMillis()
                                val lastDetection = detectionCooldowns[it.detection.wakeWordId]

                                if (lastDetection == null || detectionCooldownMs == 0L || now - lastDetection >= detectionCooldownMs) {
                                    // Measured on the raw microphone, before gain control.
                                    val rawLevel = microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS)
                                    val micLevel = MicLevelMonitor.calibrated(rawLevel, config.wakeLevelOffsetDb)
                                    val levelText = micLevel?.let { l -> "%.1f dB".format(l) } ?: "unknown"
                                    if (config.wakeLevelCalibration.isActive) {
                                        // Calibrating: the reading is the point, so the device doesn't wake.
                                        rawLevel?.let { l -> config.wakeLevelCalibration.addReading(l) }
                                        Timber.i("Wake level calibration reading: raw ${rawLevel?.let { l -> "%.1f".format(l) }} dBFS")
                                        detectionCooldowns[it.detection.wakeWordId] = now
                                    } else {
                                        Timber.i("Wake word detected: ${it.detection.wakeWord} (mic level $levelText)")
                                        wakeWordDetected(it.detection)
                                        detectionCooldowns[it.detection.wakeWordId] = now
                                    }
                                }
                            }
                        }

                        is WakeWordEngineProvider.AudioResult.StopDetected -> {
                            holdLastDetectionLevel(it.detection.score)
                            if (it.detection.detected) {
                                Timber.d("Stop word detected: score: ${it.detection.score}")
                                val now = System.currentTimeMillis()
                                val lastDetection = detectionCooldowns[it.detection.wakeWordId]

                                if (lastDetection == null || detectionCooldownMs == 0L || now - lastDetection >= detectionCooldownMs) {
                                    onStopWordDetected(it.detection)
                                    BroadcastSender.sendBroadcast(
                                        context,
                                        BroadcastSender.STOP_WORD_DETECTED
                                    )
                                    detectionCooldowns[it.detection.wakeWordId] = now
                                }
                            }
                        }

                        is WakeWordEngineProvider.AudioResult.Audio -> {
                            if (it.audio.isNotEmpty()) {
                                onAudio(it)
                            }
                        }

                        is WakeWordEngineProvider.AudioResult.AudioLevel -> {
                            if (config.diagnosticsEnabled) {
                                onDiagnostics(it.level, lastWakeWordDetectionScore)
                            }
                        }
                        is WakeWordEngineProvider.AudioResult.EngineStatus -> {
                            Timber.i("Engine status: ${it.status}")
                            if (it.status == "Started") {
                                state = WakeWordHandlerState.RUNNING
                            } else if (it.status == "Stopped") {
                                state = WakeWordHandlerState.STOPPED
                            }
                        }

                    }
                }
            } catch (e: CancellationException) {
                // Expected - stop() cancelled this job deliberately.
                throw e
            } catch (e: Exception) {
                // The engine's own loop ended on an uncaught exception rather than being
                // stopped deliberately - without this, capture died silently and permanently
                // until the app was restarted (see issue #65).
                Timber.e(e, "Wake word engine terminated unexpectedly")
                firebase.logException(e)
                state = WakeWordHandlerState.STOPPED
                onDiagnostics(0f, 0f)
                onEngineFailure(e)
            }
        }
    }

    fun terminateWakeWordDetection() {

    }

    private suspend fun wakeWordDetected(detection: WakeWordEngineProvider.WakeWordDetection) {
        Timber.i("${detection.wakeWord} wake word detected at ${detection.score}, threshold is ${config.wakeWordThreshold}")
        lastWakeDetectionTimestamp = detection.timestamp
        firebase.logEvent(
            FirebaseManager.WAKE_WORD_DETECTED, mapOf(
                "wake_word" to detection.wakeWordId,
                "threshold" to config.wakeWordThreshold.toString(),
                "prediction" to detection.score.toString()
            )
        )

        holdLastDetectionLevel(detection.score)
        onWakeWordDetected(detection)
    }

    private fun holdLastDetectionLevel(detectionLevel: Float, duration: Long = 2000) {
        if (detectionLevel > lastWakeWordDetectionScore) {
            lastWakeWordDetectionScore = detectionLevel
            if (holdDetectionLevelJob != null && holdDetectionLevelJob!!.isActive) {
                holdDetectionLevelJob?.cancel()
            }
            holdDetectionLevelJob = scope.launch {
                delay(duration.milliseconds)
                lastWakeWordDetectionScore = 0f
            }
        }
    }

}
