package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

// rkdeveloptool main.cpp: DEFAULT_RW_LBA = 128 sectors. Keep the control test at 16 KiB.
internal const val PARITY_BLOCK_SIZE = 128 * 512

// RockUSB rkusb_do_check_parity sums little-endian 32-bit words modulo 2^32.
internal fun writeParity(data: ByteArray, size: Int): Int {
    require(size in 512..data.size && size % 512 == 0)
    val words = ByteBuffer.wrap(data, 0, size).order(LITTLE_ENDIAN)
    var sum = 0x55aa
    while (words.hasRemaining()) sum += words.int
    return sum
}

internal fun parityCommand(tag: Int, lba: Long, size: Int, sum: Int): ByteArray {
    require(size in 512..PARITY_BLOCK_SIZE && size % 512 == 0 && lba >= READ_LIMIT)
    check(sum != 0) { "零校验和将关闭设备校验，禁止发送" }
    val command = transferCommand(tag, lba, size / 512, true)
    command[14] = 13 // CDB bytes 9..12 carry the checksum.
    ByteBuffer.wrap(command).order(LITTLE_ENDIAN).putInt(24, sum)
    return command
}
