package dev.uniflash

import java.security.MessageDigest

class M10Loader private constructor(val ddr: ByteArray, val usbPlug: ByteArray) {
    companion object {
        fun fromV5(header: ByteArray): M10Loader {
            val bin = header.copyOfRange(102, 358836)
            val sha = MessageDigest.getInstance("SHA-256").digest(bin).joinToString("") { "%02x".format(it) }
            check(sha == "0950604d6dba59d918feaf4c1b49b964c39f4566385e844a82aa8c47b1005ddd") {
                "V0.5.0 MiniLoader 校验失败"
            }
            // BOOT entries 471/472; not the FlashData/FlashBoot used to generate IDB.
            return M10Loader(packet(bin, 330, 18432, 0xc616), packet(bin, 18762, 167936, 0xa56b))
        }

        private fun packet(bin: ByteArray, offset: Int, size: Int, expected: Int): ByteArray {
            val data = bin.copyOfRange(offset, offset + size + 2)
            var crc = 0xffff
            for (i in 0 until size) {
                crc = crc xor ((data[i].toInt() and 255) shl 8)
                repeat(8) {
                    val polynomial = if (crc and 0x8000 != 0) 0x1021 else 0
                    crc = ((crc shl 1) xor polynomial) and 0xffff
                }
            }
            check(crc == expected) { "Loader 数据校验失败" }
            data[size] = (crc shr 8).toByte()
            data[size + 1] = crc.toByte()
            return data
        }
    }
}
