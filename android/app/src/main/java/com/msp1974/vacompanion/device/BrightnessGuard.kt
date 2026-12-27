package com.msp1974.vacompanion.device

import android.content.Context
import android.provider.Settings
import timber.log.Timber

/**
 * Puts the screen brightness back if the app goes while the screen saver (or any other lowered
 * brightness) is on.
 *
 * With the permission to change system settings the app lowers the device's own brightness, and a
 * device keeps that when the app is closed or crashes, so the screen is left almost black. So the
 * brightness and its mode are written down, in a file, before they are lowered, and put back when
 * the lowered brightness ends, when the app is closed, when it crashes, and when it next starts
 * (for a process killed without a chance to run anything).
 *
 * Works from a plain Context so a crash handler can use it.
 */
object BrightnessGuard {
    private const val PREFS = "brightness_guard"
    private const val KEY_BRIGHTNESS = "brightness"
    private const val KEY_MODE = "mode"

    /** Writes down the current brightness, unless it already has (so a second dimming doesn't keep the dim one). */
    fun remember(context: Context) {
        if (!Settings.System.canWrite(context)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_BRIGHTNESS)) return
        try {
            val resolver = context.contentResolver
            val brightness = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
            val mode = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            // Not apply(): this has to be on disk before whatever comes next, which may be a crash.
            prefs.edit().putInt(KEY_BRIGHTNESS, brightness).putInt(KEY_MODE, mode).commit()
        } catch (e: Exception) {
            Timber.w(e, "Could not note the screen brightness")
        }
    }

    /** The brightness is normal again by itself: forget what was written down. */
    fun forget(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_BRIGHTNESS)) prefs.edit().clear().commit()
    }

    /** Puts back what was written down, if anything. True if it did. */
    fun restore(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_BRIGHTNESS)) return false
        try {
            if (Settings.System.canWrite(context)) {
                val resolver = context.contentResolver
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, prefs.getInt(KEY_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, prefs.getInt(KEY_BRIGHTNESS, 128))
                Timber.i("Screen brightness put back to ${prefs.getInt(KEY_BRIGHTNESS, 128)}")
            }
        } catch (e: Exception) {
            Timber.w(e, "Could not put the screen brightness back")
        }
        prefs.edit().clear().commit()
        return true
    }
}
