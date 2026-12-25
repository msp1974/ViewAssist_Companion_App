package com.msp1974.vacompanion.device

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicMuteButtonTest {
    @Test
    fun `recognises the unmapped kernel key and the android mute key`() {
        assertTrue(MicMuteButton.matches(KeyEvent.KEYCODE_UNKNOWN, 248))
        assertTrue(MicMuteButton.matches(KeyEvent.KEYCODE_MUTE, 0))
    }

    @Test
    fun `leaves the other keys alone`() {
        assertFalse(MicMuteButton.matches(KeyEvent.KEYCODE_UNKNOWN, 0))
        assertFalse(MicMuteButton.matches(KeyEvent.KEYCODE_VOLUME_UP, 115))
        assertFalse(MicMuteButton.matches(KeyEvent.KEYCODE_VOLUME_DOWN, 248))
    }

    @Test
    fun `only the first down event counts as a press`() {
        assertTrue(MicMuteButton.isPress(KeyEvent.ACTION_DOWN, 0))
        assertFalse(MicMuteButton.isPress(KeyEvent.ACTION_DOWN, 1))
        assertFalse(MicMuteButton.isPress(KeyEvent.ACTION_UP, 0))
    }
}
