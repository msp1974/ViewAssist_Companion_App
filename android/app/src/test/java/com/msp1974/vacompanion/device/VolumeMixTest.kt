package com.msp1974.vacompanion.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VolumeMixTest {
    @Test fun masterIsTheLouderAndTheQuieterIsScaledDown() {
        val m = VolumeMix.mix(music = 6, voice = 12)
        assertEquals(12, m.master)
        assertEquals(0.5f, m.musicGain, 0.001f)
        assertEquals(1f, m.voiceGain, 0.001f)
    }

    @Test fun musicLouderThanVoice() {
        val m = VolumeMix.mix(music = 14, voice = 7)
        assertEquals(14, m.master)
        assertEquals(1f, m.musicGain, 0.001f)
        assertEquals(0.5f, m.voiceGain, 0.001f)
    }

    @Test fun equalValuesNeedNoGain() {
        val m = VolumeMix.mix(10, 10)
        assertEquals(10, m.master); assertEquals(1f, m.musicGain, 0f); assertEquals(1f, m.voiceGain, 0f)
    }

    @Test fun bothZeroIsSilentWithoutDividingByZero() {
        val m = VolumeMix.mix(0, 0)
        assertEquals(0, m.master); assertEquals(1f, m.musicGain, 0f); assertEquals(1f, m.voiceGain, 0f)
    }

    @Test fun oneZeroKeepsThatPlayerSilent() {
        val m = VolumeMix.mix(music = 0, voice = 9)
        assertEquals(9, m.master); assertEquals(0f, m.musicGain, 0f); assertEquals(1f, m.voiceGain, 0f)
    }

    @Test fun hardwareChangeKeepsTheBalance() {
        // music 6 / voice 12, master 12 -> keys take the master to 6: both halve
        assertEquals(3 to 6, VolumeMix.scaled(6, 12, oldMaster = 12, newMaster = 6, maxIndex = 18))
        // and up
        assertEquals(9 to 18, VolumeMix.scaled(6, 12, oldMaster = 12, newMaster = 18, maxIndex = 18))
    }

    @Test fun hardwareChangeFromSilenceSetsBoth() {
        assertEquals(5 to 5, VolumeMix.scaled(0, 0, oldMaster = 0, newMaster = 5, maxIndex = 18))
    }

    @Test fun hardwareChangeAlwaysLandsTheLouderOnTheNewMaster() {
        // 1/18 of music rounds to zero but the louder (voice) must still sit on the master
        for (old in 2..18) for (new in 1..18) for (a in 0..old) {
            val (m, v) = VolumeMix.scaled(a, old, old, new, 18)
            assertEquals("old=$old new=$new music=$a", new, maxOf(m, v))
        }
    }

    @Test fun alarmIsNeverSilent() {
        assertEquals(4, VolumeMix.alarmIndex(0, 18))
        assertEquals(4, VolumeMix.alarmIndex(1, 18))
        assertEquals(9, VolumeMix.alarmIndex(9, 18))
        assertEquals(18, VolumeMix.alarmIndex(40, 18))
        // a small range (7 steps): a fifth is 2
        assertEquals(2, VolumeMix.alarmIndex(0, 7))
        assertEquals(5, VolumeMix.alarmIndex(5, 7))
    }

    @Test fun probeAvoidsBothCurrentValues() {
        assertEquals(1, VolumeMix.probeIndex(notification = 5, music = 5, maxIndex = 18))
        assertEquals(3, VolumeMix.probeIndex(notification = 1, music = 2, maxIndex = 18))
        assertNull(VolumeMix.probeIndex(notification = 1, music = 2, maxIndex = 2))
    }
}
