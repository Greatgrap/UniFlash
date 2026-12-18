package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32

// rkdeveloptool RKU_ReadLBA: little-endian CBW, big-endian address and sector count.
internal fun readLbaCommand(tag: Int, start: Long, count: Int): ByteArray {
    require(count in 1..32)
    return transferCommand(tag, start, count, false)
}

internal fun transferCommand(tag: Int, start: Long, count: Int, write: Boolean): ByteArray {
    require(start in 0..0xffffffffL && count in 1..256 && start + count <= 0x100000000L)
    return ByteBuffer.allocate(31).order(LITTLE_ENDIAN)
        .putInt(0x43425355).putInt(tag).putInt(count * 512)
        .put(if (write) 0.toByte() else 0x80.toByte()).put(0).put(10).put(if (write) 0x15.toByte() else 0x14.toByte()).put(0)
        .order(BIG_ENDIAN).putInt(start.toInt()).put(0).putShort(count.toShort()).array()
}

internal fun checkTestBoard(sectors: Long, read: (Long, Int) -> ByteArray) {
    check(sectors == 30535680L) { "仅支持实测容量 30535680 扇区" }
    val parts = readCopy(1, sectors, read).parts
    val legacy = v5Layout.take(3) + listOf(
        Partition("boot", 18432, 229376), Partition("rootfs", 247808, 30287839)
    )
    val upgraded = v5Layout.map { it.copy(sectors = it.sectors ?: (sectors - 33 - it.start)) }
    check(parts == legacy || parts == upgraded) { "主 GPT 与已验证的 M10 布局不符" }
    val idb = read(64, 1)
    check(ByteBuffer.wrap(idb).order(LITTLE_ENDIAN).u32(0) == 0xfcdc8c3bL) { "板上 IDB 标识不匹配" }
}

private data class GptCopy(
    val self: Long, val other: Long, val first: Long, val last: Long,
    val guid: List<Byte>, val entries: ByteArray, val parts: List<Partition>
)

private fun readCopy(lba: Long, sectors: Long, read: (Long, Int) -> ByteArray): GptCopy {
    val bytes = read(lba, 1)
    check(!bytes.isCcFill()) { "LBA $lba 全 CC，无法判断 GPT 是否存在" }
    check(bytes.size == 512 && String(bytes, 0, 8, Charsets.US_ASCII) == "EFI PART") {
        "LBA $lba 无 GPT 签名"
    }
    val b = ByteBuffer.wrap(bytes.copyOf()).order(LITTLE_ENDIAN)
    val headerSize = b.getInt(12)
    check(headerSize in 92..512 && b.getInt(8) == 0x10000) { "GPT 版本或头长度异常" }
    val stored = b.getInt(16)
    b.putInt(16, 0)
    check(CRC32().apply { update(b.array(), 0, headerSize) }.value.toInt() == stored) { "GPT 头 CRC 错误" }
    val other = b.getLong(32)
    val first = b.getLong(40)
    val last = b.getLong(48)
    val table = b.getLong(72)
    val count = b.getInt(80)
    check(count in 1..128 && b.getInt(84) == 128) { "不支持的 GPT 条目规格" }
    val blocks = (count + 3) / 4
    val backup = if (lba == 1L) other else lba
    check(b.getLong(24) == lba && backup in 2 until sectors && (lba == 1L || other == 1L) &&
        first >= 2 + blocks && last in first until backup - blocks &&
        table == (if (lba == 1L) 2L else lba - blocks)) { "GPT 地址或可用范围异常" }
    val raw = read(table, blocks)
    check(!raw.isCcFill()) { "GPT 条目区域全 CC，无法验证" }
    check(raw.size == blocks * 512) { "GPT 条目读取不完整" }
    val entries = raw.copyOf(count * 128)
    check(CRC32().apply { update(entries) }.value.toInt() == b.getInt(88)) { "GPT 条目 CRC 错误" }
    val e = ByteBuffer.wrap(entries).order(LITTLE_ENDIAN)
    val parts = (0 until count).mapNotNull { i ->
        val p = i * 128
        if (e.getLong(p) == 0L && e.getLong(p + 8) == 0L) return@mapNotNull null
        val start = e.getLong(p + 32)
        val end = e.getLong(p + 40)
        check(start in first..last && end in start..last) { "分区 ${i + 1} 越界" }
        val name = String(entries, p + 56, 72, Charsets.UTF_16LE).substringBefore('\u0000')
        Partition(name, start, end - start + 1)
    }
    check(parts.isNotEmpty() && parts.sortedBy { it.start }.zipWithNext().all { (a, next) ->
        a.start + checkNotNull(a.sectors) <= next.start
    }) { "GPT 为空或存在分区重叠" }
    return GptCopy(lba, other, first, last, bytes.slice(56..71), entries, parts)
}

