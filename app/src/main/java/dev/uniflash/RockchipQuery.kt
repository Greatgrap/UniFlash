package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

internal fun ByteArray.hex() = joinToString(" ") { "%02X".format(it) }

internal fun verifyReadStatus(tag: Int, length: Int, received: Int, csw: ByteArray): String {
    check(csw.size == 13) { "CSW 长度异常：${csw.size}" }
    val status = ByteBuffer.wrap(csw).order(LITTLE_ENDIAN)
    check(status.int == 0x53425355 && status.int == tag) { "CSW 签名或标签不匹配：${csw.hex()}" }
    val residue = status.int
    val code = status.get().toInt() and 255
    val fields = "状态=$code · residue=0x%08X".format(residue)
    val quirk = received == length && residue == Integer.reverseBytes(length)
    check(code == 0 && (residue == 0 || quirk)) { "CSW 异常 · $fields · ${csw.hex()}" }
    return fields + if (quirk) " · 已收齐 $length B，按 M10 特例兼容" else ""
}

internal fun sectorCount(data: ByteArray): Long {
    val sectors = ByteBuffer.wrap(data).order(LITTLE_ENDIAN).int.toLong() and 0xffffffffL
    check(sectors != 0L && sectors != 0xffffffffL) { "扇区数异常" }
    return sectors
}

// UNIHIKER U-Boot f_rockusb.c:rkusb_do_read_capacity, bit 10.
internal fun advertisesParity(data: ByteArray) = data.size == 8 && data[1].toInt() and 4 != 0

// rkdeveloptool RKU_ReadFlashInfo requests 11 bytes but accepts up to a full USB packet.
enum class RockchipQuery(val opcode: Byte, val length: Int, val capacity: Int) {
    READ_CHIP_INFO(0x1b, 16, 16),
    READ_FLASH_INFO(0x1a, 11, 512),
    READ_CAPABILITY(0xaa.toByte(), 8, 8);

    fun command(tag: Int): ByteArray = ByteBuffer.allocate(31).order(LITTLE_ENDIAN)
        .putInt(0x43425355).putInt(tag).putInt(length)
        .put(0x80.toByte()).put(0).put(6).put(opcode).array()

    fun decode(tag: Int, data: ByteArray, csw: ByteArray): String {
        val trace = "DATA ${data.size} B: ${data.hex()}\nCSW ${csw.size} B: ${csw.hex()}"
        check(data.size in length..capacity && csw.size == 13) { "$name 响应长度异常\n$trace" }
        val fields = verifyReadStatus(tag, length, data.size, csw)
        val detail = when (this) {
            READ_CAPABILITY -> "\nLBAwrite Parity (bit 10)：${if (advertisesParity(data)) "已声明" else "未声明"}"
            READ_CHIP_INFO -> if (data.copyOfRange(0, 4).contentEquals(byteArrayOf(0x38, 0x30, 0x33, 0x33))) {
                "\n芯片标识：RK3308"
            } else "\n芯片标识：未识别"
            READ_FLASH_INFO -> {
                val sectors = sectorCount(data)
                "\n存储容量：$sectors 个 512 B 扇区（%.2f GiB）".format(sectors / 2097152.0)
            }
        }
        return "$name 成功 · $fields$detail\n$trace"
    }
}
