package dev.uniflash

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import kotlin.random.Random

internal interface SectorDevice {
    fun read(lba: Long, buffer: ByteArray, length: Int)
    fun write(lba: Long, buffer: ByteArray, length: Int)
}

internal interface Bulk {
    fun send(bytes: ByteArray, length: Int)
    fun receive(bytes: ByteArray, length: Int): Int
}

internal data class BoardCheck(val sectors: Long, val probe: ReadProbe, val parity: Boolean = false)

internal fun decodeLbaStatus(csw: ByteArray, tag: Int, negativeControl: Boolean = false): Int {
    check(csw.size == 13) { "CSW 长度异常：${csw.size}" }
    val b = ByteBuffer.wrap(csw).order(LITTLE_ENDIAN)
    check(b.int == 0x53425355 && b.int == tag) { "CSW 签名或标签不匹配：${csw.hex()}" }
    val residue = b.int
    val code = b.get().toInt() and 255
    // The M10 usbplug reported 00 00 40 00 on the deliberate 16 KiB checksum mismatch.
    val rejectedPrefix = negativeControl && code == 2 && residue == Integer.reverseBytes(FIRST_BLOCK_SIZE)
    check(residue == 0 || rejectedPrefix) { "LBA 状态异常：${csw.hex()} · 状态=$code" }
    return code
}

internal class LoaderDisk(private val bus: Bulk) : SectorDevice {
    private val status = ByteArray(13)
    private var parityProven = false

    private fun response(tag: Int, negativeControl: Boolean = false): Int {
        check(bus.receive(status, 13) == 13) { "CSW 短读" }
        return decodeLbaStatus(status, tag, negativeControl)
    }

    private fun finish(tag: Int) {
        check(response(tag) == 0) { "LBA 命令失败：${status.hex()}" }
    }

    private fun query(command: RockchipQuery, log: (String) -> Unit): ByteArray {
        val tag = Random.nextInt()
        bus.send(command.command(tag), 31)
        val bytes = ByteArray(command.capacity)
        val count = bus.receive(bytes, bytes.size)
        check(count in command.length..command.capacity)
        check(bus.receive(status, 13) == 13)
        val data = bytes.copyOf(count)
        log(command.decode(tag, data, status))
        return data
    }

    private fun sample(start: Long, count: Int) =
        ByteArray(count * 512).also { read(start, it, it.size) }

    fun preflight(forInstall: Boolean = false, parity: Boolean = false, log: (String) -> Unit = {}): Long {
        val chip = query(RockchipQuery.READ_CHIP_INFO, log)
        check(chip.copyOfRange(0, 4).contentEquals("8033".toByteArray())) { "芯片不是 RK3308" }
        val sectors = sectorCount(query(RockchipQuery.READ_FLASH_INFO, log))
        checkTestBoard(sectors, ::sample)
        if (forInstall) {
            val probe = probeReadLimit(::sample)
            if (parity) {
                check(probe.knownLimit && capability(log)) { "设备校验能力或回读特征已变化" }
            } else check(!probe.blocked) { "高地址回读不可靠，请查看诊断日志" }
        }
        return sectors
    }

    fun inspect(log: (String) -> Unit): BoardCheck {
        val sectors = preflight(log = log)
        val result = probeReadLimit(::sample)
        log(result.report)
        log(probeGpt(sectors, ::sample))
        log(inspectBoot(::sample))
        log(rehearseGpt(sectors))
        val parity = result.knownLimit && runCatching { capability(log) }.getOrElse {
            log("能力查询失败：${it.message}")
            false
        }
        return BoardCheck(sectors, result, parity)
    }

    private fun capability(log: (String) -> Unit) =
        advertisesParity(query(RockchipQuery.READ_CAPABILITY, log))

    private fun parityTransfer(lba: Long, data: ByteArray, size: Int, sum: Int, negativeControl: Boolean = false): Int {
        if (negativeControl) require(lba == ROOT_LBA && size == FIRST_BLOCK_SIZE)
        val tag = Random.nextInt()
        bus.send(parityCommand(tag, lba, size, sum), 31)
        bus.send(data, size)
        return response(tag, negativeControl)
    }

