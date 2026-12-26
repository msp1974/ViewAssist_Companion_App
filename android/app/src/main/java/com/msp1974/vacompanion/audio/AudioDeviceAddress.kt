package com.msp1974.vacompanion.audio

import android.media.AudioDeviceInfo
import android.os.Build

/**
 * The device's HAL address ("bottom", "back", ...), which tells apart devices of one type such as a
 * tablet's two built-in mics. `AudioDeviceInfo.getAddress()` only exists from Android 9 (API 28);
 * calling it on Android 8.0/8.1 throws NoSuchMethodError, which `catch (e: Exception)` doesn't
 * catch. Blank where it isn't available.
 */
val AudioDeviceInfo.addressOrBlank: String
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) address.orEmpty() else ""
