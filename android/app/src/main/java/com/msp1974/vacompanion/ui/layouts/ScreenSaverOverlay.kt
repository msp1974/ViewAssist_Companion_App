package com.msp1974.vacompanion.ui.layouts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import com.msp1974.vacompanion.ui.screensaver.ClockScreenSaver
import com.msp1974.vacompanion.ui.screensaver.MediaSourceSlideshow
import com.msp1974.vacompanion.ui.screensaver.ScreenSaverType

/**
 * The screen saver: a layer over whatever is showing, on the same screen as the dashboard, which
 * carries on running underneath it (or is paused, see MainActivity.syncWebViewWithScreenSaver). The
 * blank screen, BlackScreen, is different: it replaces the dashboard.
 *
 * [type] is one of [ScreenSaverType]. Every type is on a black background that takes every touch,
 * so the one that ends the screen saver doesn't also press something in the dashboard under it.
 */
@Composable
fun ScreenSaverOverlay(type: String, night: Boolean, images: List<String>, seconds: Int) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            }
    ) {
        when (ScreenSaverType.normalise(type)) {
            ScreenSaverType.CLOCK -> ClockScreenSaver(night)
            ScreenSaverType.MEDIA_SOURCE -> MediaSourceSlideshow(night, showClock = false, images = images, seconds = seconds)
            ScreenSaverType.MEDIA_SOURCE_CLOCK -> MediaSourceSlideshow(night, showClock = true, images = images, seconds = seconds)
            else -> Unit // black
        }
    }
}
