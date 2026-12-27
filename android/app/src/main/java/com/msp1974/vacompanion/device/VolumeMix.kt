package com.msp1974.vacompanion.device

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Keeps the music volume and the voice (notification) volume independent on a device whose
 * firmware ties them together (issue #281: Meta Portal+ on Android 9 has one volume for the music,
 * notification, ring, system and TTS streams, while the ES8 and others keep them apart).
 *
 * The system has a single volume for both, so it is set to the larger of the two wanted values and
 * the quieter one is turned down inside the app, by a gain on the players that make it. Both
 * settings are stream indexes, 0..max, as everywhere else in the app.
 *
 * Pure so it can be unit tested; [LinkedVolume] applies it to the system.
 */
object VolumeMix {
    /** [master] is the system stream index to set; the gains are 0..1 for the players. */
    data class Mix(val master: Int, val musicGain: Float, val voiceGain: Float)

    fun mix(music: Int, voice: Int): Mix {
        val master = max(music, voice).coerceAtLeast(0)
        if (master == 0) return Mix(0, 1f, 1f)
        return Mix(master, music.coerceAtLeast(0) / master.toFloat(), voice.coerceAtLeast(0) / master.toFloat())
    }

    /**
     * The system volume was changed from outside the app (a hardware volume key, the system UI) from
     * [oldMaster] to [newMaster]: scale both settings by the same ratio so their balance is kept.
     * Returns the new (music, voice).
     */
    fun scaled(music: Int, voice: Int, oldMaster: Int, newMaster: Int, maxIndex: Int): Pair<Int, Int> {
        val top = max(maxIndex, 0)
        val target = newMaster.coerceIn(0, top)
        if (oldMaster <= 0) return target to target
        val ratio = target / oldMaster.toFloat()
        fun scale(v: Int) = (v * ratio).roundToInt().coerceIn(0, top)
        var m = scale(music)
        var v = scale(voice)
        // Rounding must not leave the louder of the two off the new master, or setting the system
        // volume from them would move it again.
        val loudest = max(music, voice)
        if (loudest > 0 && max(m, v) != target) {
            if (music >= voice) m = target else v = target
        }
        return min(m, top) to min(v, top)
    }

    /**
     * The alarm stream's index to use for a wanted alarm volume. Android never lets the alarm stream
     * below 1, and on a Meta Portal+ index 1 is -90 dB, which is no sound at all, so an alarm set
     * to 0 or 1 never rang (#281). Floor it at a fifth of the range so an alarm is always heard.
     */
    fun alarmIndex(wanted: Int, maxIndex: Int): Int {
        if (maxIndex <= 0) return wanted
        val floor = max(2, Math.ceil(maxIndex * ALARM_FLOOR_FRACTION).toInt()).coerceAtMost(maxIndex)
        return wanted.coerceIn(floor, maxIndex)
    }

    private const val ALARM_FLOOR_FRACTION = 0.2

    /**
     * An index to probe the notification stream with that differs from both current values, so a
     * change in the music stream can only have come from the probe. Null if there is no room.
     */
    fun probeIndex(notification: Int, music: Int, maxIndex: Int): Int? =
        (1..maxIndex).firstOrNull { it != notification && it != music }
}
