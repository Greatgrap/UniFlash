package dev.uniflash

import java.security.MessageDigest
import java.util.zip.CRC32

internal const val FIRST_BLOCK_SIZE = 16 * 1024
internal const val ROOT_LBA = 1398784L

// Independently decoded IMG bytes [174838196, 174854580) in the pinned V0.5.0 release.
internal fun checkRootPrefix(data: ByteArray) {
    val hash = MessageDigest.getInstance("SHA-256").apply { update(data, 0, FIRST_BLOCK_SIZE) }.digest()
    check(hash.hex().replace(" ", "") == "D9C608CB628D1A9D7909E161E34FDC674882459DD0EC7903E4B6CD1D7F5E7DB0") {
        "来源 rootfs 首块 SHA-256 不匹配"
    }
}

private fun ByteArray.crc(length: Int) =
    "%08X".format(CRC32().apply { update(this@crc, 0, length) }.value)

internal fun ByteArray.isCcFill() = isNotEmpty() && all { it == 0xcc.toByte() }

// UNIHIKER/u-boot 5b81de8: cmd/rockusb.c and include/rockusb.h.
// The RAM usbplug is a separate implementation. Test its responses instead of assuming the limit.
internal const val READ_LIMIT = 65536L
internal data class ReadProbe(val report: String, val blocked: Boolean, val knownLimit: Boolean)

internal fun probeReadLimit(read: (Long, Int) -> ByteArray): ReadProbe {
    val limit = READ_LIMIT
    fun sample(lba: Long, count: Int = 1) = read(lba, count).also {
        check(it.size == count * 512) { "边界测试短读 @$lba" }
    }
    val before = sample(limit - 1)
    val after = sample(limit)
    val crossing = sample(limit - 1, 2)
    val repeated = sample(limit - 1)
    val target = sample(ROOT_LBA, 32)
    val first = crossing.copyOfRange(0, 512)
    val second = crossing.copyOfRange(512, 1024)
    val stable = before.contentEquals(repeated)
    val sameFirst = first.contentEquals(before)
    val sameSecond = second.contentEquals(after)
    val report = buildString {
        appendLine("32 MiB 只读边界测试")
        fun describe(label: String, bytes: ByteArray) {
            appendLine("$label · " + if (bytes.isCcFill()) "全 CC" else "非全 CC")
        }
        describe("65535 单读", before)
        describe("65536 单读", after)
        describe("跨界前半 65535（与单读${if (sameFirst) "一致" else "不同"}）", first)
        describe("跨界后半 65536（与单读${if (sameSecond) "一致" else "不同"}）", second)
        describe("65535 再读", repeated)
        describe("rootfs 首块", target)
        append(when {
            !stable -> "边界前重复读取不一致，暂不下结论。"
            !before.isCcFill() && crossing.isCcFill() -> "符合整次跨界读取返回 CC 的特征。"
            !sameFirst || !sameSecond -> "同一扇区随请求范围变化，不能作为可靠回读。"
            !before.isCcFill() && after.isCcFill() -> "跨界两半分别与单读一致，无法区分按扇区填充和介质原始内容。"
            else -> "未充分复现 32 MiB 边界特征，不能确定实际读限。"
        })
    }
    val knownLimit = stable && !before.isCcFill() && sameFirst && after.isCcFill() &&
        !second.isCcFill() && target.isCcFill()
    return ReadProbe(report, target.isCcFill() || after.isCcFill() || !stable || !sameFirst || !sameSecond, knownLimit)
}

internal fun blockDifference(expected: ByteArray, actual: ByteArray, length: Int, lba: Long): String {
    require(length > 0 && length % 512 == 0 && length <= minOf(expected.size, actual.size))
    val differences = mutableListOf<Int>()
    var first = -1
    var changed = 0
    var zero = 0
    var erased = 0
    var cc = 0
    for (i in 0 until length) {
        if (actual[i] == 0.toByte()) zero++
        if (actual[i] == (-1).toByte()) erased++
        if (actual[i] == 0xcc.toByte()) cc++
        if (actual[i] != expected[i]) {
            if (first == -1) first = i
            if (differences.lastOrNull() != i / 512) differences.add(i / 512)
            changed++
        }
    }
    val summary = "CRC32 预期=${expected.crc(length)} 实读=${actual.crc(length)}"
    if (first == -1) return "$summary · 全部一致"
    return "$summary · 首个差异 LBA ${lba + first / 512} +${first % 512} B" +
        "\n差异 $changed/$length B · 不同扇区 ${differences.size}/${length / 512}" +
        "（相对编号 ${differences.joinToString(limit = 8)}）· 00=$zero FF=$erased CC=$cc"
}

internal fun diagnoseFirstBlock(
    expected: ByteArray,
    pause: () -> Unit,
    read: (Long, ByteArray, Int) -> Unit
): String = buildString {
    require(expected.size == FIRST_BLOCK_SIZE)
    appendLine("V0.5.0 rootfs 首块只读诊断 · LBA $ROOT_LBA–${ROOT_LBA + 31}")
    val whole = ByteArray(FIRST_BLOCK_SIZE)
    val pieces = ByteArray(FIRST_BLOCK_SIZE)
    val later = ByteArray(FIRST_BLOCK_SIZE)
    try {
        read(ROOT_LBA, whole, whole.size)
        appendLine("整块：${blockDifference(expected, whole, whole.size, ROOT_LBA)}")
        val part = ByteArray(4096)
        for (offset in pieces.indices step part.size) {
            read(ROOT_LBA + offset / 512, part, part.size)
            part.copyInto(pieces, offset)
        }
        appendLine("4 × 4 KiB：${blockDifference(expected, pieces, pieces.size, ROOT_LBA)}")
        pause()
        read(ROOT_LBA, later, later.size)
        appendLine("延时复读：${blockDifference(expected, later, later.size, ROOT_LBA)}")
        appendLine(when {
            !whole.contentEquals(pieces) || !whole.contentEquals(later) -> "读数不稳定，三次结果不同"
            whole.contentEquals(expected) -> "当前首块与目标一致；不能据此确认其余分区"
            whole.isCcFill() -> "三次均为全 CC，不能据此判断写入是否落盘"
            else -> "三次结果稳定，但与目标首块不同"
        })
        // Compare known metadata and adjacent sectors, without logging board contents.
        for (lba in listOf(1L, 64L, 8192L, 18432L, 247810L, ROOT_LBA - 1, ROOT_LBA + 2, ROOT_LBA + 32, 30535679L)) {
            val sector = ByteArray(512)
            read(lba, sector, sector.size)
            val kind = when {
                sector.isCcFill() -> "全 CC"
                sector.all { it == 0.toByte() } -> "全 00"
                sector.all { it == (-1).toByte() } -> "全 FF"
                String(sector, 0, 8, Charsets.US_ASCII) == "EFI PART" -> "GPT"
                sector[56] == 0x53.toByte() && sector[57] == 0xef.toByte() -> "ext 超级块标识"
                else -> "其他"
            }
            val extra = if (lba == ROOT_LBA + 2)
                " · 与 16 KiB 对应扇区" + if (sector.contentEquals(whole.copyOfRange(1024, 1536))) "一致" else "不同"
                else ""
            appendLine("对照 LBA $lba · $kind$extra")
        }
    } catch (e: Exception) {
        append("只读诊断中断：${e.message ?: e}")
    }
}
