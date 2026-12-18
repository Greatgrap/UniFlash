package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class GptProbeTest {
    private val sectors = 30535680L

    @Test fun maskedBackupIsNotReportedAsMissing() {
        val report = probeGpt(sectors) { start, count ->
            if (start + count > 65536) ByteArray(count * 512) { 0xcc.toByte() } else disk(start, count)
        }
        assertTrue(report.contains("无法判断 GPT 是否存在"))
        assertFalse(report.contains("无 GPT 签名"))
    }

    @Test fun generatedTablesRoundTripWithoutMutatingHeaders() {
        for (capacity in listOf(sectors, 31260672L)) {
            val plan = GptPlan(capacity)
            val copies = mapOf(
                1L to plan.read(1, 1), 2L to plan.read(2, 32),
                capacity - 33 to plan.read(capacity - 33, 32),
                capacity - 1 to plan.read(capacity - 1, 1)
            )
            repeat(2) {
                val result = probeGpt(capacity) { start, _ -> copies.getValue(start) }
                assertTrue(result, result.contains("两份 GPT 一致"))
                assertTrue(result, result.contains("布局：匹配"))
            }
            assertTrue(rehearseGpt(capacity).contains("18176000–${capacity - 34}"))
            assertEquals("57 54 97 2A 08 74 DA 4F BD 37 22 B8 D2 DF 5B 6F",
                copies.getValue(2L).copyOfRange(784, 800).hex())
            assertEquals("55 AA", plan.primary.copyOfRange(510, 512).hex())
        }
        assertThrows(IllegalArgumentException::class.java) { GptPlan(18176033) }
    }

    @Test fun unknownBootSignatureStopsAtFirstSector() {
        val result = inspectBoot { start, count ->
            assertEquals(64L, start)
            assertEquals(1, count)
            ByteArray(512)
        }
        assertTrue(result.contains("未匹配"))
    }
    private val entries = ByteArray(16384).also { bytes ->
        val buf = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        v5Layout.forEachIndexed { i, p ->
            val pos = i * 128
            buf.putLong(pos, 1).putLong(pos + 32, p.start)
            buf.putLong(pos + 40, p.sectors?.let { p.start + it - 1 } ?: (sectors - 34))
            buf.position(pos + 56)
            buf.put(p.name.toByteArray(Charsets.UTF_16LE))
        }
    }

    private fun disk(lba: Long, count: Int): ByteArray {
        if (count == 32) {
            require(lba == 2L || lba == sectors - 33)
            return entries.copyOf()
        }
        require(count == 1 && (lba == 1L || lba == sectors - 1))
        val buf = ByteBuffer.allocate(512).order(LITTLE_ENDIAN)
        buf.put("EFI PART".toByteArray()).putInt(0x10000).putInt(92)
        buf.putLong(24, lba).putLong(32, sectors - lba)
        buf.putLong(40, 34).putLong(48, sectors - 34)
        buf.putLong(72, if (lba == 1L) 2 else sectors - 33)
        buf.putInt(80, 128).putInt(84, 128)
        buf.putInt(88, CRC32().apply { update(entries) }.value.toInt())
        buf.putInt(16, CRC32().apply { update(buf.array(), 0, 92) }.value.toInt())
        return buf.array()
    }

    @Test fun readCommandUsesBigEndianAddress() {
        val data = readLbaCommand(0x01020304, 0x01d1efdf, 32)
        assertEquals("55 53 42 43 04 03 02 01 00 40 00 00 80 00 0A 14 00 01 D1 EF DF 00 00 20 00 00 00 00 00 00 00", data.hex())
        assertThrows(IllegalArgumentException::class.java) { readLbaCommand(0, 1, 33) }
    }

    @Test fun comparesPrimaryAndBackup() {
        val result = probeGpt(sectors, ::disk)
        assertTrue(result, result.contains("两份 GPT 一致"))
        assertTrue(result, result.contains("布局：匹配"))
        entries[56] = 'X'.code.toByte()
        assertTrue(probeGpt(sectors, ::disk).contains("布局：有差异"))
    }

    @Test fun damagedCopiesNeverPass() {
        for (bad in listOf(1L, 2L, sectors - 33, sectors - 1)) {
            val result = probeGpt(sectors) { lba, count ->
                disk(lba, count).also { if (lba == bad) it[22] = 1 }
            }
            assertTrue(result, result.contains("CRC 错误"))
            assertFalse(result, result.contains("布局：匹配"))
        }
    }

    @Test fun legacyBoardWithMissingBackup() {
        val b = ByteBuffer.wrap(entries).order(LITTLE_ENDIAN)
        entries.fill(0, 3 * 128)
        for ((index, p) in listOf(Partition("boot", 18432, 229376), Partition("rootfs", 247808, 30287839)).withIndex()) {
            val off = (index + 3) * 128
            b.putLong(off, 1).putLong(off + 32, p.start).putLong(off + 40, p.start + p.sectors!! - 1)
            b.position(off + 56)
            b.put(p.name.toByteArray(Charsets.UTF_16LE))
        }
        val result = probeGpt(sectors) { lba, count ->
            if (lba == sectors - 1) ByteArray(512) else disk(lba, count)
        }
        assertTrue(result, result.contains("主表有效"))
        assertTrue(result, result.contains("旧版五分区"))
        assertTrue(result, result.contains("缺少：recovery, swap, overlayfs"))
        assertTrue(result, result.contains("布局：有差异"))
    }
}
