package com.msp1974.vacompanion.device

import com.msp1974.vacompanion.ui.screensaver.ScreenSaverType

import android.annotation.SuppressLint
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.msp1974.vacompanion.VACADeviceAdminReceiver
import android.view.Display
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Logger
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import timber.log.Timber

enum class ScreenOnMode {
    ON, ON_DIM, ON_DARK, OFF
}

class ScreenUtils (val context: Context, val config: APPConfig) : ContextWrapper(context) {
    var log = Logger()
    private val firebase = FirebaseManager.getInstance(context)

    private var wakeLock: PowerManager.WakeLock? = null
    var initBrightness: Float = 0f

    init {
        initBrightness = getScreenBrightness()
    }

    /**
     * [setOverlay] shows or hides the blank screen that replaces the dashboard (used for the screen
     * being off); [setScreenSaver] shows or hides the screen saver, a black layer over the
     * dashboard, which keeps running underneath.
     */
    suspend fun setScreenMode(
        mode: ScreenOnMode,
        window: Window,
        isDeviceAdmin: Boolean,
        setOverlay: (Boolean) -> Unit,
        setScreenSaver: (Boolean) -> Unit,
    ) {
        log.i("ScreenUtils - Setting screen mode: $mode")
        when (mode) {
            ScreenOnMode.ON -> {
                setOverlay(false)
                setScreenSaver(false)
                setScreenAlwaysOn(window, config.screenAlwaysOn)
                applyBrightness(window)
                BrightnessGuard.forget(context)
                setScreenTimeout(config.screenTimeout)
                wakeScreen()
            }
            ScreenOnMode.ON_DIM -> {
                setOverlay(false)
                setScreenSaver(false)
                BrightnessGuard.remember(context)
                setScreenAlwaysOn(window, true)
                setScreenAutoBrightness(false)
                setScreenBrightness(window, 0.01f)
                wakeScreen()
            }
            ScreenOnMode.ON_DARK -> {
                // The screen saver: the dashboard stays up and running under a black layer, at the
                // lowest brightness. It isn't swapped for a blank screen, which stops the page and
                // so makes Home Assistant think nobody is looking at it.
                setOverlay(false)
                setScreenSaver(true)
                setScreenAlwaysOn(window, true)
                if (ScreenSaverType.lowersBrightness(config.screenSaverType)) {
                    BrightnessGuard.remember(context)
                    setScreenAutoBrightness(false)
                    setScreenBrightness(window, 0.01f)
                } else {
                    // A screen saver to be seen (the clock): the normal brightness, which is the
                    // night one while night mode is on.
                    applyBrightness(window)
                    BrightnessGuard.forget(context)
                }
                wakeScreen()
            }
            ScreenOnMode.OFF -> {
                setScreenSaver(false)
                if (isDeviceAdmin) {
                    setPartialWakeLock()
                    lockScreen()
                } else {
                    log.d("Simulating screen off via timeout and black overlay")
                    try {
                        BrightnessGuard.remember(context)
                        setPartialWakeLock()
                        setScreenAlwaysOn(window, false)
                        setScreenAutoBrightness(false)
                        setScreenBrightness(window, 0.01f)
                        setOverlay(true)

                        if (setScreenTimeout(1000)) {
                            // Wait up to 15 seconds for the screen to actually turn off
                            delay(1000) // Give it a second to start dimming
                            withTimeout(15000) {
                                while (!isScreenOff()) {
                                    delay(200)
                                }
                            }
                            log.d("Screen verified as OFF")
                        }
                    } catch (e: Exception) {
                        log.w("Simulated sleep interrupted or timed out: $e")
                    } finally {
                        // Restore original values so the next wake event is clean
                        // Doing this while the screen is off prevents the "1 second turn off"
                        // from happening immediately on the next wake.
                        setScreenTimeout(config.screenTimeout)
                        applyBrightness(window)
                        BrightnessGuard.forget(context)
                        setOverlay(false)
                        log.d("Screen settings restored for next wake")
                    }
                }
            }
        }
    }

    /**
     * Sets the normal (screen on) brightness: the night mode brightness while night mode is on,
     * overriding automatic brightness, otherwise the brightness / automatic brightness settings.
     */
    fun applyBrightness(window: Window) {
        if (config.nightMode) {
            setScreenAutoBrightness(false)
            setScreenBrightness(window, config.brightnessNightMode)
        } else {
            setScreenAutoBrightness(config.screenAutoBrightness)
            setScreenBrightness(window, config.screenBrightness)
        }
    }

    fun getScreenBrightness(): Float {
        return Settings.System.getInt(
            contentResolver,
            Settings.System.SCREEN_BRIGHTNESS
        ) / 255f
    }

