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
import com.msp1974.vacompanion.device.authentication.HttpClientProvider
import io.ktor.client.plugins.retry
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * A slideshow of the pictures in [images] (addresses Home Assistant sends, from the media source
 * folder chosen there), each fading into the next and drifting slowly (which also keeps the screen
 * from burning in), with the time and date in the bottom left corner if [showClock].
 *
 * In night mode there are no pictures: the screen is black, with the moving clock if [showClock]
 * (nothing is downloaded either).
 *
 * Until the first picture has loaded the screen is black. With no pictures, or none that can be
 * downloaded, it shows the clock, and tries again every minute. A new list starts it again.
 */
@Composable
fun MediaSourceSlideshow(night: Boolean, showClock: Boolean, images: List<String>, seconds: Int) {
    val metrics = LocalContext.current.resources.displayMetrics
    var photo by remember(images) { mutableStateOf<Bitmap?>(null) }
    var unavailable by remember(images) { mutableStateOf(images.isEmpty()) }

    // Night: black, and the clock if wanted. Done after the state above so the slideshow starts afresh
    // when night mode ends.
    if (night) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            if (showClock) ClockScreenSaver(night = true)
        }
        return
    }

    LaunchedEffect(images) {
        if (images.isEmpty()) {
            Timber.i("Media source screen saver: no pictures have been sent from Home Assistant")
            return@LaunchedEffect
        }
        while (true) {
            val order = images.shuffled()
            var shown = 0
            // Fetch the next picture while the current one is showing.
            var next = async(Dispatchers.IO) { load(order.first(), metrics.widthPixels, metrics.heightPixels) }
            for (index in order.indices) {
                val bitmap = next.await()
                if (index + 1 < order.size) {
                    next = async(Dispatchers.IO) { load(order[index + 1], metrics.widthPixels, metrics.heightPixels) }
                }
                if (bitmap != null) {
                    photo = bitmap
                    unavailable = false
                    shown++
                    delay(seconds * 1000L)
                }
            }
            if (shown == 0) {
                unavailable = true
                delay(RETRY_MS)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (unavailable && photo == null) {
            ClockScreenSaver(night = false)
        } else {
            Crossfade(targetState = photo, animationSpec = tween(1500), label = "photo") { bitmap ->
                if (bitmap != null) {
                    // A slow drift in, over the time the picture is showing.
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
            if (showClock) CornerClock(night = false)
        }
    }
}

private const val RETRY_MS = 60_000L

// The same kind of client the app uses to download from Home Assistant.
private val client by lazy { HttpClientProvider(ignoreSslErrors = { true }).get() }

/** Downloads a picture and shrinks it to about the size of the screen, so it doesn't take too much memory. */
private suspend fun load(url: String, width: Int, height: Int): Bitmap? = withContext(Dispatchers.IO) {
    try {
        // No retries: a refused address (run out) won't work the next time, and the next picture is waiting.
        val response = client.get(url) { retry { noRetry() } }
        if (!response.status.isSuccess()) {
            // The address is signed and runs out after a day; Home Assistant sends fresh ones every hour.
            Timber.w("Media source screen saver: a picture could not be downloaded (HTTP ${response.status.value})")
            return@withContext null
        }
        val bytes = response.bodyAsBytes()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width && bounds.outHeight / (sample * 2) >= height) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Exception) {
        Timber.w("Media source screen saver: could not get a picture: ${e.javaClass.simpleName}")
        null
    }
}
