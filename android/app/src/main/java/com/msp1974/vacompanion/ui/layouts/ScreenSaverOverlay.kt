package com.msp1974.vacompanion.ui.layouts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput

/**
 * The screen saver: a black layer over whatever is showing, on the same screen as the dashboard,
 * which carries on running underneath it. (The blank screen, BlackScreen, replaces the dashboard
 * and stops it.)
 *
 * It takes every touch, so the one that ends the screen saver doesn't also press something in the
 * dashboard under it.
 */
@Composable
fun ScreenSaverOverlay() {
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
    )
}