    // The data is identical on all three writes. Only the checksum changes.
    fun proveParity(prefix: ByteArray, log: (String) -> Unit) {
        parityProven = false
        check(prefix.size == FIRST_BLOCK_SIZE)
        checkRootPrefix(prefix)
        preflight(forInstall = true, parity = true, log = log)
        val sum = writeParity(prefix, prefix.size)
        check(sum == 0xff7e7450.toInt())
        for ((i, expected) in listOf(0, 2, 0).withIndex()) {
            val sent = if (i == 1) sum xor 0x01000000 else sum
            log("首块 ${i + 1}/3 · LBA $ROOT_LBA · parity=%08X".format(sent))
            val code = parityTransfer(ROOT_LBA, prefix, prefix.size, sent, negativeControl = i == 1)
            log("CSW ${status.hex()} · 状态=$code，预期=$expected")
            check(code == expected) { "设备未按预期验证校验和，停止" }
        }
        parityProven = true
    }

    fun writeVerified(lba: Long, data: ByteArray, size: Int) {
        check(parityProven) { "当前连接尚未验证设备端校验能力" }
        val sum = writeParity(data, size)
        if (sum == 0 && size > 512) {
            // Zero disables the check in RockUSB. Split instead of accepting an unchecked write.
            writeVerified(lba, data, size - 512)
            writeVerified(lba + size / 512 - 1, data.copyOfRange(size - 512, size), 512)
            return
        }
        check(parityTransfer(lba, data, size, sum) == 0) { "设备端校验失败：${status.hex()}" }
    }

    override fun read(lba: Long, buffer: ByteArray, length: Int) {
        require(length <= buffer.size && length % 512 == 0)
        val tag = Random.nextInt()
        bus.send(transferCommand(tag, lba, length / 512, false), 31)
        check(bus.receive(buffer, length) == length) { "LBA $lba 回读不完整" }
        finish(tag)
    }

    override fun write(lba: Long, buffer: ByteArray, length: Int) {
        require(length <= buffer.size && length % 512 == 0)
        val tag = Random.nextInt()
        bus.send(transferCommand(tag, lba, length / 512, true), 31)
        bus.send(buffer, length)
        finish(tag)
    }

    fun reset() {
        val tag = Random.nextInt()
        val command = ByteBuffer.allocate(31).order(LITTLE_ENDIAN)
            .putInt(0x43425355).putInt(tag).putInt(0).put(0).put(0).put(6).put(0xff.toByte())
        bus.send(command.array(), 31)
        finish(tag)
    }
}

// A parity writer is only supplied after an explicit opt-in and a live control test.
internal data class Verification(val readBytes: Long, val parityBytes: Long)

