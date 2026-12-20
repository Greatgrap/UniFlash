package dev.uniflash

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbConnectionTest {
    private val connection = UsbConnection()

    @Test fun denialDoesNotLoopAndManualRetryStillWorks() {
        assertTrue(connection.start(1002, granted = false, manual = false))
        repeat(4) {
            connection.sync(setOf(1002))
            assertFalse(connection.start(1002, granted = false, manual = false))
        }
        assertTrue(connection.start(1002, granted = false, manual = true))
        assertTrue(connection.start(1002, granted = true, manual = false))
        assertFalse(connection.start(1002, granted = true, manual = false))
    }

    @Test fun reEnumerationAndReusedIdsGetFreshAuthorization() {
        for (id in listOf(1002, 1003, 1002)) {
            connection.sync(setOf(id))
            assertTrue(connection.start(id, granted = false, manual = false))
            assertTrue(connection.start(id, granted = true, manual = false))
        }
        connection.sync(emptySet())
        assertTrue(connection.start(1002, granted = true, manual = false))
    }

    @Test fun normalNetworkAndOtherRockchipDevicesAreNotAutomaticTargets() {
        assertTrue(isM10UsbId(0x2207, 0x330e))
        assertFalse(isM10UsbId(0x0525, 0xa4a2))
        assertFalse(isM10UsbId(0x2207, 0x330c))
    }
}
