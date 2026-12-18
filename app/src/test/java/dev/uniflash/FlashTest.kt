package dev.uniflash

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class FlashTest {
    private val sectors = 30535680L

    @Test fun writeTransportChecksStatusAndDirection() {
        var cbw = ByteArray(0)
        var bad = false
        val disk = LoaderDisk(object : Bulk {
            override fun send(bytes: ByteArray, length: Int) {
                if (length == 31) cbw = bytes
                else {
                    assertEquals(16384, length)
                    assertEquals("00 40 00 00 00 00 0A 15 00 00 15 58 00 00 00 20", cbw.copyOfRange(8, 24).hex())
                }
            }
            override fun receive(bytes: ByteArray, length: Int): Int {
                assertEquals(13, length)
                ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).putInt(0x53425355)
                    .put(cbw, 4, 4).putInt(0).put(if (bad) 1.toByte() else 0.toByte())
                return 13
            }
        })
        disk.write(1398784, ByteArray(16384), 16384)
        bad = true
        assertThrows(IllegalStateException::class.java) { disk.write(1398784, ByteArray(16384), 16384) }
    }

    @Test fun wrongArchiveRejectedBeforeStaging() {
        val temp = File.createTempFile("flash", ".7z")
        try {
            RandomAccessFile(temp, "rw").use {
                assertThrows(IllegalStateException::class.java) { Firmware.stageV5(it.channel, it) { _, _ -> } }
            }
        } finally {
            temp.delete()
        }
    }

    // Opt-in integration. No block devices, USB or user-supplied output paths.
    @Test fun officialArchiveToEmulatedEmmc() {
        val path = System.getenv("UNIFLASH_INSTALL_TEST")
        assumeTrue(!path.isNullOrBlank())
        val dir = File("build").apply { mkdirs() }
        val stage = File.createTempFile("stage-", ".img", dir)
        val target = File.createTempFile("emmc-", ".img", dir)
        try {
            RandomAccessFile(stage, "rw").use { image ->
                File(checkNotNull(path)).inputStream().channel.use { ch ->
                    Firmware.stageV5(ch, image) { _, _ -> }
                }
                RandomAccessFile(target, "rw").use { media ->
                    media.setLength(sectors * 512)
                    var fail = true
                    var writes = 0
                    val disk = object : SectorDevice {
                        override fun write(lba: Long, buffer: ByteArray, length: Int) {
                            assertTrue(lba >= 0 && lba * 512 + length <= media.length())
                            media.seek(lba * 512)
                            media.write(buffer, 0, length)
                            writes++
                        }
                        override fun read(lba: Long, buffer: ByteArray, length: Int) {
                            media.seek(lba * 512)
                            media.readFully(buffer, 0, length)
                            if (fail) buffer[0] = buffer[0].inc()
                        }
                    }
                    val failure = assertThrows(IllegalStateException::class.java) {
                        installV5(image, disk, sectors) { _, _ -> }
                    }
                    assertTrue(failure.message.orEmpty().contains("回读内容不一致"))
                    assertEquals(1, writes)
                    fail = false
                    installV5(image, disk, sectors) { _, _ -> }
                    val read = { lba: Long, count: Int ->
                        ByteArray(count * 512).also { disk.read(lba, it, it.size) }
                    }
                    checkTestBoard(sectors, read)
                    assertTrue(probeGpt(sectors, read).contains("两份 GPT 一致"))
                    assertTrue(inspectBoot(read).contains("与参考 IDB 相同"))
                    val buffer = ByteArray(1024 * 1024)
                    val crc = CRC32()
                    media.seek(1398784L * 512)
                    var left = 7827619840L
                    while (left > 0) {
                        val n = minOf(buffer.size.toLong(), left).toInt()
                        media.readFully(buffer, 0, n)
                        crc.update(buffer, 0, n)
                        left -= n
                    }
                    assertEquals(0x8a7bbc93L, crc.value)
                }
            }
        } finally {
            stage.delete()
            target.delete()
        }
    }
}
