package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest

// Reference: rkdeveloptool MakeIDBlockData on the official V0.5.0 MiniLoaderAll.bin.
private const val REFERENCE_IDB = "6a60be06432710f4b0569dd0d5778b4f63b19ba031c43b7f14a54d1077ba58c1"
private const val FIRST_LBA = 64L
private const val IDB_SECTORS = 340
private const val MAGIC = 0xfcdc8c3bL
private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)
    .joinToString("") { "%02x".format(it) }

// Rockchip's non-reflected CRC variants start at zero, unlike GPT CRC32.
private fun crc(bytes: ByteArray, start: Int, end: Int, bits: Int): Int {
    val poly = if (bits == 16) 0x1021 else 0x04c10db7
    var value = 0
    for (i in start until end) {
        value = value xor ((bytes[i].toInt() and 255) shl (bits - 8))
        repeat(8) {
            value = (value shl 1) xor if (value and (1 shl (bits - 1)) != 0) poly else 0
        }
    }
    return value
}

// The IDB format restarts the same RC4 mask for each encoded 512-byte header sector.
private val mask by lazy {
    val key = intArrayOf(124, 78, 3, 4, 85, 5, 9, 7, 45, 44, 123, 56, 23, 13, 23, 17)
    val s = IntArray(256) { it }
    var j = 0
    fun swap(i: Int) {
        val temp = s[i]
        s[i] = s[j]
        s[j] = temp
    }
    for (i in s.indices) {
        j = (j + s[i] + key[i % 16]) and 255
        swap(i)
    }
    j = 0
    ByteArray(512) {
        val i = (it + 1) and 255
        j = (j + s[i]) and 255
        swap(i)
        s[(s[i] + s[j]) and 255].toByte()
    }
}

private fun maskSector(bytes: ByteArray, sector: Int) {
    for (i in mask.indices) {
        val p = sector * 512 + i
        bytes[p] = (bytes[p].toInt() xor mask[i].toInt()).toByte()
    }
}

internal fun buildV5Idb(header: ByteArray): ByteArray {
    val fw = ByteBuffer.wrap(header).order(LITTLE_ENDIAN)
    val start = fw.getInt(25)
    val end = start + fw.getInt(29)
    check(start == 102 && end == 358836 && end == fw.getInt(33)) { "MiniLoader 位置异常" }
    val loader = header.copyOfRange(start, end)
    val b = ByteBuffer.wrap(loader).order(LITTLE_ENDIAN)
    check(b.text(0, 4) == "BOOT" && b.text(21, 4) == "8033" &&
        b.get(37).toInt() == 2 && b.get(44).toInt() == 0 &&
        b.getInt(loader.size - 4) == crc(loader, 0, loader.size - 4, 32)) { "MiniLoader 类型或 CRC 不符" }
    val entry = end + 140 + 2 * 112
    val duplicate = end + fw.getInt(entry + 96)
    check(fw.text(entry, 32) == "bootloader" && fw.getInt(entry + 108) == loader.size &&
        loader.contentEquals(header.copyOfRange(duplicate, duplicate + loader.size))) { "内外层 Loader 不一致" }
    fun part(index: Int, expected: String): ByteArray {
        val p = b.getInt(38) + index * (b.get(42).toInt() and 255)
        val name = String(loader, p + 5, 40, Charsets.UTF_16LE).substringBefore('\u0000')
        val offset = b.getInt(p + 45)
        val length = b.getInt(p + 49)
        check(name == expected && length > 0 && length % 2048 == 0 &&
            offset in 0..loader.size - 4 - length) { "$expected 范围异常" }
        return loader.copyOfRange(offset, offset + length)
    }
    val ddr = part(0, "FlashData")
    val boot = part(1, "FlashBoot")
    val out = ByteBuffer.allocate(2048 + ddr.size + boot.size).order(LITTLE_ENDIAN)
    val bytes = out.array()
    check(bytes.size == IDB_SECTORS * 512 && FIRST_LBA + IDB_SECTORS <= v5Layout.first().start)
    out.putInt(0, 0x0ff0aa55).putShort(12, 4).putShort(14, 4)
    out.putShort(506, (ddr.size / 512).toShort()).putShort(508, (IDB_SECTORS - 4).toShort())
    out.putShort(512, 12).putShort(514, -1).putInt(522, 0x38324b52)
    out.position(2048)
    out.put(ddr).put(boot)
    out.position(1024 + 491)
    out.put("VC\u0000".toByteArray())
    out.putShort(crc(bytes, 0, 512, 16).toShort()).putShort(crc(bytes, 512, 1024, 16).toShort())
    out.putInt(crc(bytes, 2048, bytes.size, 32))
    out.position(1024 + 506)
    out.put("CRC\u0000".toByteArray()).putShort(crc(bytes, 1536, 2048, 16).toShort())
    for (sector in listOf(0, 2, 3)) maskSector(bytes, sector)
    check(out.u32(0) == MAGIC && bytes.sha256() == REFERENCE_IDB) { "IDB 与官方工具参考结果不符" }
    return bytes
}

internal fun bootPreview(header: ByteArray): String {
    val bytes = buildV5Idb(header)
    return "V0.5.0 IDB 内存组装 · ${bytes.size} B · LBA 64–403\n" +
        "与 rkdeveloptool 参考结果一致 · SHA-256 $REFERENCE_IDB"
}

internal fun inspectBoot(read: (Long, Int) -> ByteArray): String {
    val data = read(FIRST_LBA, 1)
    check(data.size == 512)
    val b = ByteBuffer.wrap(data).order(LITTLE_ENDIAN)
    if (b.u32(0) != MAGIC) return "LBA 64 未匹配传统 IDB 标识，跳过内容对比"
    maskSector(data, 0)
    val offset = b.getShort(12).toInt() and 0xffff
    val ddr = b.getShort(506).toInt() and 0xffff
    val total = b.getShort(508).toInt() and 0xffff
    val description = "板上 IDB · LBA 64 · DDR $ddr 扇区 · 引导载荷 $total 扇区"
    if (offset != 4 || ddr != 36 || total != IDB_SECTORS - 4) return "$description · 规格与 V0.5.0 不同"
    maskSector(data, 0)
    val image = ByteArray(IDB_SECTORS * 512)
    data.copyInto(image)
    for (i in 1 until IDB_SECTORS step 32) {
        val count = minOf(32, IDB_SECTORS - i)
        val chunk = read(FIRST_LBA + i, count)
        check(chunk.size == count * 512)
        chunk.copyInto(image, i * 512)
    }
    return "$description · 与参考 IDB " + if (image.sha256() == REFERENCE_IDB) "相同" else "不同"
}
