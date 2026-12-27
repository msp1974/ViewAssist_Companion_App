package com.msp1974.vacompanion.ui.screensaver

import kotlin.random.Random

/**
 * The kinds of screen saver. The value is what is stored and what Home Assistant's select uses, so
 * add new ones to the end of [ALL] and give each a composable in ScreenSaverOverlay.
 */
object ScreenSaverType {
    /** A black screen at the lowest brightness. */
    const val BLACK = "black"

    /** The time and date on black, moved about so nothing burns in. */
    const val CLOCK = "clock"

    /** Pictures from the Home Assistant media source folder chosen in Home Assistant. */
    const val MEDIA_SOURCE = "media_source"

    /** The same, with a small clock over them. */
    const val MEDIA_SOURCE_CLOCK = "media_source_clock"

    const val DEFAULT = BLACK
    val ALL = listOf(BLACK, CLOCK, MEDIA_SOURCE, MEDIA_SOURCE_CLOCK)

    fun showsPhotos(type: String): Boolean = normalise(type).let { it == MEDIA_SOURCE || it == MEDIA_SOURCE_CLOCK }

    /** An unknown value (a type from a newer version) is shown as the default. */
    fun normalise(value: String?): String = if (value in ALL) value!! else DEFAULT

    /**
     * Whether the screen is taken down to its lowest brightness. Only the black one is: the others
     * are meant to be seen, and night mode darkens them (the brightness is then the night one).
     */
    fun lowersBrightness(type: String): Boolean = normalise(type) == BLACK
}

/**
 * Where the clock sits, and how it moves, so no pixel stays lit in one place (burn-in). The clock
 * moves to a new random place every minute, at least [MIN_MOVE] of the free space away, so the move
 * is always noticeable and it never lands where it just was.
 */
object ClockPlacement {
    const val MIN_MOVE = 0.25f

    /** A position as fractions (0..1) of the room the clock has to move in. */
    data class Spot(val x: Float, val y: Float)

    val CENTRE = Spot(0.5f, 0.5f)

    fun next(from: Spot, random: Random): Spot {
        repeat(20) {
            val spot = Spot(random.nextFloat(), random.nextFloat())
            if (distance(from, spot) >= MIN_MOVE) return spot
        }
        // Can't fail to find one 20 times in practice; go to the opposite side if it does.
        return Spot(1f - from.x, 1f - from.y)
    }

    fun distance(a: Spot, b: Spot): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /** How bright the clock is, 0..1: dimmed a lot at night. */
    fun brightness(night: Boolean): Float = if (night) 0.3f else 0.9f
}
