package dev.uniflash

import org.junit.Assert.*
import org.junit.Test

class WriteMeterTest {
    @Test fun progressUpdatesBeforeOnePercentAndIncludesLastPartialSecond() {
        val meter = WriteMeter(8_000_000_000, 100)
        assertNull(meter.sample(500, 16384))
        val first = checkNotNull(meter.sample(1100, 2_000_000))
        assertEquals(2_000_000.0, first.bytesPerSecond, 0.001)
        assertEquals(3999L, first.remainingSeconds)
        val second = checkNotNull(meter.sample(2100, 4_000_000))
        assertEquals(3998L, second.remainingSeconds)
        assertEquals(0L, meter.sample(2500, first.total)?.remainingSeconds)
    }
}
