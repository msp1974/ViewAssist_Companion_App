package com.msp1974.vacompanion.device.camera

import android.annotation.SuppressLint
import android.graphics.Matrix
import android.graphics.Rect
import android.media.Image
import androidx.camera.core.FlashState
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.camera.core.ImmutableImageInfo
import androidx.camera.core.impl.TagBundle
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal [ImageProxy] wrapping a raw [Image] from an [android.media.ImageReader]. Lets a frame
 * captured by [Camera2DirectSource] (the quirks-only direct-Camera2 backend - see
 * [DeviceCameraQuirks]) be handed to the exact same [androidx.camera.core.ImageAnalysis.Analyzer]
 * callback CameraX would otherwise drive, so `MotionDetector` never needs to know which backend
 * produced the frame.
 *
 * [ImmutableImageInfo.create]/[TagBundle.emptyBundle] are `@RestrictTo`'d to CameraX's own
 * library group, hence the suppression below - but they're the only way to build an [ImageInfo]
 * without CameraX's internal pipeline, and are exactly what this bridge needs.
 */
@SuppressLint("RestrictedApi", "UnsafeOptInUsageError")
class DirectImageProxy(
    private val image: Image,
    rotationDegrees: Int,
    /** Called once, the first time the frame is closed. */
    private val onClose: (() -> Unit)? = null,
) : ImageProxy {

    private val closed = AtomicBoolean(false)

    private val info: ImageInfo = ImmutableImageInfo.create(
        TagBundle.emptyBundle(),
        image.timestamp,
        rotationDegrees,
        Matrix(),
        FlashState.UNKNOWN,
    )

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            image.close()
        } finally {
            onClose?.invoke()
        }
    }

    override val width: Int get() = image.width
    override val height: Int get() = image.height
    override val format: Int get() = image.format
    override val cropRect: Rect get() = image.cropRect
    override fun setCropRect(rect: Rect?) { image.cropRect = rect }
    override fun getImageInfo(): ImageInfo = info
    override fun getImage(): Image = image

    override fun getPlanes(): Array<ImageProxy.PlaneProxy> =
        image.planes.map { plane ->
            object : ImageProxy.PlaneProxy {
                override val rowStride: Int get() = plane.rowStride
                override val pixelStride: Int get() = plane.pixelStride
                override val buffer: ByteBuffer get() = plane.buffer
            }
        }.toTypedArray()
}