internal fun installV5(
    file: RandomAccessFile, disk: SectorDevice, sectors: Long,
    parityWriter: ((Long, ByteArray, Int) -> Unit)? = null,
    onStats: (WriteStats) -> Unit = {}, progress: (String, Int) -> Unit
): Verification {
    check(file.length() == Firmware.IMAGE_SIZE && sectors == 30535680L)
    file.seek(0)
    val header = ByteArray(1024 * 1024).also { file.readFully(it) }
    val parts = payloadPlan(header, file.length()).associateBy { it.name }
    val idb = buildV5Idb(header)
    val gpt = GptPlan(sectors)
    rehearseGpt(sectors, gpt)
    val chunk = ByteArray(PARITY_BLOCK_SIZE)
    val actual = ByteArray(chunk.size)
    var trial = true
    var readBytes = 0L
    var parityBytes = 0L
    val wipeBytes = 4L * 1024 * 1024
    val total = parts.values.sumOf { it.length } + 4 * wipeBytes + idb.size + gpt.primary.size + gpt.backup.size
    val meter = WriteMeter(total, System.nanoTime() / 1_000_000)

    fun region(label: String, start: Long, bytes: Long, fill: (Long, Int) -> Unit) {
        check(bytes > 0 && bytes % 512 == 0L && start >= 0 && start + bytes / 512 <= sectors)
        var done = 0L
        var last = -1
        val checkedLabel = "$label · 设备端校验"
        val readLabel = "$label · USB 回读"
        while (done < bytes) {
            val lba = start + done / 512
            val high = parityWriter != null && lba >= READ_LIMIT
            val limit = if (parityWriter != null && !high) (READ_LIMIT - lba) * 512 else Long.MAX_VALUE
            // Finish the first aligned 64 KiB with proven 16 KiB transfers, then batch.
            val batch = if (trial || (high && lba % (PARITY_BLOCK_SIZE / 512) != 0L))
                FIRST_BLOCK_SIZE else chunk.size
            val n = minOf(bytes - done, limit, batch.toLong()).toInt()
            val step = if (high) checkedLabel else readLabel
            val percent = (done * 100 / bytes).toInt()
            if (last != percent) {
                progress(step, percent)
                last = percent
            }
            fill(done, n)
            if (trial) {
                check(lba == ROOT_LBA)
                checkRootPrefix(chunk)
            }
            try {
                if (high) {
                    checkNotNull(parityWriter)(lba, chunk, n)
                    parityBytes += n
                } else {
                    disk.write(lba, chunk, n)
                    disk.read(lba, actual, n)
                    val equal = if (n == chunk.size) chunk.contentEquals(actual)
                        else chunk.copyOf(n).contentEquals(actual.copyOf(n))
                    check(equal) { "回读内容不一致\n${blockDifference(chunk, actual, n, lba)}" }
                    readBytes += n
                }
            } catch (e: Exception) {
                throw IllegalStateException("$label @LBA $lba（$n B）：${e.message}", e)
            }
            if (trial) {
                progress("首块 16 KiB · ${if (high) "设备端校验" else "回读"}通过", 100)
                last = -1
            }
            trial = false
            done += n
            meter.sample(System.nanoTime() / 1_000_000, readBytes + parityBytes)?.let(onStats)
            if (done == bytes || n.toLong() == limit) {
                progress(step, 100)
                last = -1
            }
        }
    }
    fun payload(name: String) {
        val p = parts.getValue(name)
        file.seek(p.offset)
        region(name, p.lba, p.length) { _, n -> file.readFully(chunk, 0, n) }
    }
    fun metadata(label: String, start: Long, data: ByteArray) {
        region(label, start, data.size.toLong()) { offset, n ->
            data.copyInto(chunk, 0, offset.toInt(), offset.toInt() + n)
        }
    }
    // Keep the original boot chain until the large payloads have been verified.
    payload("rootfs")
    payload("boot")
    payload("recovery")
    payload("misc")
    for (name in listOf("swap", "overlayfs")) {
        val p = v5Layout.single { it.name == name }
        val end = p.sectors?.let { p.start + it } ?: (gpt.lastUsable + 1)
        for (start in listOf(p.start, end - 8192)) {
            region("$name 清理旧签名 @$start", start, wipeBytes) { _, _ -> chunk.fill(0) }
        }
    }
    payload("trust")
    payload("uboot")
    metadata("备份 GPT", sectors - 33, gpt.backup)
    metadata("主 GPT", 0, gpt.primary)
    metadata("IDB", 64, idb)
    val finalLabel = if (parityWriter == null) "最终检查主备 GPT 和 IDB" else "最终回读主 GPT 和 IDB · 备份 GPT 已用设备端校验"
    progress(finalLabel, 0)
    for ((start, data) in listOf(0L to gpt.primary, sectors - 33 to gpt.backup, 64L to idb)) {
        if (parityWriter != null && start == sectors - 33) continue
        for (offset in data.indices step chunk.size) {
            val n = minOf(data.size - offset, chunk.size)
            disk.read(start + offset / 512, actual, n)
            check(actual.copyOf(n).contentEquals(data.copyOfRange(offset, offset + n))) {
                "元数据最终校验失败 @LBA ${start + offset / 512}"
            }
        }
    }
    progress(finalLabel, 100)
    return Verification(readBytes, parityBytes)
}
