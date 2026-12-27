package com.msp1974.vacompanion.ui.layouts.config

import com.msp1974.vacompanion.ui.screensaver.ScreenSaverType

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.filled.*
import com.msp1974.vacompanion.ui.VAViewModel
import kotlin.math.roundToInt

private const val APPEARANCE = "Appearance"
private const val BRIGHTNESS = "Brightness"
private const val SCREEN = "Screen"
private const val WAKE = "Wake the screen"

fun displayConfig(vm: VAViewModel): ConfigSection {
    val c = vm.config
    val hardware = vm.deviceInfo.hardware
    val hasCamera = hardware.hasFrontCamera
    val hasAccelerometer = hardware.hasAccelerometer
    val hasProximity = hardware.hasProximitySensor
    return ConfigSection(
        "Display", Icons.Default.Brightness6, listOf(
            ConfigItem.Toggle(BRIGHTNESS, "Automatic brightness", null, Icons.Default.BrightnessAuto,
                key = "screen_auto_brightness", get = { c.screenAutoBrightness }, set = { c.screenAutoBrightness = it }),
            ConfigItem.IntValue(BRIGHTNESS, "Brightness", "Used when automatic brightness is off",
                Icons.Default.Brightness6, key = "screen_brightness", min = 0, max = 100, unit = "%",
                get = { (c.screenBrightness * 100).roundToInt() }, set = { c.screenBrightness = it / 100f }),

            ConfigItem.Toggle(BRIGHTNESS, "Night mode", "Use the night brightness below instead of automatic brightness",
                Icons.Default.Bedtime, key = "night_mode", get = { c.nightMode }, set = { c.nightMode = it }),
            ConfigItem.IntValue(BRIGHTNESS, "Night mode brightness", "Used while night mode is on",
                Icons.Default.Brightness3, key = "brightness_night_mode", min = 0, max = 25, unit = "%",
                get = { (c.brightnessNightMode * 100).roundToInt() }, set = { c.brightnessNightMode = it / 100f }),

            ConfigItem.Toggle(SCREEN, "Always on", "Never switch the screen off", Icons.Default.LightMode,
                key = "screen_always_on", get = { c.screenAlwaysOn }, set = { c.screenAlwaysOn = it }),
            ConfigItem.IntValue(SCREEN, "Screen timeout", "How long before the screen switches off",
                Icons.Default.Timer, key = "screen_timeout", min = 10, max = 3600, step = 10, unit = " sec",
                get = { c.screenTimeout / 1000 }, set = { c.screenTimeout = it * 1000 }),
            ConfigItem.Options(APPEARANCE, "Screen orientation", null, Icons.Default.ScreenRotation,
                key = "screen_orientation_mode",
                options = friendlyOptions("auto", "portrait", "landscape", "reverse_portrait", "reverse_landscape"),
                get = { c.screenOrientationMode }, set = { c.screenOrientationMode = it }),
            ConfigItem.Options(SCREEN, "Activity timeout",
                "How long with no touch, voice or other activity before the Activity sensor goes off",
                Icons.Default.TouchApp, key = "activity_timeout",
                options = listOf(
                    "0" to "Never", "15" to "15 seconds", "30" to "30 seconds", "60" to "1 minute",
                    "120" to "2 minutes", "300" to "5 minutes", "600" to "10 minutes", "1200" to "20 minutes",
                    "1800" to "30 minutes", "2700" to "45 minutes", "3600" to "60 minutes",
                ).map { ConfigOption(it.first, it.second) },
                get = { c.activityTimeout.toString() }, set = { c.activityTimeout = it.toInt() },
                toHaValue = { it.toInt() }),
            ConfigItem.Toggle(SCREEN, "Screen saver when inactive", "Start the screen saver when the Activity sensor goes off",
                Icons.Default.Bedtime, key = "screen_saver_on_inactive",
                get = { c.screenSaverOnInactive }, set = { c.screenSaverOnInactive = it }),
            ConfigItem.Toggle(SCREEN, "Screen saver", "Show a blank screen instead of switching off",
                Icons.Default.Bedtime, key = "screen_saver", get = { c.screenSaver }, set = { c.screenSaver = it }),
            ConfigItem.Options(SCREEN, "Screen saver type", "What the screen saver shows. Night mode darkens it",
                Icons.Default.Bedtime, key = "screen_saver_type",
                options = listOf(
                    ScreenSaverType.BLACK to "Black screen",
                    ScreenSaverType.CLOCK to "Clock",
                    ScreenSaverType.IMMICH to "Immich photos",
                    ScreenSaverType.IMMICH_CLOCK to "Immich photos with clock",
                ).map { ConfigOption(it.first, it.second) },
                get = { c.screenSaverType }, set = { c.screenSaverType = it }),
            ConfigItem.Text(SCREEN, "Immich server address", "For the Immich photo screen savers, e.g. http://192.168.1.10:2283",
                Icons.Default.Photo, key = "immich_url", get = { c.immichUrl }, set = { c.immichUrl = it }),
            ConfigItem.Text(SCREEN, "Immich API key", "Needs permission to read albums and assets. Kept on this device only",
                Icons.Default.Key, key = "immich_api_key", secret = true, sendToHA = false,
                get = { c.immichApiKey }, set = { c.immichApiKey = it }),
            ConfigItem.Text(SCREEN, "Immich album", "The name of an album to show. Empty: random photos from everything",
                Icons.Default.PhotoAlbum, key = "immich_album", get = { c.immichAlbum }, set = { c.immichAlbum = it }),
            ConfigItem.Options(SCREEN, "Photo time", "How long each photo shows",
                Icons.Default.Timer, key = "screen_saver_interval",
                options = listOf("10", "15", "30", "60", "120", "300").map {
                    ConfigOption(it, if (it.toInt() < 60) "$it seconds" else "${it.toInt() / 60} minute" + if (it.toInt() >= 120) "s" else "")
                },
                get = { c.screenSaverInterval.toString() }, set = { c.screenSaverInterval = it.toInt() },
                toHaValue = { it.toInt() }),
            ConfigItem.Toggle(SCREEN, "Screen saver does not stop dashboard",
                "Keep the dashboard running while the screen saver shows (uses more battery). Off: it pauses, and starts again when the screen saver ends",
                Icons.Default.Bedtime, key = "screen_saver_keeps_webview",
                get = { c.screenSaverKeepsWebView }, set = { c.screenSaverKeepsWebView = it }),

            ConfigItem.Toggle(APPEARANCE, "Dark mode", null, Icons.Default.DarkMode,
                key = "dark_mode", get = { c.darkMode }, set = { c.darkMode = it }),
            ConfigItem.IntValue(APPEARANCE, "Text size", "Dashboard text size as a percentage (0 = default)",
                Icons.Default.TextFields, key = "text_size", min = 0, max = 300, step = 10, unit = "%",
                get = { c.textSize }, set = { c.textSize = it }),
            ConfigItem.IntValue(APPEARANCE, "Zoom level", "Dashboard zoom as a percentage (0 = fit to screen)",
                Icons.Default.ZoomIn, key = "zoom_level", min = 0, max = 300, step = 10, unit = "%",
                get = { c.zoomLevel }, set = { c.zoomLevel = it }),
            ConfigItem.Toggle(APPEARANCE, "Status bar", "Show the Android status bar over the dashboard",
                Icons.Default.Smartphone, key = "show_status_bar",
                get = { c.showStatusBar }, set = { c.showStatusBar = it }),

            ConfigItem.Toggle(WAKE, "On wake word", "Switch the screen on when the wake word is heard",
                Icons.Default.RecordVoiceOver, key = "screen_on_wake_word",
                get = { c.screenOnWakeWord }, set = { c.screenOnWakeWord = it }),

            ConfigItem.Toggle(WAKE, "On motion", "Switch the screen on when motion is detected",
                Icons.AutoMirrored.Filled.DirectionsRun, key = "screen_on_motion",
                get = { c.screenOnMotion }, set = { c.screenOnMotion = it })
                .enabledWhen { hasCamera },
            ConfigItem.Options(WAKE, "Camera motion detection", null, Icons.Default.Videocam,
                key = "motion_detection_mode", options = friendlyOptions("none", "motion", "face"),
                get = { c.motionDetectionMode },
                set = { c.motionDetectionMode = it; c.enableMotionDetection = it != "none" })
                .enabledWhen { hasCamera },
            ConfigItem.IntValue(WAKE, "Motion sensitivity", null, Icons.Default.Tune,
                key = "motion_detection_sensitivity", min = 0, max = 100,
                get = { c.motionDetectionSensitivity }, set = { c.motionDetectionSensitivity = it })
                .enabledWhen { hasCamera },

            ConfigItem.Toggle(WAKE, "On bump", "Switch the screen on when the device is bumped",
                Icons.Default.Vibration, key = "screen_on_bump",
                get = { c.screenOnBump }, set = { c.screenOnBump = it })
                .enabledWhen { hasAccelerometer },
            ConfigItem.FloatValue(WAKE, "Bump sensitivity", null, Icons.Default.Tune,
                key = "bump_sensitivity", min = 0.5f, max = 10f, step = 0.5f,
                get = { c.bumpSensitivity * 10 }, set = { c.bumpSensitivity = it / 10f })
                .enabledWhen { hasAccelerometer },

            ConfigItem.Toggle(WAKE, "On proximity", "Switch the screen on when something comes close",
                Icons.Default.Sensors, key = "screen_on_proximity",
                get = { c.screenOnProximity }, set = { c.screenOnProximity = it })
                .enabledWhen { hasProximity },
            ConfigItem.Info(WAKE, "Proximity threshold", null, Icons.Default.Tune,
                value = { c.rawProximitySensorThreshold.toString() })
                .enabledWhen { hasProximity },
        )
    )
}
