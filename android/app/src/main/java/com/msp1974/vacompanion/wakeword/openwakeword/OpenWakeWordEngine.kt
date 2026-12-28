package com.msp1974.vacompanion.wakeword.openwakeword

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import com.msp1974.vacompanion.audio.AudioDSP
import com.msp1974.vacompanion.audio.MicFrame
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.CustomFileDownloader
import com.msp1974.vacompanion.wakeword.WakeWordEngineModel
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import com.msp1974.vacompanion.wakeword.openwakeword.audio.AudioProcessor
import com.msp1974.vacompanion.wakeword.openwakeword.ml.ModelRunner
import com.msp1974.vacompanion.wakeword.openwakeword.ml.OnnxModelRunner
import com.msp1974.vacompanion.wakeword.openwakeword.ml.TfliteModelRunner
import com.msp1974.vacompanion.wakeword.openwakeword.ml.VerifierModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import timber.log.Timber
import java.io.File


/**
 * Main entry point for wake word detection using ONNX Runtime.
 *
 * This class manages multiple wake word models and emits detection events through a Kotlin Flow.
 * It provides real-time audio processing with configurable detection modes and cooldown periods.
 */
class OpenWakeWordEngine(
    val context: Context,
    val deviceManager: DeviceManager,
    val engine: WakeWordEngineModel,
    val activeWakeWords: List<String>,
    //val activeStopWords: List<String>,
    val availableWakeWords: List<WakeWordWithId>,
    //val availableStopWords: List<WakeWordWithId>,
    private val audio: Flow<MicFrame>,
    muted: Boolean = false,
    private val detectionCooldownMs: Long = 2000L,
): WakeWordEngineProvider() {

    private val assetManager: AssetManager = context.assets
    private val modelProcessors = mutableMapOf<WakeWordWithId, ModelProcessor>()
    private val detectionCooldowns = mutableMapOf<String, Long>()

    // Verifiers live next to the custom wake words, eg custom/wakewords/openwakeword_rt/hey_jarvis_verifier.json
    private val verifierDir = File(
        context.filesDir,
        "${CustomFileDownloader.CUSTOM_DIR}/${CustomFileDownloader.WAKEWORDS_DIR}/${engine.toString().lowercase()}"
    )

    private val config: APPConfig = deviceManager.config
    var isEnabled = true

    private var _audioProcessor: AudioProcessor = AudioProcessor(assetManager)
    private val slidingWindowSize = 3
    private val probabilities = ArrayDeque<Float>(slidingWindowSize)

    private val lastScores = mutableMapOf<String, Float>()
    private val audioDSP = AudioDSP()

    /**
     * Flow of wake word detection events.
     *
     * This Flow emits [WakeWordDetection] objects whenever a wake word is detected.
     * The Flow is hot and shared, meaning multiple collectors will receive the same events.
     *
     * ## Example: Basic Collection
     * ```kotlin
     * engine.detections.collect { detection ->
     *     showToast("${detection.model.name} detected!")
     * }
     * ```
     *
     * ## Example: Filtering High-Confidence Detections
     * ```kotlin
     * engine.detections
     *     .filter { it.score > 0.8f }
     *     .collect { detection ->
     *         // Only process high-confidence detections
     *     }
     * ```
     *
     * ## Example: Debouncing Rapid Detections
     * ```kotlin
     * engine.detections
     *     .debounce(500) // Additional debounce on top of cooldown
     *     .collect { detection ->
     *         // Process debounced detections
     *     }
     * ```
     */

    /**
     * Flow of real-time wake word scores.
     *
     * This Flow emits [WakeWordScore] objects continuously for all models,
     * regardless of whether they exceed the detection threshold.
     * Useful for real-time monitoring and visualization.
     */

    init {
        require(activeWakeWords.isNotEmpty()) { "At least one wake word model must be provided" }
        initializeModels()
    }

    private fun getWakeWord(wakeWord: String): WakeWordWithId? {
        for (w in availableWakeWords) {
            if (w.id == wakeWord) return w
        }
        return null
    }

    private fun initializeModels() {
        activeWakeWords.forEach { wakeWordWithId ->
            getWakeWord(wakeWordWithId)?.let { wakeWord ->
                val processor = ModelProcessor(engine, wakeWord, VerifierModel.load(verifierDir, wakeWord.id))
                modelProcessors[wakeWord] = processor
            }
        }
    }

    fun addModel(wakeWordId: String) {
        /**
        Add model to detections
         */
        Timber.w("Adding model $wakeWordId to engine")
        getWakeWord(wakeWordId)?.let { wakeWord ->
            val processor = ModelProcessor(engine, wakeWord, VerifierModel.load(verifierDir, wakeWord.id))
            modelProcessors[wakeWord] = processor
        }
    }

    fun removeModel(modelName: String) {
        /**
        Remove model from detections
         */
        Timber.w("Removing model $modelName from engine")
        modelProcessors.forEach {(wakeWordWithId, processor) ->
            if (wakeWordWithId.id == modelName) {
                processor.close()
                modelProcessors.remove(wakeWordWithId)
                return
            }
        }
        throw IllegalArgumentException("Model with name $modelName not found")
    }

    private val _muted = MutableStateFlow(muted)
    val muted = _muted.asStateFlow()
    override fun setMuted(value: Boolean) {
        _muted.value = value
    }

    override fun isMuted(): Boolean {
        return _muted.value
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun start() = muted.flatMapLatest {
        // Unsubscribe from the microphone when muted
        if (it) emptyFlow()
        else flow {
            val wakeWords = activeWakeWords
            try {
                emit(AudioResult.EngineStatus("Started"))
                audio.collect { micFrame ->
                    val frame = micFrame.samples
                    val frameTimestamp = System.currentTimeMillis()

                    if (config.diagnosticsEnabled) {
                        val normalisedAudio = audioDSP.normaliseAudioBuffer(frame)
                        emit(AudioResult.AudioLevel(AudioDSP().audioLevel(normalisedAudio)))
                    }

                    // Only for the wake word recording log, which needs a rolling history
                    if (config.recordingWakewordEnabled) {
                        emit(AudioResult.Audio(frame, timestamp = frameTimestamp))
                    }

                    val detections = processAudio(audioDSP.shortArrayTo16BitPCMFloat(frame), frameTimestamp)
                    for (detection in detections) {
                        val lastScore = lastScores[detection.wakeWordId] ?: 0f
                        if (detection.score > 0.1f || lastScore > 0.1f) {
                            if (detection.wakeWordId in wakeWords) {
                                emit(AudioResult.WakeDetected(detection.copy(
                                    timestamp = frameTimestamp,
                                    boundarySample = _audioProcessor.featureEndOffset?.let { micFrame.startSample + it },
                                )))
                            }
                        }
                        lastScores[detection.wakeWordId] = detection.score
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // Rethrow after logging rather than swallowing - letting the flow complete
                // normally here is indistinguishable from an intentional stop, which left
                // wake-word capture permanently dead with nothing to notice or restart it
                // (see issue #65). SatelliteWakeWorkHandler now catches this to trigger recovery.
                Timber.e("Runtime exception thrown by wake word engine: $e")
                throw e
            } finally {
                emit(AudioResult.EngineStatus("Stopped"))
            }
        }
    }

    @SuppressLint("DefaultLocale")
    fun processAudio(audioBuffer: FloatArray, timestamp: Long = System.currentTimeMillis()): List<WakeWordDetection> {
        val detections = mutableListOf<WakeWordDetection>()

        if (isEnabled) {
            val audioFeatures = _audioProcessor.getAudioFeatures(audioBuffer)
            modelProcessors.map { (wakeWordWithId, processor) ->
                try {
                    val score = processor.process(audioFeatures)
                    detections.add(
                        WakeWordDetection(
                            wakeWordWithId.id,
                            wakeWordWithId.wakeWord.wake_word,
                            isWakeWordDetected(score),
                            score,
                            timestamp = timestamp
                        )
                    )
                } catch (e: RuntimeException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e("Error processing model ${wakeWordWithId.id} ->$e")
                    e.printStackTrace()
                }
            }
        }
        return detections
    }

    private fun isWakeWordDetected(probability: Float): Boolean {
        if (probabilities.size == slidingWindowSize)
            probabilities.removeFirst()
        probabilities.add(probability)

        return probabilities.size == slidingWindowSize && probabilities.average() > config.wakeWordThreshold
    }

    fun enable() {
        isEnabled = true
    }

    fun disable() {
        isEnabled = false
    }

    fun reset() {
        _audioProcessor.reset()
    }

    /**
     * Stops wake word detection.
     *
     * This method stops audio recording and cancels all ongoing detection processing.
     * The engine can be restarted by calling [start] again.
     *
     * ## Example
     * ```kotlin
     * override fun onPause() {
     *     super.onPause()
     *     engine.stop() // Stop detection when app goes to background
     * }
     * ```
     *
     * @see start
     */
    fun stop() {

    }

    /**
     * Releases all resources used by the engine.
     *
     * This method should be called when the engine is no longer needed to free up memory
     * and system resources. After calling this method, the engine cannot be reused.
     *
     * ## Important
     * Always call this method in your Activity/Fragment's onDestroy() to prevent memory leaks.
     *
     * ## Example
     * ```kotlin
     * override fun onDestroy() {
     *     super.onDestroy()
     *     wakeWordEngine?.release()
     * }
     * ```
     *
     * This method will:
     * - Stop any ongoing detection
     * - Release ONNX Runtime sessions
     * - Free audio processing resources
     * - Clear internal caches
     */
    override fun release() {
        stop()
        modelProcessors.values.forEach { it.close() }
        modelProcessors.clear()
        _audioProcessor.close()
    }

    /**
     * Internal class to process audio for a specific model.
     */
    private class ModelProcessor(
        engine: WakeWordEngineModel,
        private val wakeWord: WakeWordWithId,
        private val verifier: VerifierModel? = null
    ) : AutoCloseable {

        private val modelRunner = getModelRunner(engine, wakeWord)

        fun getModelRunner(engine: WakeWordEngineModel, wakeWord: WakeWordWithId): ModelRunner {
            return if (engine == WakeWordEngineModel.OPENWAKEWORD) OnnxModelRunner(wakeWord)
            else TfliteModelRunner(wakeWord)
        }

        fun process(audioFeatures: Array<Array<FloatArray>>): Float {
            val score = modelRunner.predictWakeWord(audioFeatures)
            if (verifier == null || score < VERIFIER_MIN_SCORE) return score

            // Unlike openWakeWord this doesn't replace the score with the verifier's, it only
            // blocks it, so the wake word threshold still means the same thing with a verifier.
            val verified = verifier.predict(audioFeatures)
            if (verified >= verifier.threshold) return score
            Timber.d("${wakeWord.id} score $score blocked by verifier ($verified)")
            return 0f
        }

        override fun close() {
            modelRunner.close()
        }

        companion object {
            // Same as openWakeWord's custom_verifier_threshold default, below this the verifier isn't run
            const val VERIFIER_MIN_SCORE = 0.1f
        }

    }

}
