package com.msp1974.vacompanion.ui.screensaver

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenSaverTypeTest {
    @Test
    fun unknownTypeIsTheDefault() {
        assertEquals(ScreenSaverType.BLACK, ScreenSaverType.normalise("nonsense"))
        assertEquals(ScreenSaverType.BLACK, ScreenSaverType.normalise(null))
        assertEquals(ScreenSaverType.CLOCK, ScreenSaverType.normalise("clock"))
    }

    @Test
    fun onlyBlackLowersTheBrightness() {
        assertTrue(ScreenSaverType.lowersBrightness(ScreenSaverType.BLACK))
        assertTrue(ScreenSaverType.lowersBrightness("unknown"))
        assertFalse(ScreenSaverType.lowersBrightness(ScreenSaverType.CLOCK))
    }

    @Test
    fun clockAlwaysMovesFarEnough() {
        val random = Random(1)
        var spot = ClockPlacement.CENTRE
        repeat(500) {
            val next = ClockPlacement.next(spot, random)
            assertTrue(ClockPlacement.distance(spot, next) >= ClockPlacement.MIN_MOVE)
            assertTrue(next.x in 0f..1f && next.y in 0f..1f)
            spot = next
        }
    }

    @Test
    fun clockIsDimmerAtNight() {
        assertTrue(ClockPlacement.brightness(true) < ClockPlacement.brightness(false))
    }
}
