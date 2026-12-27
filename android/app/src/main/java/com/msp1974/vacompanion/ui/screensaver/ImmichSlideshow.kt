package com.msp1974.vacompanion.ui.screensaver

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.msp1974.vacompanion.settings.APPConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * A slideshow of photos from an Immich server, each fading into the next and drifting slowly (which
 * also keeps the screen from burning in), with a small moving clock over them if [showClock].
 *
 * Until the first photo has loaded the screen is black. If the server can't be used (no address or
 * key, can't be reached, no photos) it shows the clock, and tries again every minute.
 */
@Composable
fun ImmichSlideshow(night: Boolean, showClock: Boolean, config: APPConfig) {
    val context = LocalContext.current
    val metrics = context.resources.displayMetrics
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    val seconds = config.screenSaverInterval

    LaunchedEffect(Unit) {
        val api = if (config.immichUrl.isBlank() || config.immichApiKey.isBlank()) null
        else ImmichApi(config.immichUrl, config.immichApiKey)
        if (api == null) {
            Timber.i("Immich screen saver: the address or API key is not set")
            unavailable = true
            return@LaunchedEffect
        }
        while (true) {
            val ids = api.photoIds(config.immichAlbum)
            if (ids.isNullOrEmpty()) {
                unavailable = true
                delay(RETRY_MS)
                continue
            }
            // Fetch the next photo while the current one is showing.
            var next = async(Dispatchers.IO) { load(api, ids.first(), metrics.widthPixels, metrics.heightPixels) }
            for (index in ids.indices) {
                val bitmap = next.await()
                if (index + 1 < ids.size) {
                    next = async(Dispatchers.IO) { load(api, ids[index + 1], metrics.widthPixels, metrics.heightPixels) }
                }
                if (bitmap != null) {
                    photo = bitmap
                    unavailable = false
                    delay(seconds * 1000L)
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (unavailable && photo == null) {
            ClockScreenSaver(night)
        } else {
            Crossfade(targetState = photo, animationSpec = tween(1500), label = "photo") { bitmap ->
                if (bitmap != null) {
                    // A slow drift in, over the time the photo is showing.
                    var drifting by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { drifting = true }
                    val zoom by animateFloatAsState(
                        if (drifting) 1.08f else 1f, tween(seconds * 1000 + 1500, easing = LinearEasing), label = "zoom"
                    )
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().graphicsLayer(scaleX = zoom, scaleY = zoom),
                    )
                }
            }
            if (night) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
            if (showClock) ClockScreenSaver(night, small = true)
        }
    }
}

private const val RETRY_MS = 60_000L

/** Downloads a photo and shrinks it to about the size of the screen, so it doesn't take too much memory. */
private suspend fun load(api: ImmichApi, id: String, width: Int, height: Int): Bitmap? = withContext(Dispatchers.IO) {
    val bytes = api.preview(id) ?: return@withContext null
    try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width && bounds.outHeight / (sample * 2) >= height) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Exception) {
        Timber.w("Immich: could not read a photo: ${e.javaClass.simpleName}")
        null
    }
}
