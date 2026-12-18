package dev.uniflash

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class FirmwareTest {
    @Test fun corruptImageDigestIsRejectedForValidGpt() {
        // A small fixture can declare the actual target partition sizes without allocating the disk.
        val bytes = ByteArray(17408)
        val b = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        b.position(512)
        b.put("EFI PART".toByteArray())
        b.putInt(524, 92).putLong(536, 1).putLong(560, 30535646)
        b.putLong(584, 2).putInt(592, 128).putInt(596, 128)
        val lbas = listOf(8192L, 12288L, 16384L, 18432L, 247808L, 30533728L)
        listOf("uboot", "trust", "misc", "boot", "rootfs").forEachIndexed { i, name ->
            val off = 1024 + i * 128
            b.putLong(off, 1).putLong(off + 32, lbas[i]).putLong(off + 40, lbas[i + 1] - 1)
            b.position(off + 56)
            b.put(name.toByteArray(Charsets.UTF_16LE))
        }
        b.putInt(600, CRC32().apply { update(bytes, 1024, 16384) }.value.toInt())
        b.putInt(528, CRC32().apply { update(bytes, 512, 92) }.value.toInt())
        val file = File.createTempFile("uniflash", ".img")
        try {
            java.io.RandomAccessFile(file, "rw").use {
                it.write(bytes)
                it.setLength(128L * 1024 * 1024)
            }
            val error = assertThrows(IllegalStateException::class.java) {
                file.inputStream().channel.use {
                    Firmware.inspect("test.md5.${"0".repeat(32)}.img", it) { _, _ -> }
                }
            }
            assertTrue(error.message.orEmpty().contains("MD5 不符"))
        } finally {
            file.delete()
        }
    }

    @Test fun damagedGptIsRejected() {
        val bytes = ByteArray(17408)
        ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).apply {
            position(512)
            put("EFI PART".toByteArray())
            putInt(524, 92)
            putLong(536, 1)
            putLong(584, 2)
            putInt(592, 128)
            putInt(596, 128)
        }
        val error = assertThrows(IllegalStateException::class.java) { imageLayout(bytes, 8_000_000_000L) }
        assertTrue(error.message.orEmpty().contains("CRC"))
    }

    @Test fun unsupportedAndTruncatedFilesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { imageLayout(ByteArray(512), 512) }
        assertThrows(IllegalStateException::class.java) { imageLayout(ByteArray(17408), 17408) }
    }

    // Set the paths to local official archives to run multi-GB integration tests.
    private fun analyze(variable: String): String {
        val path = System.getenv(variable)
        assumeTrue("Set $variable to run this test", !path.isNullOrBlank())
        val file = File(checkNotNull(path))
        var previous = 0L
        val report = file.inputStream().channel.use { channel ->
            Firmware.inspect(file.name, channel) { done, size ->
                assertTrue(done in previous..size)
                previous = done
            }
        }
        assertTrue(previous > Int.MAX_VALUE)
        return report
    }

    @Test fun fastOfficialArchive() {
        val path = System.getenv("UNIFLASH_V5_ARCHIVE")
        assumeTrue(!path.isNullOrBlank())
        val (loader, result) = File(checkNotNull(path)).inputStream().channel.use {
            Firmware.prepareV5(it) { _, _ -> }
        }
        assertEquals(18434, loader.ddr.size)
        assertEquals(167938, loader.usbPlug.size)
        assertTrue(result.contains("7Z 快速校验通过"))
        assertTrue(result.contains("匹配 V0.5.0 分区基准"))
        assertTrue(result.contains("未重算"))
        assertTrue(result.contains("地址预览"))
        assertTrue(result.contains("174080 B · LBA 64–403"))
        assertTrue(result.contains("与 rkdeveloptool 参考结果一致"))
        assertTrue(result.contains("174838196 +7827619840"))
        assertTrue(result.contains("8001732608 B"))
    }

    @Test fun officialUpgrade() {
        val result = analyze("UNIFLASH_V5")
        if (System.getenv("UNIFLASH_V5")?.endsWith(".7z") == true && ParallelImage.workerCount() >= 2) {
            assertTrue(result, result.contains("477 块 · 7Z CRC32 通过"))
        }
        assertTrue(result.contains("官方 V0.5.0"))
        assertTrue(result.contains("rootfs  ·  LBA 1398784"))
        assertTrue(result.contains("overlayfs  ·  LBA 18176000"))
        assertTrue(result.contains("CRC32 8A7BBC93 通过"))
        assertTrue(result.contains("与 rkdeveloptool 参考结果一致"))
        assertTrue(result.contains("8001732608 B"))
    }

    @Test fun officialLegacy() {
        val result = analyze("UNIFLASH_V4")
        assertTrue(result.contains("GPT"))
        assertTrue(result.contains("rootfs  ·  LBA 247808"))
    }
}
