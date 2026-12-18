package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32

internal data class Payload(val name: String, val offset: Long, val length: Long, val lba: Long) {
    val end get() = offset + length
    val sectors get() = length / 512
}

// RKAF offsets are relative to the inner package, not LBA offsets on the device.
internal fun payloadPlan(header: ByteArray, size: Long): List<Payload> {
    val b = ByteBuffer.wrap(header).order(LITTLE_ENDIAN)
    check(b.rockchip(size) == v5Layout) { "模拟仅支持 V0.5.0 布局" }
    val af = b.getInt(33)
    val targets = v5Layout.filterNot { it.name in setOf("swap", "overlayfs") }
    val names = listOf("package-file", "parameter", "bootloader") + targets.map { it.name }
    check(b.getInt(af + 136) == names.size) { "RKAF 条目数量不符" }
    val plan = mutableListOf<Payload>()
    var next = af + 2048L
    for ((index, name) in names.withIndex()) {
        val p = af + 140 + index * 112
        check(b.text(p, 32) == name) { "RKAF 条目顺序不符：$name" }
        val offset = af + b.u32(p + 96)
        val high = if (b.get(p + 87) == 'H'.code.toByte()) b.u32(p + 88) else 0L
        check(high <= 1) { "$name 长度高位异常" }
        val length = b.u32(p + 108) + (high shl 32)
        val blocks = b.u32(p + 104)
        check(offset == next && length > 0 && (length + 2047) / 2048 == blocks) { "$name 源区间异常" }
        next += blocks * 2048
        check(next <= size - 36) { "$name 超出镜像范围" }
        val target = targets.find { it.name == name } ?: continue
        check(length % 512 == 0L && length / 512 <= target.sectors!! && b.u32(p + 100) == target.start) {
            "$name 超出目标分区或未按扇区对齐"
        }
        plan.add(Payload(name, offset, length, target.start))
    }
    check(next == size - 36) { "RKAF 尾部不匹配" }
    return plan
}

// Consume a sequential image stream without exposing any USB or disk writer.
internal class Simulation(private val plan: List<Payload>) {
    // Independent 7z + zlib pass over the image identified by Firmware.V5.
    private val expected = mapOf(
        "uboot" to 0x3b635e4cL, "trust" to 0xea086af1L, "misc" to 0x16d13407L,
        "recovery" to 0x385f57bfL, "boot" to 0xe471f0fbL, "rootfs" to 0x8a7bbc93L
    )
    private val checksums = plan.map { CRC32() }
    private val consumed = LongArray(plan.size)

    fun accept(position: Long, bytes: ByteArray, count: Int) {
        for ((i, part) in plan.withIndex()) {
            val start = maxOf(position, part.offset)
            val end = minOf(position + count, part.end)
            if (start >= end) continue
            check(start == part.offset + consumed[i]) { "${part.name} 数据重复或缺失" }
            checksums[i].update(bytes, (start - position).toInt(), (end - start).toInt())
            consumed[i] += end - start
        }
    }

    fun report(full: Boolean): String = buildString {
        appendLine(if (full) "离线模拟 · 完整数据流" else "离线模拟 · 地址预览（未遍历载荷）")
        for ((i, part) in plan.withIndex()) {
            appendLine("${part.name} · IMG 字节 ${part.offset} +${part.length}")
            append("LBA ${part.lba}–${part.lba + part.sectors - 1}")
            if (full) {
                check(consumed[i] == part.length) { "${part.name} 载荷不完整" }
                check(checksums[i].value == expected[part.name]) { "${part.name} 载荷 CRC32 不符" }
                append(" · CRC32 %08X 通过".format(checksums[i].value))
            }
            appendLine()
        }
        appendLine("合计 ${plan.size} 段 · ${plan.sumOf { it.length }} B")
        append("仅模拟分区载荷，不含 GPT、引导区或空分区初始化。未写入设备。")
    }
}
