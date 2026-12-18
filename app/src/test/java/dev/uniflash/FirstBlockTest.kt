package dev.uniflash

import org.junit.Assert.*
import org.junit.Test

class FirstBlockTest {
    private val expected = ByteArray(FIRST_BLOCK_SIZE) { (it / 512).toByte() }

    @Test fun crossingRequestDistinguishesMaskingFromStoredCc() {
        val masked = probeReadLimit { start, count ->
            ByteArray(count * 512) { if (start + count > 65536) 0xcc.toByte() else 0 }
        }
        val stored = probeReadLimit { start, count ->
            ByteArray(count * 512) { if (start + it / 512 >= 65536) 0xcc.toByte() else 0 }
        }
        assertTrue(masked.report.contains("符合整次跨界"))
        assertTrue(stored.report.contains("两半分别与单读一致"))
        assertTrue(masked.blocked && stored.blocked)
        val byStart = probeReadLimit { start, n -> ByteArray(n * 512) { if (start >= 65536) 0xcc.toByte() else 0 } }
        assertTrue(byStart.report.contains("跨界后半 65536（与单读不同）"))
        assertTrue(byStart.blocked && byStart.knownLimit)
        assertFalse(masked.knownLimit || stored.knownLimit)
        assertTrue(probeReadLimit { _, n -> ByteArray(n * 512) { 0xcc.toByte() } }.blocked)
        assertFalse(probeReadLimit { _, n -> ByteArray(n * 512) }.blocked)
    }

    @Test fun sameBytesDifferentReadSizes() {
        val requests = mutableListOf<Pair<Long, Int>>()
        val result = diagnoseFirstBlock(expected, {}) { lba, dest, size ->
            requests.add(lba to size)
            val offset = ((lba - ROOT_LBA) * 512).toInt()
            if (offset in 0..expected.size - size) expected.copyInto(dest, 0, offset, offset + size)
        }
        assertEquals(listOf(1398784L,1398784L,1398792L,1398800L,1398808L,1398784L), requests.take(6).map { it.first })
        assertEquals(listOf(16384,4096,4096,4096,4096,16384), requests.take(6).map { it.second })
        assertTrue(result, result.contains("当前首块与目标一致"))
    }

    @Test fun repeatedCcMatchesObservedCrcAndIsFlagged() {
        val result = diagnoseFirstBlock(expected, {}) { _, dest, _ -> dest.fill(0xcc.toByte()) }
        assertTrue(result, result.contains("实读=564D56C2"))
        assertTrue(result, result.contains("CC=16384"))
        assertTrue(result, result.contains("三次均为全 CC"))
        assertTrue(result, result.contains("对照 LBA 247810 · 全 CC"))
        assertFalse(ByteArray(FIRST_BLOCK_SIZE) { if (it == 1) 0 else 0xcc.toByte() }.isCcFill())
    }

    @Test fun identifiesDelayedMismatchAndExactSector() {
        var delayed = false
        val result = diagnoseFirstBlock(expected, { delayed = true }) { lba, dest, size ->
            val offset = ((lba - ROOT_LBA) * 512).toInt()
            if (offset in 0..expected.size - size) expected.copyInto(dest, 0, offset, offset + size)
            if (delayed && dest.size > 1080) dest[1080] = 0
        }
        assertTrue(result, result.contains("读数不稳定"))
        assertTrue(result, result.contains("LBA 1398786 +56 B"))
    }

    @Test fun repeatedZeroDataIsNotSuccess() {
        val result = diagnoseFirstBlock(expected, {}) { _, dest, _ -> dest.fill(0) }
        assertTrue(result, result.contains("三次结果稳定，但与目标首块不同"))
        assertTrue(result, result.contains("00=16384"))
    }
}
