package com.msp1974.vacompanion.device.sensors

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.Instant

/**
 * The next alarm set in the device's own clock app (#258), for HA to show and to run wake-up
 * routines from. Not VACA's alarms, which Home Assistant starts and stops itself.
 *
 * [AlarmManager.getNextAlarmClock] is the system's record of it and needs no permission. The clock
 * app need not be running, and the alarm still rings if this app or Home Assistant is down.
 */
class NextAlarmSensor(private val context: Context) : Sensor {

    companion object {
        internal val basicSensor = Sensor.BasicSensor(
            "next_alarm",
            type = -6, // Custom type
            name = "Next Alarm Sensor",
        )
    }

    override var onUpdate: ((String, Any) -> Unit)? = null
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private var current = NextAlarmState()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            update(force = false)
        }
    }

    init {
        // A protected system broadcast: it is sent whenever the clock app sets, changes or clears
        // an alarm (and when the time or time zone changes what the next one is).
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun update(force: Boolean) {
        val state = try {
            val info = alarmManager.nextAlarmClock
            NextAlarmState(info?.triggerTime, info?.showIntent?.creatorPackage.orEmpty())
        } catch (e: Exception) {
            Timber.w(e, "Could not read the next alarm")
            return
        }
        if (force || state != current) {
            current = state
            Sensor.sensorWorkerScope.launch {
                onSensorUpdated(basicSensor.id, state)
            }
        }
    }

    override fun hasSensor(context: Context): Boolean = true

    override fun requiredPermissions(): Array<String> = emptyArray()

    override suspend fun getAvailableSensors(context: Context): List<Sensor.BasicSensor> {
        return listOf(basicSensor)
    }

    // Asked for when a Home Assistant connection starts, which has no value for it yet.
    override suspend fun requestSensorUpdate(context: Context) {
        update(force = true)
    }

    override fun stop() {
        try {
            context.unregisterReceiver(receiver)
        } catch (e: Exception) {
            Timber.w(e, "Error unregistering next alarm receiver")
        }
    }
}

/** [timeMs] is the alarm's time (epoch milliseconds), null if none is set. */
data class NextAlarmState(
    val timeMs: Long? = null,
    val packageName: String = "",
) {
    /** What HA's timestamp sensor reads: an ISO 8601 time in UTC, or empty for no alarm. */
    val isoTime: String get() = timeMs?.let { Instant.ofEpochMilli(it).toString() } ?: ""

    fun toMap(): Map<String, Any> = mapOf(
        "next_alarm" to isoTime,
        "next_alarm_package" to if (timeMs == null) "" else packageName,
    )
}
