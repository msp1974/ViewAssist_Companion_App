package com.msp1974.vacompanion.btproxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleScannerTest {
    private val uuid = ByteArray(16) { (it + 1).toByte() }
    private val beacon = byteArrayOf(0x1A, 0xFF.toByte(), 0x4C, 0x00, 0x02, 0x15) + uuid + byteArrayOf(0, 100, 0x9C.toByte(), 0x44, 0xC5.toByte())

    @Test
    fun finds_an_ibeacon() {
        assertTrue(BleScanner.isIBeacon(beacon))
    }

    @Test
    fun finds_an_ibeacon_after_flags() {
        assertTrue(BleScanner.isIBeacon(byteArrayOf(0x02, 0x01, 0x06) + beacon))
    }

    @Test
    fun ignores_other_apple_data_and_other_makers() {
        // Apple, but type 0x10 (Nearby Info).
        assertFalse(BleScanner.isIBeacon(byteArrayOf(0x05, 0xFF.toByte(), 0x4C, 0x00, 0x10, 0x05)))
        // Same bytes from another manufacturer.
        assertFalse(BleScanner.isIBeacon(byteArrayOf(0x1A, 0xFF.toByte(), 0x8F.toByte(), 0x03, 0x02, 0x15) + uuid))
        assertFalse(BleScanner.isIBeacon(ByteArray(0)))
    }

    @Test
    fun a_truncated_structure_is_not_a_beacon() {
        assertFalse(BleScanner.isIBeacon(byteArrayOf(0x1A, 0xFF.toByte(), 0x4C, 0x00, 0x02)))
    }
}
