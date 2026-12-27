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
            if (!active) startScreenSaverIfWanted()
            Sensor.sensorWorkerScope.launch { onSensorUpdated(basicSensor.id, active) }
        }
    }

    private var ticker: Job? = null

    init {
        if (config.diagnosticsEnabled) hold("diagnostics", true)
        config.eventBroadcaster.addListener(this)
        // Starting the app is activity: on from the start (the tracker starts active), and the state
        // goes to Home Assistant when the sensor is added and again when it connects.
        trigger("app started")
        ticker = Sensor.sensorWorkerScope.launch {
            while (isActive) {
                delay(TICK_MS)
                tracker.tick()
            }
        }
    }

    override fun onEventTriggered(event: Event) {
        when (event.eventName) {
            ActivityEvents.TRIGGER -> trigger(event.newValue.toString())
            ActivityEvents.HOLD -> hold(event.oldValue as? String ?: return, event.newValue == true)
            "diagnosticsEnabled" -> hold("diagnostics", event.newValue == true)
            "activityTimeout" -> tracker.setTimeout((event.newValue as Int) * 1000L)
            // Switched on while already inactive: start it now rather than at the next change.
            "screenSaverOnInactive" -> if (event.newValue == true && !tracker.active) startScreenSaverIfWanted()
            "currentPath" -> trigger("path changed to ${event.newValue}")
            "deviceBump" -> trigger("bump")
            // 0 is "near" for the proximity sensor.
            "proximity" -> if (event.newValue == 0f) trigger("proximity near")
            "motion" -> if (event.newValue == true) trigger("motion")
            "screenOn" -> if (event.newValue == true) trigger("screen switched on")
            "screenSaver" -> if (event.newValue == false) trigger("screen saver ended")
        }
    }

    private fun startScreenSaverIfWanted() {
        if (shouldStartScreenSaver(config.screenSaverOnInactive, config.screenOn, config.screenSaver)) {
            Timber.i("Inactive: starting the screen saver")
            config.screenSaver = true
        }
    }

    // Logged at info so what keeps the sensor on can be seen in the logs: each trigger, and each
    // hold as it starts and ends (not the repeats of one already in force).
    private fun trigger(source: String) {
        Timber.i("Activity detected: $source")
        tracker.trigger()
        // Someone is here: end the screen saver, for the triggers that would also switch the screen on.
        if (config.screenSaver && endsScreenSaver(
                source, config.screenOnWakeWord, config.screenOnBump, config.screenOnMotion, config.screenOnProximity
            )) {
            Timber.i("Activity detected: ending the screen saver")
            config.screenSaver = false
        }
    }

    private fun hold(key: String, held: Boolean) {
        if (held) {
            if (key !in tracker.heldKeys()) Timber.i("Activity hold started: $key")
            tracker.hold(key, ActivityEvents.MAX_HOLD_MS[key.substringBefore(':')])
        } else {
            if (key in tracker.heldKeys()) Timber.i("Activity hold ended: $key")
            tracker.release(key)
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
