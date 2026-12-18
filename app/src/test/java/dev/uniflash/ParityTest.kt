package dev.uniflash

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.nio.ByteOrder.LITTLE_ENDIAN
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ParityTest {
    @Test fun capturedRejectionIsValidOnlyInNegativeControl() {
        val csw = byteArrayOf(0x55, 0x53, 0x42, 0x53, 0xed.toByte(), 0x18, 0xc3.toByte(), 0x8f.toByte(),
            0, 0, 0x40, 0, 2)
        val tag = 0x8fc318ed.toInt()
        assertEquals(2, decodeLbaStatus(csw, tag, negativeControl = true))
        assertThrows(IllegalStateException::class.java) { decodeLbaStatus(csw, tag) }
        assertThrows(IllegalStateException::class.java) { decodeLbaStatus(csw, tag xor 1, true) }
        for (index in listOf(0, 8, 9, 10, 11, 12)) {
            val invalid = csw.copyOf().apply { this[index] = this[index].inc() }
            assertThrows(IllegalStateException::class.java) { decodeLbaStatus(invalid, tag, true) }
        }
        csw[12] = 0
        assertThrows(IllegalStateException::class.java) { decodeLbaStatus(csw, tag, true) }
    }

    @Test fun capabilityAndPacket() {
        val cap = RockchipQuery.READ_CAPABILITY
        assertEquals("08 00 00 00 80 00 06 AA", cap.command(42).copyOfRange(8, 16).hex())
        assertTrue(advertisesParity(byteArrayOf(0, 4, 0, 0, 0, 0, 0, 0)))
        assertFalse(advertisesParity(byteArrayOf(4, 2, 0, 0, 0, 0, 0, 0)))
        val bytes = ByteArray(512)
        bytes[0] = 1
        bytes[7] = 1
        assertEquals(0x010055ab, writeParity(bytes, 512))
        val cmd = parityCommand(42, ROOT_LBA, 512, 0x010055ab)
        assertEquals("0D 15 00 00 15 58 00 00 00 01 AB 55 00 01", cmd.copyOfRange(14, 28).hex())
        assertThrows(IllegalStateException::class.java) { parityCommand(0, ROOT_LBA, 512, 0) }
        assertThrows(IllegalArgumentException::class.java) { parityCommand(0, 64, 512, 1) }
    }

    private val sectors = 30535680L

    @Test fun batchLengthAndParityCoverTheLastWord() {
        val data = ByteArray(65536)
        data[65535] = 1
        val sum = writeParity(data, data.size)
        assertEquals(0x010055aa, sum)
        val command = parityCommand(42, ROOT_LBA + 128, data.size, sum)
        assertEquals("00 00 01 00", command.copyOfRange(8, 12).hex())
        assertEquals("00 15 58 80 00 00 80 AA 55 00 01", command.copyOfRange(17, 28).hex())
        assertThrows(IllegalArgumentException::class.java) { parityCommand(42, ROOT_LBA, 65536 + 512, sum) }
    }

    private class FakeLoader(val support: Boolean, val rejection: Int) : Bulk {
        val gpt = GptPlan(30535680)
        var writes = 0
        var result = 0
        lateinit var cbw: ByteArray
        override fun send(bytes: ByteArray, length: Int) {
            if (length == 31) {
                cbw = bytes
                result = 0
                return
            }
            assertEquals(16384, length)
            assertEquals("0D 15 00 00 15 58 00 00 00 20", cbw.copyOfRange(14, 24).hex())
            checkRootPrefix(bytes)
            writes++
            if (cbw.copyOfRange(24, 28).hex() != "50 74 7E FF") result = rejection
        }
        override fun receive(bytes: ByteArray, length: Int): Int {
            bytes.fill(0)
            val buf = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
            if (length == 13) {
                val residue = if (result == 2) 0x00400000 else 0
                buf.putInt(0x53425355).put(cbw, 4, 4).putInt(residue).put(result.toByte())
                return 13
            }
            when (cbw[15].toInt() and 255) {
                0x1b -> buf.put("8033".toByteArray())
                0x1a -> { buf.putInt(30535680); return 11 }
                0xaa -> if (support) bytes[1] = 4
                0x14 -> {
                    val start = ByteBuffer.wrap(cbw).order(BIG_ENDIAN).getInt(17).toLong()
                    when {
                        start == 64L -> buf.putInt(0xfcdc8c3b.toInt())
                        start < 34 -> gpt.read(start, length / 512).copyInto(bytes)
                        start >= READ_LIMIT -> bytes.fill(0xcc.toByte())
                    }
                }
                else -> error("unknown opcode")
            }
            return length
        }
    }

    @Test fun officialPrefixControlRequiresAllThreeResponses() {
        val path = System.getenv("UNIFLASH_PREFIX")
        assumeTrue(!path.isNullOrBlank())
        val prefix = File(checkNotNull(path)).readBytes()
        for ((support, rejection) in listOf(false to 2, true to 0, true to 1, true to 2)) {
            val loader = FakeLoader(support, rejection)
            val disk = LoaderDisk(loader)
            if (support && rejection == 2) {
                disk.proveParity(prefix) {}
                assertEquals(3, loader.writes)
                disk.writeVerified(ROOT_LBA, prefix, prefix.size)
                assertEquals(4, loader.writes)
            } else {
                assertThrows(IllegalStateException::class.java) { disk.proveParity(prefix) {} }
                assertThrows(IllegalStateException::class.java) { disk.writeVerified(ROOT_LBA, prefix, prefix.size) }
                assertEquals(if (support) 2 else 0, loader.writes)
            }
        }
    }

    @Test fun hybridLayoutUsesOnlyLowReadsAndSplitsRecovery() {
        val header = System.getenv("UNIFLASH_HEADER")
        val prefix = System.getenv("UNIFLASH_PREFIX")
        assumeTrue(!header.isNullOrBlank() && !prefix.isNullOrBlank())
        val tmp = File.createTempFile("uniflash", ".img", File("build"))
        try {
            RandomAccessFile(tmp, "rw").use { file ->
                // Sparse layout fixture: actual package header and first block, remaining payloads blank.
                file.setLength(Firmware.IMAGE_SIZE)
                file.write(File(checkNotNull(header)).readBytes())
                file.seek(174838196)
                file.write(File(checkNotNull(prefix)).readBytes())
                val low = ByteArray(33554432)
                val disk = object : SectorDevice {
                    override fun write(lba: Long, buffer: ByteArray, length: Int) {
                        buffer.copyInto(low, lba.toInt() * 512, 0, length)
                    }
                    override fun read(lba: Long, buffer: ByteArray, length: Int) {
                        val off = lba.toInt() * 512
                        low.copyInto(buffer, 0, off, off + length)
                    }
                }
                var minHigh = sectors
                var end = 0L
                var rootNext = ROOT_LBA
                var rootWrites = 0
                val proof = installV5(file, disk, sectors, { lba, _, n ->
                    check(lba >= READ_LIMIT && n in 512..65536 && n % 512 == 0)
                    if (lba in ROOT_LBA..16687103L) {
                        assertEquals(rootNext, lba)
                        assertEquals(if (rootWrites < 4) 16384 else 65536, n)
                        rootNext += n / 512
                        rootWrites++
                    }
                    minHigh = minOf(minHigh, lba)
                    end = maxOf(end, lba + n / 512)
                }) { _, _ -> }
                assertEquals(READ_LIMIT, minHigh)
                assertEquals(sectors, end)
                assertEquals(16687104L, rootNext)
                assertEquals(119443, rootWrites)
                assertEquals(8001732608L + 4 * 4194304L + (340 + 34 + 33) * 512L,
                    proof.readBytes + proof.parityBytes)
            }
        } finally {
            tmp.delete()
        }
    }
}
