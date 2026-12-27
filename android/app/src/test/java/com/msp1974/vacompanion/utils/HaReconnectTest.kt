package com.msp1974.vacompanion.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaReconnectTest {
    @Test fun readsTheScriptResultsEvaluateJavascriptReturns() {
        assertEquals(HaReconnect.Outcome.CONNECTED, HaReconnect.parse("\"connected\""))
        assertEquals(HaReconnect.Outcome.DISPATCHED, HaReconnect.parse("\"dispatched\""))
        assertEquals(HaReconnect.Outcome.WAITING, HaReconnect.parse("\"hidden\""))
        assertEquals(HaReconnect.Outcome.WAITING, HaReconnect.parse("\"no-hass\""))
    }

    @Test fun aMissingOrUnexpectedResultMeansTryAgain() {
        assertEquals(HaReconnect.Outcome.WAITING, HaReconnect.parse(null))
        assertEquals(HaReconnect.Outcome.WAITING, HaReconnect.parse("null"))
        assertEquals(HaReconnect.Outcome.WAITING, HaReconnect.parse(""))
    }

    @Test fun onlyConnectedAndNotHomeAssistantStopTheChecking() {
        assertTrue(HaReconnect.Outcome.CONNECTED.done)
        assertTrue(HaReconnect.Outcome.NOT_HOME_ASSISTANT.done)
        assertFalse(HaReconnect.Outcome.DISPATCHED.done)
        assertFalse(HaReconnect.Outcome.WAITING.done)
    }

    @Test fun theScriptOnlyActsWhenVisibleAndHomeAssistantIsDisconnected() {
        val s = HaReconnect.SCRIPT
        assertTrue(s.indexOf("document.hidden") < s.indexOf("dispatchEvent"))
        assertTrue(s.indexOf("hass.connected !== false") < s.indexOf("dispatchEvent"))
        assertTrue(s.contains("new Event('visibilitychange')"))
    }

    @Test fun theScriptNeverReloadsThePage() {
        assertFalse(HaReconnect.SCRIPT.contains("reload"))
        assertFalse(HaReconnect.SCRIPT.contains("location"))
    }

    @Test fun triesForSeveralSecondsBeforeGivingUp() {
        assertTrue(HaReconnect.MAX_ATTEMPTS >= 5)
        assertTrue(HaReconnect.MAX_ATTEMPTS * HaReconnect.RETRY_INTERVAL_MS in 8_000L..20_000L)
    }
}

class HaReconnectForceScriptTest {
    @Test fun theForcedScriptSendsTheEventWhateverTheConnectionButNeverWhenHidden() {
        val s = HaReconnect.FORCE_SCRIPT
        assertTrue(s.indexOf("document.hidden") < s.indexOf("dispatchEvent"))
        assertFalse(s.contains("connected"))
        assertTrue(s.contains("new Event('visibilitychange')"))
    }

    @Test fun theForcedScriptNeverReloadsThePage() {
        assertFalse(HaReconnect.FORCE_SCRIPT.contains("reload"))
        assertFalse(HaReconnect.FORCE_SCRIPT.contains("location"))
    }
}
