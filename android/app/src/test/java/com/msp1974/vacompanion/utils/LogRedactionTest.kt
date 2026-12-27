package com.msp1974.vacompanion.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactionTest {
    @Test
    fun hidesTheSignatureOfASignedAddress() {
        val text = """{"screen_saver_images":["http://ha:8123/media/a.jpg?authSig=abc.def-123&x=1","http://ha/b.jpg?authSig=zzz"]}"""
        val out = LogRedaction.redact(text)
        assertFalse(out.contains("abc.def-123"))
        assertFalse(out.contains("zzz"))
        assertTrue(out.contains("authSig=***&x=1"))
        assertTrue(out.contains("a.jpg"))
    }

    @Test
    fun leavesOtherTextAlone() {
        assertEquals("nothing secret here", LogRedaction.redact("nothing secret here"))
    }
}