    fun setScreenBrightness(window: Window, brightness: Float) {
        try {
            if (!getScreenAutoBrightnessMode()) {
                if (canWriteScreenSetting()) {
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS,
                        (brightness * 255).toInt()
                    )
                } else {
                    val layout: WindowManager.LayoutParams? = window.attributes
                    layout?.screenBrightness = brightness
                    window.attributes = layout
                }
            }
        } catch (e: Exception) {
            log.e("Error setting screen brightness: $e")
            firebase.logException(e)
        }
    }

    fun getScreenAutoBrightnessMode(): Boolean {
        return getDeviceBrightnessMode() == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    }

    fun setScreenAutoBrightness(state: Boolean) {
        if (!state) {
            setDeviceBrightnessMode(false)
        } else {
            setDeviceBrightnessMode(true)
        }
    }

    fun setScreenAlwaysOn(window: Window, state: Boolean) {
        // wake lock
        Timber.d("Setting screen always on: $state")
        window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        window.decorView.keepScreenOn = state
        if (state) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun getDeviceBrightnessMode(): Int {
        try {
            return Settings.System.getInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE
            ) //this will return integer (0 or 1)
        } catch (e: Settings.SettingNotFoundException) {
            log.e("No screen brightness mode setting available")
            return -1
        }
    }

    fun setDeviceBrightnessMode(automatic: Boolean = false) {
        if (!canWriteScreenSetting()) {
            return
        }
        val mode = getDeviceBrightnessMode()
        try {
            if (automatic) {
                if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL) {
                    //reset back to automatic mode
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                    )
                }
            } else {
                if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                    //Automatic mode, need to be in manual to change brightness
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                    )
                }
            }
        } catch (e: SecurityException) {
            log.e("Error setting screen brightness mode: $e")
            firebase.logException(e)
        }
    }

    /**
     * Sets the screen orientation: "auto" follows the device's orientation sensor, the other modes
     * lock it. Unknown modes are ignored.
     *
     * "auto" must not be SCREEN_ORIENTATION_UNSPECIFIED. That means "no preference", so the system
     * decides, and with the user's auto-rotate setting off - normal on a wall-mounted kiosk - it
     * simply holds whatever rotation the screen is already in. On Android 8.x, which keeps the last
     * forced orientation until told otherwise, going from a locked mode back to "auto" then leaves
     * the screen stuck in the locked orientation. FULL_SENSOR asks for the sensor outright, and
     * unlike USER/UNSPECIFIED it doesn't depend on the auto-rotate setting. (All orientations,
     * including upside-down, are allowed; a kiosk can be mounted either way up.)
     */
    @SuppressLint("SourceLockedOrientationActivity")
    fun setScreenOrientation(activity: Activity, mode: String) {
        val orientation = when (mode) {
            "auto" -> if (hasOrientationSensor()) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR
            } else {
                // Nothing to follow, so leave it to the system.
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "reverse_portrait" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            "reverse_landscape" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> {
                log.w("Ignoring unknown screen orientation mode: $mode")
                return
            }
        }
        if (activity.requestedOrientation != orientation) {
            log.d("Setting screen orientation: $mode")
            activity.requestedOrientation = orientation
        }
    }

    private fun hasOrientationSensor(): Boolean {
        val pm = context.packageManager
        return pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER) ||
            pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE)
    }

    fun wakeScreen(lockDuration: Long = 500) {
        log.d("Acquiring screen on wake lock")
        
        // Activity-level wake flags
        (context as? Activity)?.let { activity ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                activity.setTurnScreenOn(true)
                activity.setShowWhenLocked(true)
            } else {
                activity.window?.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
                activity.window?.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            }
        }

        if (wakeLock != null && wakeLock!!.isHeld) {
            wakeLock!!.release()
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "vacompanion.ScreenUtils:wakeLock"
        )
        wakeLock?.acquire(lockDuration)
    }

    fun setPartialWakeLock() {
        if (wakeLock != null && wakeLock!!.isHeld) {
            wakeLock!!.release()
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "vacompanion.ScreenUtils:partialWakeLock"
        )
        wakeLock?.acquire()
    }

    fun lockScreen() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(applicationContext, VACADeviceAdminReceiver::class.java)
        if (!dpm.isAdminActive(admin)) {
            log.w("Unable to lock screen - device admin not granted")
            return
        }
        try {
            dpm.lockNow()
        } catch (e: SecurityException) {
            log.w("Unable to lock screen: ${e.message}")
        }
    }

    fun canWriteScreenSetting(): Boolean {
        return Settings.System.canWrite(applicationContext)
    }

    fun isScreenOn(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isInteractive
    }

    fun isScreenOff(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return display.state == Display.STATE_OFF
        } else {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            return wm.defaultDisplay.state == Display.STATE_OFF
        }
    }

    fun getScreenTimeout(): Int {
        return Settings.System.getString(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT).toInt()
    }

    fun setScreenTimeout(timeout: Int): Boolean {
        if (canWriteScreenSetting()) {
            try {
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, timeout)
                return true
            } catch (e: Exception) {
                log.e("Error setting screen timeout: $e")
                return false
            }
        }
        return false
    }

    /** Hides the navigation bar, and the status bar too unless [hideStatusBar] is false. */
    fun hideSystemUI(window: Window, hideStatusBar: Boolean = true) {
        // The theme sets windowFullscreen, which keeps the status bar hidden; clear it when shown.
        if (hideStatusBar) {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).let { controller ->
                if (hideStatusBar) {
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    controller.show(WindowInsetsCompat.Type.statusBars())
                    controller.hide(WindowInsetsCompat.Type.navigationBars())
                }
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            val decorView: View = window.decorView
            var flags = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
            if (hideStatusBar) {
                flags = flags or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_FULLSCREEN
            }
            decorView.setSystemUiVisibility(flags)
        }
    }
}