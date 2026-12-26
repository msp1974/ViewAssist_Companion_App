package com.msp1974.vacompanion.device

import android.view.KeyEvent

/** Recognises a device's physical microphone mute button. */
object MicMuteButton {
    /**
     * Linux KEY_MICMUTE. Android's generic key layout has no entry for it, so it reaches the app as
     * KEYCODE_UNKNOWN and only the scan code tells it apart.
     */
    const val SCANCODE_MICMUTE = 248

    fun matches(keyCode: Int, scanCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_MUTE ||
            (keyCode == KeyEvent.KEYCODE_UNKNOWN && scanCode == SCANCODE_MICMUTE)

    /** One press toggles once: not on release, nor on the repeats of a button held down. */
    fun isPress(action: Int, repeatCount: Int): Boolean =
        action == KeyEvent.ACTION_DOWN && repeatCount == 0
}
