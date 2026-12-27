package com.msp1974.vacompanion.utils

import android.app.AppOpsManager
import android.content.Context
import android.location.LocationManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.core.location.LocationManagerCompat

// Shared by the BLE scanner and settings UI. BLE scan results require Location to be on
// because the manifest does not declare neverForLocation (which would hide beacons).
fun isSystemLocationEnabled(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
        // AndroidX checks GPS/network providers before API 28. Devices such as the
        // NSPanel Pro have neither provider, but can scan BLE when Location is on.
        return Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.LOCATION_MODE,
            Settings.Secure.LOCATION_MODE_OFF,
        ) != Settings.Secure.LOCATION_MODE_OFF
    }
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
    return LocationManagerCompat.isLocationEnabled(lm)
}

// The permission stays granted while the app is in the background, but "while in use" access can
// still be denied at that moment. The app-op gives the current answer. Android 9 and below have no
// such restriction.
fun isLocationAccessAllowedNow(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
    val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return true
    return appOps.unsafeCheckOpNoThrow(
        AppOpsManager.OPSTR_FINE_LOCATION, Process.myUid(), context.packageName
    ) == AppOpsManager.MODE_ALLOWED
}
