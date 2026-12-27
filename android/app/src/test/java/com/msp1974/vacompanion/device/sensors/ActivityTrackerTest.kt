package com.msp1974.vacompanion.device.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityTrackerTest {
    private var now = 1_000L
    private val changes = mutableListOf<Boolean>()

    private fun tracker(timeoutMs: Long = 60_000) = object : ActivityTracker(timeoutMs, { now }) {
        override fun onChange(active: Boolean) {
            changes.add(active)
        }
    }

    private fun ActivityTracker.after(ms: Long) {
        now += ms
        tick()
    }

    @Test fun startsActiveAndGoesInactiveAfterTheTimeout() {
        val t = tracker()
        assertTrue(t.active)
        t.after(59_999)
        assertTrue(t.active)
        t.after(1)
        assertFalse(t.active)
        assertEquals(listOf(false), changes)
    }

    @Test fun aTriggerRestartsTheTimeout() {
        val t = tracker()
        t.after(50_000)
        t.trigger()
        t.after(50_000)
        assertTrue(t.active)
        t.after(10_000)
        assertFalse(t.active)
    }

    @Test fun aTriggerWhileInactiveMakesItActiveAgain() {
        val t = tracker()
        t.after(60_000)
        t.trigger()
        assertTrue(t.active)
        assertEquals(listOf(false, true), changes)
    }

    @Test fun triggersWhileActiveDoNotReportAChange() {
        val t = tracker()
        t.trigger()
        t.trigger()
        assertEquals(emptyList<Boolean>(), changes)
    }

    @Test fun aHoldKeepsItActiveHoweverLong() {
        val t = tracker()
        t.hold("menu")
        t.after(10 * 60_000)
        assertTrue(t.active)
    }

    @Test fun theTimeoutStartsAgainWhenTheLastHoldIsReleased() {
        val t = tracker()
        t.hold("menu")
        t.hold("voice")
        t.after(5 * 60_000)
        t.release("menu")
        t.after(2 * 60_000)
        assertTrue(t.active)
        t.release("voice")
        t.after(59_000)
        assertTrue(t.active)
        t.after(1_000)
        assertFalse(t.active)
    }

    @Test fun aHoldTakenWhileInactiveMakesItActive() {
        val t = tracker()
        t.after(60_000)
        t.hold("alarm")
        assertTrue(t.active)
    }

    @Test fun releasingAHoldThatWasNotHeldChangesNothing() {
        val t = tracker()
        t.after(50_000)
        t.release("menu")
        t.after(10_000)
        assertFalse(t.active)
    }

    @Test fun takingTheSameHoldTwiceNeedsOneRelease() {
        val t = tracker()
        t.hold("menu")
        t.hold("menu")
        t.release("menu")
        t.after(60_000)
        assertFalse(t.active)
    }

    @Test fun aHoldWithAMaximumAgeLapsesByItself() {
        val t = tracker()
        t.hold("voice", maxAgeMs = 180_000)
        t.after(179_000)
        assertTrue(t.active)
        t.after(1_000)          // the hold lapses; the timeout starts from here
        assertTrue(t.active)
        t.after(60_000)
        assertFalse(t.active)
    }

    @Test fun zeroMeansNeverInactive() {
        val t = tracker(timeoutMs = 0)
        t.after(24 * 3_600_000L)
        assertTrue(t.active)
    }

    @Test fun settingZeroMakesAnInactiveDeviceActiveAndKeepsItSo() {
        val t = tracker()
        t.after(60_000)
        assertFalse(t.active)
        t.setTimeout(0)
        assertTrue(t.active)
        t.after(10 * 3_600_000L)
        assertTrue(t.active)
    }

    @Test fun changingTheTimeoutRestartsItFromNow() {
        val t = tracker()
        t.after(50_000)
        t.setTimeout(30_000)
        t.after(29_000)
        assertTrue(t.active)
        t.after(1_000)
        assertFalse(t.active)
    }

    @Test fun anInactiveDeviceStaysInactiveWithoutChangeReports() {
        val t = tracker()
        t.after(60_000)
        t.after(60_000)
        t.after(60_000)
        assertEquals(listOf(false), changes)
    }
}

class ShouldStartScreenSaverTest {
    @Test fun startsOnlyWhenWantedTheScreenIsOnAndTheSaverIsNot() {
        assertTrue(endsScreenSaver("touch", false, false, false, false))
        assertTrue(endsScreenSaver("path changed to /x", false, false, false, false))
        assertFalse(endsScreenSaver("bump", false, false, false, false))
        assertTrue(endsScreenSaver("bump", false, true, false, false))
        assertFalse(endsScreenSaver("wake_word", false, true, true, true))
        assertTrue(endsScreenSaver("wake_word", true, false, false, false))
        assertFalse(endsScreenSaver("motion", true, true, false, true))
        assertTrue(endsScreenSaver("proximity near", false, false, false, true))
        assertTrue(shouldStartScreenSaver(enabled = true, screenOn = true, screenSaverOn = false))
        assertFalse(shouldStartScreenSaver(enabled = false, screenOn = true, screenSaverOn = false))
        assertFalse(shouldStartScreenSaver(enabled = true, screenOn = false, screenSaverOn = false))
        assertFalse(shouldStartScreenSaver(enabled = true, screenOn = true, screenSaverOn = true))
    }
}
