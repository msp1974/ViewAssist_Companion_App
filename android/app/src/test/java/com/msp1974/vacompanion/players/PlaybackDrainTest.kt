package com.msp1974.vacompanion.players

import com.msp1974.vacompanion.players.PlaybackDrain.MARGIN_MS
import com.msp1974.vacompanion.players.PlaybackDrain.waitMs
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackDrainTest {
    @Test
    fun waitsForTheUnplayedFrames() =
        assertEquals(200 + MARGIN_MS, waitMs(22050, 17640, 8820, 22050))

    @Test
    fun waitsForShortAudioThatHasNotStarted() =
        assertEquals(100 + MARGIN_MS, waitMs(2205, 0, 8820, 22050))

    @Test
    fun wrongPositionIsCappedAtTheBuffer() =
        assertEquals(400 + MARGIN_MS, waitMs(220500, 0, 8820, 22050))

    @Test
    fun positionPastTheEndOnlyWaitsTheMargin() =
        assertEquals(MARGIN_MS, waitMs(100, -1, 8820, 22050))

    @Test
    fun nothingWrittenDoesNotWait() = assertEquals(0L, waitMs(0, 0, 8820, 22050))
}
