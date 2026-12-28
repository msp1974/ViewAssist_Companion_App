package com.msp1974.vacompanion.utils

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraLoggingTest {
    @After
    fun reset() = ExtraLogging.select(null)

    @Test
    fun none_until_chosen() {
        assertEquals(ExtraLogging.NONE, ExtraLogging.selected)
        assertFalse(ExtraLogging.isOn(ExtraLogging.BT_PROXY))
    }

    @Test
    fun only_the_chosen_area_is_on() {
        ExtraLogging.select("bt_proxy")
        assertTrue(ExtraLogging.isOn(ExtraLogging.BT_PROXY))
        assertFalse(ExtraLogging.isOn(ExtraLogging.NONE))
    }

    @Test
    fun an_unknown_value_means_none() {
        ExtraLogging.select("bt_proxy")
        ExtraLogging.select("something_new")
        assertEquals(ExtraLogging.NONE, ExtraLogging.selected)
        assertFalse(ExtraLogging.isOn(ExtraLogging.BT_PROXY))
    }
}
