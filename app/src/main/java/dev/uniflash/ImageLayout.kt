package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32

internal fun ByteBuffer.u32(offset: Int) = getInt(offset).toLong() and 0xffffffffL
internal fun ByteBuffer.text(offset: Int, size: Int) =
    String(array(), offset, size, Charsets.US_ASCII).substringBefore('\u0000')

internal data class Partition(val name: String, val start: Long, val sectors: Long?)

// Extracted from the official image pinned by Firmware.V5. Available without reimporting 8 GB.
internal val v5Layout = listOf(
    Partition("uboot", 8192, 4096), Partition("trust", 12288, 4096),
    Partition("misc", 16384, 2048), Partition("recovery", 18432, 102400),
    Partition("swap", 120832, 1048576), Partition("boot", 1169408, 229376),
    Partition("rootfs", 1398784, 16777216), Partition("overlayfs", 18176000, null)
)

fun imageLayout(header: ByteArray, size: Long): String {
    require(header.size >= 17408) { "镜像头不完整" }
    val b = ByteBuffer.wrap(header).order(LITTLE_ENDIAN)
    val upgrade = b.text(0, 4) == "RKFW"
    val parts = when {
        upgrade -> b.rockchip(size)
        b.text(512, 8) == "EFI PART" -> b.gpt(size)
        else -> error("不是支持的 M10 GPT 或 RKFW 镜像")
    }
    val names = if (upgrade) listOf("uboot", "trust", "misc", "recovery", "swap", "boot", "rootfs", "overlayfs")
        else listOf("uboot", "trust", "misc", "boot", "rootfs")
    check(parts.map { it.name } == names) { "与已知 M10 分区顺序不符" }
    var end = 8192L
    for (p in parts) {
        check(p.start == end && (p.sectors ?: 1) > 0) { "${p.name} 分区位置或长度异常" }
        end += p.sectors ?: 0
        check(end <= 33554432L) { "超出 16 GiB 布局" }
    }
    val type = if (upgrade) "RKFW / RKAF · RK3308 升级包" +
        if (parts == v5Layout) " · 匹配 V0.5.0 分区基准" else " · 不同于 V0.5.0 分区基准"
        else "GPT · 旧版裸盘布局"
    return "$type\n" + parts.joinToString("\n") { p ->
        val length = p.sectors?.let { "%.1f MiB".format(it / 2048.0) } ?: "自动扩展"
        "${p.name}  ·  LBA ${p.start}  ·  $length"
    }
}

private fun ByteBuffer.gpt(size: Long): List<Partition> {
    check(size % 512 == 0L && u32(524) == 92L && getLong(536) == 1L &&
        getLong(584) == 2L && u32(592) == 128L && u32(596) == 128L) { "GPT 头参数异常" }
    val header = array().copyOfRange(512, 604)
    header.fill(0, 16, 20)
    check(CRC32().apply { update(header) }.value == u32(528) &&
        CRC32().apply { update(array(), 1024, 16384) }.value == u32(600)) { "GPT 分区表 CRC 错误" }
    return (0 until 128).mapNotNull {
        val offset = 1024 + it * 128
        if (getLong(offset) == 0L && getLong(offset + 8) == 0L) return@mapNotNull null
        val name = String(array(), offset + 56, 72, Charsets.UTF_16LE).substringBefore('\u0000')
        val start = getLong(offset + 32)
        val last = getLong(offset + 40)
        // The factory image can omit the unused tail of the expanded rootfs.
        check(start in 34 until size / 512 && last in start..getLong(560)) { "GPT 分区越界" }
        Partition(name, start, last - start + 1)
    }
}

internal fun ByteBuffer.rockchip(size: Long): List<Partition> {
    val af = getInt(33)
    val high = if (text(55, 2) == "HI") u32(57) else 0L
    val length = u32(37) + (high shl 32)
    check(text(21, 4) == "8033" && af in 102..capacity() - 2048 &&
        u32(25) + u32(29) == af.toLong() && text(af, 4) == "RKAF" &&
        text(af + 8, 32) == "RK3308") { "未找到 RK3308 的 RKAF 包头" }
    check(high <= 4 && size == af + length + 32 && u32(af + 4) + 4 == u32(37)) {
        "RKFW 长度不符，镜像可能截断"
    }
    val count = getInt(af + 136)
    check(count in 1..16) { "RKAF 条目数异常" }
    val entries = (0 until count).associate { i ->
        val p = af + 140 + i * 112
        text(p, 32) to p
    }
    check(entries.size == count && entries.keys.containsAll(listOf("bootloader", "parameter", "boot", "rootfs"))) {
        "缺少必要的 RKAF 条目"
    }
    val param = af + u32(entries.getValue("parameter") + 96)
    check(param in 0..capacity() - 8L && text(param.toInt(), 4) == "PARM") { "分区参数头异常" }
    val len = getInt(param.toInt() + 4)
    check(len in 1..65536 && param + 8 + len <= capacity()) { "分区参数长度异常" }
    val parameters = text(param.toInt() + 8, len)
    check(parameters.lineSequence().any { it.trim() == "uuid:rootfs=$ROOT_PARTUUID" }) {
        "rootfs PARTUUID 不符合 V0.5.0 基准"
    }
    val line = parameters.lineSequence().firstOrNull { it.startsWith("CMDLINE:mtdparts=") }
        ?: error("找不到 mtdparts")
    val pattern = Regex("""(0x[\da-fA-F]+|-)@0x([\da-fA-F]+)\((\w+)(:grow)?\)""")
    return line.substringAfterLast("nand:").trim().split(',').map { token ->
        val match = pattern.matchEntire(token) ?: error("无法解析分区参数")
        val (lengthText, start, name) = match.destructured
        val sectors = lengthText.takeUnless { it == "-" }?.drop(2)?.toLong(16)
        check((name == "overlayfs") == (sectors == null)) { "扩展分区异常" }
        val lba = start.toLong(16)
        if (name != "swap" && name != "overlayfs") {
            val p = entries[name] ?: error("缺少 $name 镜像")
            check(u32(p + 100) == lba && u32(p + 92) == sectors &&
                u32(p + 96) + u32(p + 104) * 2048 <= length) { "$name 条目与分区不符" }
        }
        Partition(name, lba, sectors)
    }
}