internal fun rehearseGpt(sectors: Long, plan: GptPlan = GptPlan(sectors)): String {
    val primary = readCopy(1, sectors, plan::read)
    val backup = readCopy(sectors - 1, sectors, plan::read)
    val expected = v5Layout.map { it.copy(sectors = it.sectors ?: (plan.lastUsable - it.start + 1)) }
    check(primary.other == backup.self && backup.other == primary.self &&
        primary.guid == backup.guid && primary.entries.contentEquals(backup.entries) &&
        primary.parts == expected && backup.parts == expected) { "模拟 GPT 回读不一致" }
    return "V0.5.0 内存演练 · 未写入设备\n" +
        "保护 MBR + 主 GPT：LBA 0–33 · 备份：${sectors - 33}–${sectors - 1}\n" +
        "主备 CRC 与 8 个分区回读通过 · rootfs PARTUUID $ROOT_PARTUUID\n" +
        "overlayfs：${expected.last().start}–${plan.lastUsable}（${expected.last().sectors} 扇区）"
}

internal fun probeGpt(sectors: Long, read: (Long, Int) -> ByteArray): String {
    require(sectors in 68..0xffffffffL)
    val primary = runCatching { readCopy(1, sectors, read) }
    val a = primary.getOrNull()
    val backup = runCatching { readCopy(a?.other ?: sectors - 1, sectors, read) }
    val b = backup.getOrNull()
    val consistent = a != null && b != null && a.other == b.self && b.other == a.self &&
        a.first == b.first && a.last == b.last && a.guid == b.guid && a.entries.contentEquals(b.entries)
    return buildString {
        appendLine("eMMC · $sectors 扇区 · 只读检查")
        for ((label, result) in listOf("主表" to primary, "备份表" to backup)) {
            appendLine("$label：" + result.fold({ "LBA ${it.self} · 头和条目 CRC 通过" }, { it.message }))
        }
        appendLine(when {
            consistent -> "两份 GPT 一致"
            a != null && b == null -> "主表有效，备份表无法确认"
            a == null && b != null -> "主表未通过验证，仅展示备份表"
            a == null -> "两份 GPT 均无法验证"
            else -> "主备 GPT 内容不一致"
        })
        val copy = a ?: b ?: return@buildString
        val tail = a?.other ?: copy.self
        if (tail != sectors - 1) appendLine("备份表不在物理末扇区，末扇区为 ${sectors - 1}")
        if (copy.parts.map { it.name } == listOf("uboot", "trust", "misc", "boot", "rootfs") &&
            copy.parts[3].start == 18432L && copy.parts[4].start == 247808L) {
            appendLine("旧版五分区布局：新 recovery 与原 boot 起点相同，升级需重建 GPT。")
        }
        val names = copy.parts.map { it.name }
        var matches = names == v5Layout.map { it.name }
        for ((i, actual) in copy.parts.withIndex()) {
            val target = v5Layout.find { it.name == actual.name }
            append("${i + 1}. ${actual.name} @${actual.start} +${actual.sectors}")
            if (target == null) append(" → 额外分区")
            else if (actual.start != target.start || (target.sectors != null && actual.sectors != target.sectors)) {
                matches = false
                append(" → @${target.start} +${target.sectors ?: "扩展"}")
            }
            appendLine()
        }
        val missing = v5Layout.filterNot { it.name in names }
        if (missing.isNotEmpty()) appendLine("缺少：" + missing.joinToString { it.name })
        append("官方 V0.5.0 分区布局：" + when {
            !matches -> "有差异"
            !consistent -> "单表匹配，主备未确认"
            else -> "匹配（不代表系统内容相同）"
        })
    }
}
