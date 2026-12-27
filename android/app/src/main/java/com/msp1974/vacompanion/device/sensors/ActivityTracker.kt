package com.msp1974.vacompanion.device.sensors

import android.os.SystemClock
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event

/**
 * Whether someone is using the device (#314), as a true/false that goes false after a timeout
 * with nothing happening.
 *
 * Two kinds of input:
 *  - a **trigger** is a single event (a touch, a wake word...): it makes the device active and
 *    restarts the timeout;
 *  - a **hold** is a condition that lasts (the menu is open, a voice response is playing...): the
 *    device stays active while any is held, and the timeout restarts when the last one is released.
 *
 * It never reads the clock itself except through [clock], and it is moved on by [tick], so a test
 * can drive it with a fake clock. [onChange] is called, outside the lock, whenever [active] changes.
 */
abstract class ActivityTracker(
    timeoutMs: Long,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private class Hold(val since: Long, val maxAgeMs: Long?)

    private val lock = Any()
    private val holds = HashMap<String, Hold>()
    private var timeoutMs = timeoutMs
    private var lastActivity = clock()

    /** True until the timeout passes with nothing happening. */
    @Volatile
    var active = true
        private set

    abstract fun onChange(active: Boolean)

    /** Something happened: the device is active and the timeout starts again. */
    fun trigger() {
        val changed = synchronized(lock) {
            lastActivity = clock()
            setActive(true)
        }
        if (changed) onChange(true)
    }

    /**
     * A condition that keeps the device active has started. A hold with a [maxAgeMs] is dropped
     * after that long, so a condition whose end is never reported can't keep the device active
     * for ever.
     */
    fun hold(key: String, maxAgeMs: Long? = null) {
        val changed = synchronized(lock) {
            holds[key] = Hold(clock(), maxAgeMs)
            setActive(true)
        }
        if (changed) onChange(true)
    }

    /** The condition [key] has ended. The timeout starts again once none are left. */
    fun release(key: String) {
        synchronized(lock) {
            if (holds.remove(key) != null && holds.isEmpty()) lastActivity = clock()
        }
    }

    /** [ms] of 0 (or less) means never go inactive. The timeout starts again from now. */
    fun setTimeout(ms: Long) {
        val changed = synchronized(lock) {
            timeoutMs = ms.coerceAtLeast(0)
            lastActivity = clock()
            if (timeoutMs == 0L) setActive(true) else false
        }
        if (changed) onChange(true)
    }

    /** Call about once a second: this is what makes the device inactive. */
    fun tick() {
        val changed = synchronized(lock) {
            val now = clock()
            val expired = holds.filterValues { it.maxAgeMs != null && now - it.since >= it.maxAgeMs }.keys
            if (expired.isNotEmpty()) {
                expired.forEach { holds.remove(it) }
                if (holds.isEmpty()) lastActivity = now
            }
            if (active && timeoutMs > 0 && holds.isEmpty() && now - lastActivity >= timeoutMs) {
                active = false
                true
            } else {
                false
            }
        }
        if (changed) onChange(false)
    }

    /** The holds in force, for the log. */
    fun heldKeys(): Set<String> = synchronized(lock) { holds.keys.toSet() }

    // Call with the lock held. Returns true if it changed.
    private fun setActive(value: Boolean): Boolean {
        if (active == value) return false
        active = value
        return true
    }
}

/**
 * Whether going inactive should start the screen saver: only if that is switched on, the screen
 * is on (a screen that is off needs nothing) and the saver isn't already showing.
 */
fun shouldStartScreenSaver(enabled: Boolean, screenOn: Boolean, screenSaverOn: Boolean): Boolean =
    enabled && screenOn && !screenSaverOn

/**
 * Whether an activity trigger ends a running screen saver. The ones that also switch the screen on
 * follow their own "screen on with..." setting; everything else (a touch, a key, the dashboard
 * changing path, the quick actions, a voice response...) always ends it.
 */
fun endsScreenSaver(source: String, onWakeWord: Boolean, onBump: Boolean, onMotion: Boolean, onProximity: Boolean): Boolean =
    when (source) {
        "wake_word" -> onWakeWord
        "bump" -> onBump
        "motion" -> onMotion
        "proximity near" -> onProximity
        else -> true
    }

/**
 * How the rest of the app reports activity: through the config's event broadcaster like other
 * cross-cutting state, so nothing needs a reference to the sensor.
 */
object ActivityEvents {
    const val TRIGGER = "activityTrigger"
    const val HOLD = "activityHold"

    // Holds whose end is reported by something that can fail to, so they lapse by themselves.
    val MAX_HOLD_MS = mapOf(
        "voice" to 3 * 60_000L,
        "voice_playback" to 5 * 60_000L,
        "sign_in" to 2 * 60_000L,
        "download" to 15 * 60_000L,
    )

    /** [source] only says what happened, for the log. */
    fun trigger(config: APPConfig, source: String) {
        config.eventBroadcaster.notifyEvent(Event(TRIGGER, "", source))
    }

    /** A condition that keeps the device active has started ([held] true) or ended. */
    fun hold(config: APPConfig, key: String, held: Boolean) {
        config.eventBroadcaster.notifyEvent(Event(HOLD, key, held))
    }
}
