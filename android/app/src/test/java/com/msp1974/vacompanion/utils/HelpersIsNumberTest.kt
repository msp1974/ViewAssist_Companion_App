package com.msp1974.vacompanion.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HelpersIsNumberTest {
    @Test fun numbersAreNumbers() {
        assertTrue(Helpers.isNumber("0"))
        assertTrue(Helpers.isNumber("12"))
        assertTrue(Helpers.isNumber("3.5"))
        assertTrue(Helpers.isNumber(".5"))
    }

    @Test fun emptyAndLoneDotAreNotNumbersBecauseToFloatThrowsOnThem() {
        assertFalse(Helpers.isNumber(""))
        assertFalse(Helpers.isNumber("."))
    }

    @Test fun textAndTimesAreNotNumbers() {
        assertFalse(Helpers.isNumber("abc"))
        assertFalse(Helpers.isNumber("1.2.3"))
        assertFalse(Helpers.isNumber("2026-12-28T07:00:00Z"))
        assertFalse(Helpers.isNumber("com.android.deskclock"))
    }
}
