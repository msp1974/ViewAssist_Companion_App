package com.msp1974.vacompanion.ui.layouts

import android.text.format.DateFormat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.msp1974.vacompanion.ui.screensaver.ClockPlacement
import com.msp1974.vacompanion.ui.screensaver.ScreenSaverType
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * The screen saver: a layer over whatever is showing, on the same screen as the dashboard, which
 * carries on running underneath it (or is paused, see MainActivity.syncWebViewWithScreenSaver). The
 * blank screen, BlackScreen, is different: it replaces the dashboard.
 *
 * [type] is one of [ScreenSaverType]. Every type is on a black background that takes every touch,
 * so the one that ends the screen saver doesn't also press something in the dashboard under it.
 */
@Composable
fun ScreenSaverOverlay(type: String, night: Boolean) {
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
            else -> Unit // black
        }
    }
}

/**
 * The time and date, moved to a new place every minute (see [ClockPlacement]) and dimmed at night.
 * The time is shown the way the device is set (12 or 24 hour).
 */
@Composable
private fun ClockScreenSaver(night: Boolean) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val is24Hour = remember { DateFormat.is24HourFormat(context) }
    val locale = remember { Locale.getDefault() }
    val timeFormat = remember {
        SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, if (is24Hour) "Hm" else "hm"), locale)
    }
    val dateFormat = remember {
        SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "EEEEdMMMM"), locale)
    }

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var spot by remember { mutableStateOf(ClockPlacement.CENTRE) }
    var size by remember { mutableStateOf(IntOffset.Zero) }
    val random = remember { Random(System.nanoTime()) }

    // On the minute: the new time, and a new place.
    LaunchedEffect(Unit) {
        var first = true
        while (true) {
            now = System.currentTimeMillis()
            if (!first) spot = ClockPlacement.next(spot, random)
            first = false
            delay(60_000L - now % 60_000L + 50L)
        }
    }

    val fx by animateFloatAsState(spot.x, tween(4000), label = "clockX")
    val fy by animateFloatAsState(spot.y, tween(4000), label = "clockY")
    val level by animateFloatAsState(ClockPlacement.brightness(night), tween(1500), label = "clockLevel")
    val colour = Color(red = level, green = level, blue = level)

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val boxW = with(density) { maxWidth.roundToPx() }
        val boxH = with(density) { maxHeight.roundToPx() }
        // The time's size follows the screen, so it is as big as it can be without leaving it.
        val timeSize: TextUnit = with(density) { (minOf(boxW * 0.2f, boxH * 0.3f)).toSp() }
        val freeX = (boxW - size.x).coerceAtLeast(0)
        val freeY = (boxH - size.y).coerceAtLeast(0)

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .onSizeChanged { size = IntOffset(it.width, it.height) }
                .offset { IntOffset((freeX * fx).toInt(), (freeY * fy).toInt()) }
        ) {
            Text(
                text = timeFormat.format(Date(now)),
                color = colour,
                fontSize = timeSize,
                fontWeight = FontWeight.Light,
                textAlign = TextAlign.Center,
            )
            Text(
                text = dateFormat.format(Date(now)),
                color = colour,
                fontSize = (timeSize.value / 4f).sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}
