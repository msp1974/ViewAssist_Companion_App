package com.msp1974.vacompanion.device.camera

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import timber.log.Timber

/**
 * Picks the camera the app uses. The app wants the front camera, but some firmware reports its only
 * camera with another facing (the Lenovo Smart Display 7 declares a front camera yet reports it as
 * LENS_FACING_BACK). So: the first front-facing camera if there is one, otherwise - when the system
 * says the device has a camera - the first camera there is.
 */
object CameraSelector {

    /** The id of the camera to use, or null if the device has none that can be listed. */
    fun selectCameraId(context: Context): String? {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = cameraManager.cameraIdList
            val front = ids.firstOrNull {
                cameraManager.getCameraCharacteristics(it)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            }
            if (front != null) return front

            val pm = context.packageManager
            val deviceHasCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT) ||
                pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
            val fallback = if (deviceHasCamera) ids.firstOrNull() else null
            if (fallback != null) {
                val facing = cameraManager.getCameraCharacteristics(fallback)
                    .get(CameraCharacteristics.LENS_FACING)
                Timber.w("CameraSelector: no front-facing camera, using id $fallback (facing=$facing)")
            }
            fallback
        } catch (e: Exception) {
            // CameraManager can fail on restricted or non-standard devices
            Timber.e(e, "CameraSelector: error choosing a camera")
            null
        }
    }
}
