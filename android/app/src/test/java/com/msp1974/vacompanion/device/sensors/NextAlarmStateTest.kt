package com.msp1974.vacompanion.device.sensors

import org.junit.Assert.assertEquals
import org.junit.Test

class NextAlarmStateTest {
    @Test fun noAlarmIsEmptyTimeAndPackage() {
        val m = NextAlarmState(null, "com.android.deskclock").toMap()
        assertEquals("", m["next_alarm"])
        assertEquals("", m["next_alarm_package"])
    }

    @Test fun anAlarmIsAnIsoUtcTimeAndItsPackage() {
        // 2026-12-28T07:00:00Z
        val m = NextAlarmState(1_798_441_200_000L, "com.android.deskclock").toMap()
        assertEquals("2026-12-28T07:00:00Z", m["next_alarm"])
        assertEquals("com.android.deskclock", m["next_alarm_package"])
    }

    @Test fun millisecondsAreKeptInTheTime() {
        assertEquals("2026-12-28T07:00:00.123Z", NextAlarmState(1_798_441_200_123L).isoTime)
    }

    @Test fun equalStatesAreEqualSoAnUnchangedAlarmIsNotResent() {
        assertEquals(NextAlarmState(5L, "a"), NextAlarmState(5L, "a"))
    }
}
