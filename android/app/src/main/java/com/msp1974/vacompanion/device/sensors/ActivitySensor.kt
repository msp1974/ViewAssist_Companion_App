package com.msp1974.vacompanion.device.sensors

import android.content.Context
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Reports to Home Assistant whether someone is using the device (see [ActivityTracker]), and
 * listens for what counts as activity.
 *
 * Counted as a trigger:
 *  - what other parts of the app report as [ActivityEvents.TRIGGER]: a touch or key press, the
 *    quick actions opened, a wake word this device is answering, the start of a voice response, an
 *    action sent by Home Assistant that a person would notice, a charger plugged in or out, a turn
 *    of the device;
 *  - and, from events that already exist, a change of path in the dashboard, a bump, something near
 *    the proximity sensor, motion or a face seen by the camera, and the screen being switched on or
 *    the screen saver ended by Home Assistant.
 *
 * Held (the device stays active) by [ActivityEvents.HOLD]: this app not being in front, the menu,
 * quick actions or a dialog open, the connection or sign-in screens, a voice interaction, voice
 * playback, an alarm sounding, diagnostics showing and downloads. Music playing is neither.
 */
class ActivitySensor(
    private val context: Context,
    private val config: APPConfig,
) : Sensor, EventListener {

    companion object {
        internal val basicSensor = Sensor.BasicSensor(
            "activity",
            type = -7, // Custom type
            name = "Activity Sensor",
        )
        private const val TICK_MS = 1000L
    }

    override var onUpdate: ((String, Any) -> Unit)? = null

    private val tracker = object : ActivityTracker(config.activityTimeout * 1000L) {
        override fun onChange(active: Boolean) {
            Timber.d("Activity: $active (holds: ${heldKeys()})")
            Sensor.sensorWorkerScope.launch { onSensorUpdated(basicSensor.id, active) }
        }
    }

    private var ticker: Job? = null

    init {
        if (config.diagnosticsEnabled) tracker.hold("diagnostics")
        config.eventBroadcaster.addListener(this)
        ticker = Sensor.sensorWorkerScope.launch {
            while (isActive) {
                delay(TICK_MS)
                tracker.tick()
            }
        }
    }

    override fun onEventTriggered(event: Event) {
        when (event.eventName) {
            ActivityEvents.TRIGGER -> tracker.trigger()
            ActivityEvents.HOLD -> {
                val key = event.oldValue as? String ?: return
                if (event.newValue == true) {
                    tracker.hold(key, ActivityEvents.MAX_HOLD_MS[key.substringBefore(':')])
                } else {
                    tracker.release(key)
                }
            }
            "diagnosticsEnabled" -> if (event.newValue == true) tracker.hold("diagnostics") else tracker.release("diagnostics")
            "activityTimeout" -> tracker.setTimeout((event.newValue as Int) * 1000L)
            "currentPath", "deviceBump" -> tracker.trigger()
            // 0 is "near" for the proximity sensor.
            "proximity" -> if (event.newValue == 0f) tracker.trigger()
            "motion", "screenOn" -> if (event.newValue == true) tracker.trigger()
            "screenSaver" -> if (event.newValue == false) tracker.trigger()
        }
    }

    override fun hasSensor(context: Context): Boolean = true

    override fun requiredPermissions(): Array<String> = emptyArray()

    override suspend fun getAvailableSensors(context: Context): List<Sensor.BasicSensor> {
        return listOf(basicSensor)
    }

    // Asked for when a Home Assistant connection starts, which has no value for it yet.
    override suspend fun requestSensorUpdate(context: Context) {
        onSensorUpdated(basicSensor.id, tracker.active)
    }

    override fun stop() {
        ticker?.cancel()
        config.eventBroadcaster.removeListener(this)
    }
}
