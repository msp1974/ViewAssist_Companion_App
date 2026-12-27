package com.msp1974.vacompanion.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameAuthTest {
    @Test fun successDeliversTheTokenToTheFramesCallback() {
        val s = FrameAuth.deliveryScript(true, "ABC.def-123", 1750)
        assertTrue(s.contains("w.externalAuthSetToken(true, {\"access_token\":\"ABC.def-123\",\"expires_in\":1750})"))
    }

    @Test fun failureTellsTheFramesWithoutAToken() {
        val s = FrameAuth.deliveryScript(false)
        assertTrue(s.contains("w.externalAuthSetToken(false)"))
        assertFalse(s.contains("access_token"))
    }

    @Test fun onlyFramesOfTheSameOriginAreGivenIt() {
        val s = FrameAuth.deliveryScript(true, "t", 1)
        assertTrue(s.contains("cw.location.origin === origin"))
        // inside shadow roots too, where window.frames does not look
        assertTrue(s.contains("e.shadowRoot"))
    }

    @Test fun aTokenCannotBreakOutOfItsString() {
        val s = FrameAuth.deliveryScript(true, "a\"b\\c');alert(1);//", 1)
        assertTrue(s.contains("\"access_token\":\"a\\\"b\\\\c');alert(1);//\""))
    }
}
