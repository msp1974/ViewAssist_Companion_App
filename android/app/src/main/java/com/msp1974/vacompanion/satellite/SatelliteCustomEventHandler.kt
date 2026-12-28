package com.msp1974.vacompanion.satellite

import android.content.Context
import android.media.AudioManager
import com.msp1974.vacompanion.device.AudioVolumeManager
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.LinkedVolume
import com.msp1974.vacompanion.device.VolumeMix
import com.msp1974.vacompanion.device.VolumeManager
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import com.msp1974.vacompanion.utils.SoundControl
import com.msp1974.vacompanion.utils.WebViewGestureDetector
import com.msp1974.vacompanion.wyoming.WyomingInfoBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import com.msp1974.vacompanion.utils.LogRedaction
import timber.log.Timber
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.milliseconds


class SatelliteCustomEventHandler(
    val context: Context,
    val deviceManager: DeviceManager,
    val scope: CoroutineScope,
    val satellite: Satellite
): EventListener {

    val volumeManager = VolumeManager(context)
    internal val linkedVolume = LinkedVolume(deviceManager.config, AudioVolumeManager(context))
    val config = deviceManager.config

    private val serviceStarted = CompletableDeferred<Int>()

    fun run() {
        scope.launch {
            start()
        }
        Timber.d("Satellite custom event handler started")
    }

    suspend fun start() {
        withContext(Dispatchers.Default) {
            val job = launch {
                try {
                    config.eventBroadcaster.addListener(this@SatelliteCustomEventHandler)
                    awaitCancellation()
                } finally {
                    config.eventBroadcaster.removeListener(this@SatelliteCustomEventHandler)
                }
            }


            serviceStarted.await()
            job.cancel()
            Timber.d("Satellite custom event handler stopped")
        }
    }

    fun stop() {
        serviceStarted.complete(0)
    }

    // The initial settings from HA are processed before this handler is listening, and the config
    // properties only notify on a change from their in-memory default, so push the volumes to the
    // device explicitly once they have arrived.
    fun applyVolumes() {
        linkedVolume.detectIfNeeded()
        if (linkedVolume.active) {
            // Setting the notification volume would only be overwritten by the music volume.
            linkedVolume.apply()
        } else {
            if (!SoundControl.isDoNotDisturbEnabled(context)) {
                volumeManager.setVolume(AudioManager.STREAM_NOTIFICATION, config.notificationVolume)
            }
            volumeManager.setVolume(AudioManager.STREAM_MUSIC, config.musicVolume)
        }
        setAlarmVolume(config.alarmVolume)
    }

    private fun setAlarmVolume(wanted: Int) {
        val max = AudioVolumeManager(context).getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val index = VolumeMix.alarmIndex(wanted, max)
        if (index != wanted) Timber.i("Alarm volume $wanted would be too quiet to hear, using $index (of $max)")
        volumeManager.setVolume(AudioManager.STREAM_ALARM, index)
    }

    override fun onEventTriggered(event: Event) {
        var consumed = true
        when (event.eventName) {
            "isMuted" -> {
                try {
                    satellite.muteMicrophone(event.newValue as Boolean)
                } catch (e: Exception) {
                    Timber.e("Error setting muted: ${e.message.toString()}")
                }
            }
            "notificationVolume", "musicVolume" -> if (linkedVolume.active) {
                if (!linkedVolume.updatingSettings) linkedVolume.apply()
            } else if (event.eventName == "musicVolume") {
                volumeManager.setVolume(AudioManager.STREAM_MUSIC, event.newValue as Int)
            } else {
                if (!SoundControl.isDoNotDisturbEnabled(context)) {
                    volumeManager.setVolume(AudioManager.STREAM_NOTIFICATION, event.newValue as Int)
                }
            }
            "alarmVolume" -> setAlarmVolume(event.newValue as Int)
            "wakeWord", "wakeWord2", "wakeWordSound", "wakeWordSound2", "wakeWordThreshold", "wakeWordEngine" -> {
                scope.launch {
                    satellite.restartWakeWordDetection()
                }
            }
            "recognitionError" -> {
                val errorText = event.oldValue as? String ?: ""
                if (errorText.isNotEmpty()) {
                    config.eventBroadcaster.notifyEvent(Event("showToastError", "", errorText))
                }

                if (config.wakeWordSound != "none") {
                    satellite.playErrorSound()
                }
                //audioRoute = AudioRouteOption.DETECT
                satellite.sendDiagnostics(0f, 0f)
            }
            "doNotDisturb" -> {
                volumeManager.setDoNotDisturb(event.newValue as Boolean)
                satellite.sendSetting("do_not_disturb", event.newValue)
            }
            "screenSaver" -> {
                satellite.sendSetting("screen_saver", event.newValue)
            }
            "screenSaverType" -> {
                satellite.sendSetting("screen_saver_type", event.newValue)
            }
            "currentPath" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("current_path", event.newValue.toString())
                        })
                    }
                )
            }
            "screenOn" -> {
                val isOn = event.newValue as Boolean
                satellite.sendSetting("screen_on", isOn)
                if (isOn && config.enableMotionDetection) {
                    // Force restart of camera when screen turns on to ensure recovery
                    scope.launch {
                        satellite.startMotionDetection(delay=1)
                    }
                }
            }
            "motionDetectionMode" -> {
                // The shared CameraController lets motion/face detection run alongside the
                // on-device preview and the RTSP stream, so this no longer needs to defer to
                // cameraStreamActive.
                val mode = event.newValue as String
                if (mode != "none") {
                    scope.launch { satellite.startMotionDetection() }
                } else {
                    scope.launch { satellite.stopMotionDetection() }
                }
            }
            "motion" -> {
                val value = event.newValue as? Boolean ?: true
                config.lastMotion = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("motion_detected", value)
                            if (value) {
                                put("last_motion", config.lastMotion)
                            }
                        })
                    }
                )
            }
            "lastActivity" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("last_activity", config.lastActivity)
                        })
                    }
                )
            }
            "musicPlayerPlayingStatus" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("media_player", {
                            put("playing", event.newValue as Boolean)
                        })
                    }
                )
            }
            "rtspClientCount" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("rtsp_clients", event.newValue as Int)
                        })
                    }
                )
            }
            "updateAvailableWakeWords" -> {
                val infoBuilder = WyomingInfoBuilder(deviceManager)
                satellite.sendEvent("info", infoBuilder.buildInfo())
            }
            "updateCustomFiles", "sendspinServersChanged" -> {
                satellite.sendCapabilities()
            }
            "gesture" -> {
                val data = event.newValue as? WebViewGestureDetector.GestureEvent
                if (data != null) {
                    satellite.sendCustomEvent("gesture",
                        buildJsonObject {
                            put("gesture", data.direction.toString().lowercase()  )
                            put("touch_points", data.pointers)
                            put("x", data.startX)
                            put("y", data.startX)
                        }
                    )
                }
            }
            "proximity" -> {
                val value = event.newValue as? Float
                if (value != null) {
                    satellite.sendCustomEvent("proximity",
                        buildJsonObject {
                            put("proximity", value)
                            put("near", value == 0f)
                        }
                    )
                }
            }
            else -> consumed = false
        }
        if (consumed) {
            Timber.d("Event: ${event.eventName} - ${LogRedaction.redact(event.newValue.toString())}")
        }
    }
}