package com.msp1974.vacompanion.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LogRedactionTest {
    @Test
    fun hidesTheKeyInJsonAndMapText() {
        val json = """{type=custom-event, data={"settings":{"immich_api_key":"abc123","immich_album":"Holiday"}}}"""
        val out = LogRedaction.redact(json)
        assertFalse(out.contains("abc123"))
        assertEquals(true, out.contains("Holiday"))
        assertFalse(LogRedaction.redact("settings={immich_api_key=abc123, a=b}").contains("abc123"))
    }

    @Test
    fun leavesOtherTextAlone() {
        assertEquals("nothing secret here", LogRedaction.redact("nothing secret here"))
    }
}
