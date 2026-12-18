package dev.uniflash

import java.io.InputStream
import java.io.RandomAccessFile
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.zip.CRC32
import org.apache.commons.compress.archivers.sevenz.SevenZFile

object Firmware {
    const val V5 = "19fd3bff3748a2eb92789d4eee8ea154"
    // SHA-256 of the complete official archive whose uncompressed MD5 was verified independently.
    private const val V5_ARCHIVE = "e2ed5a44ebb6f15c20f56adfe24f0f332664f178d043c6e57d8c89258c7c026f"
    private const val ARCHIVE_SIZE = 1_504_000_775L
    internal const val IMAGE_SIZE = 8_002_458_072L
    const val DOWNLOAD = "https://download3.dfrobot.com.cn/unihiker/img/unihiker_v0.5.0.md5.$V5.7z"
    private const val LIMIT = 16L * 1024 * 1024 * 1024
    private val checksum = Regex("""\.md5\.([0-9a-f]{32})\.img$""", RegexOption.IGNORE_CASE)

    private fun <T> withV5Prefix(
        channel: SeekableByteChannel, progress: (Long, Long) -> Unit = { _, _ -> },
        action: (ByteArray, DataInputStream) -> T
    ): T {
        check(channel.size() == ARCHIVE_SIZE && matchesArchive(channel, {}, progress)) {
            "请使用官方 V0.5.0 原始 7Z"
        }
        channel.position(0)
        SevenZFile.builder().setSeekableByteChannel(channel).setMaxMemoryLimitKb(65536).get().use { archive ->
            val entry = archive.entries.single { !it.isDirectory }
            check(entry.size == IMAGE_SIZE)
            DataInputStream(archive.getInputStream(entry)).use { input ->
                val header = ByteArray(1024 * 1024)
                input.readFully(header)
                return action(header, input)
            }
        }
    }

    internal fun prepareV5(channel: SeekableByteChannel, progress: (Long, Long) -> Unit) =
        withV5Prefix(channel, progress) { header, _ ->
            M10Loader.fromV5(header) to preview(header)
        }

    private fun preview(header: ByteArray): String {
        val layout = imageLayout(header, IMAGE_SIZE)
        val preview = Simulation(payloadPlan(header, IMAGE_SIZE)).report(false)
        return "官方 V0.5.0 · 7Z 快速校验通过\n压缩包 SHA-256 $V5_ARCHIVE\n" +
            "$IMAGE_SIZE B · IMG MD5 参考值（未重算）$V5\n$layout\n\n$preview\n\n${bootPreview(header)}"
    }

    internal fun rootPrefix(channel: SeekableByteChannel): ByteArray = withV5Prefix(channel) { header, input ->
        val root = payloadPlan(header, IMAGE_SIZE).single { it.name == "rootfs" }
        check(root.lba == ROOT_LBA && root.length >= FIRST_BLOCK_SIZE)
        var remaining = root.offset - header.size
        check(remaining >= 0)
        while (remaining > 0) {
            val n = minOf(remaining, header.size.toLong()).toInt()
            input.readFully(header, 0, n)
            remaining -= n
        }
        ByteArray(FIRST_BLOCK_SIZE).also {
            input.readFully(it)
            checkRootPrefix(it)
        }
    }

    // Actual writes only accept the pinned, fully decoded archive, never the preview result.
    internal fun stageV5(channel: SeekableByteChannel, file: RandomAccessFile, progress: (String, Int) -> Unit) {
        check(channel.size() == ARCHIVE_SIZE && matchesArchive(channel, {}) { done, total ->
            progress("核验官方 7Z", (100 * done / total).toInt())
        }) { "仅支持已验证的 V0.5.0 官方原始 7Z" }
        file.setLength(0)
        ParallelImage(channel, IMAGE_SIZE, ParallelImage.workerCount()).use { input ->
            scan("unihiker_v0.5.0.md5.$V5.img", input, IMAGE_SIZE, 0xcad46473L, file) { done, total ->
                progress("解压、暂存与完整校验", (100 * done / total).toInt())
            }
        }
        check(file.length() == IMAGE_SIZE)
        file.fd.sync()
    }

    // A local SAF file descriptor is seekable. Never materialize the expanded image on disk.
    fun inspect(
        name: String, channel: SeekableByteChannel,
        phase: (String) -> Unit = {}, progress: (Long, Long) -> Unit
    ): String {
        if (name.endsWith(".img", true)) {
            phase("镜像 MD5")
            return scan(name, Channels.newInputStream(channel), channel.size(), progress = progress)
        }
        require(name.endsWith(".7z", true)) { "请选择 .img 或 .7z 文件" }
        val workers = ParallelImage.workerCount()
        // Give the preliminary SHA-256 pass 4% of full-mode progress.
        val credit = IMAGE_SIZE / 24
        val verified = workers >= 2 && channel.size() == ARCHIVE_SIZE &&
            matchesArchive(channel, phase) { done, size ->
                progress(done * credit / size, IMAGE_SIZE + credit)
            }
        channel.position(0)
        phase("读取压缩包信息")
        val memoryKiB = (Runtime.getRuntime().maxMemory() / 2048).coerceAtMost(192 * 1024).toInt()
        SevenZFile.builder().setSeekableByteChannel(channel).setMaxMemoryLimitKb(memoryKiB).get().use { archive ->
            val entry = archive.entries.singleOrNull { !it.isDirectory && it.name?.endsWith(".img", true) == true }
                ?: error("7z 中必须有且仅有一个 IMG 镜像")
            if (verified) {
                check(entry.size == IMAGE_SIZE && entry.hasCrc) { "官方镜像元数据不符" }
                val label = "LZMA2 · $workers 路并行完整解压"
                phase(label)
                val result = ParallelImage(channel, entry.size, workers).use { input ->
                    scan(entry.name, input, entry.size, entry.crcValue) { done, size ->
                        progress(credit + done, credit + size)
                    }
                }
                return "$label · 477 块 · 7Z CRC32 通过\n$result"
            }
            return archive.getInputStream(entry).use {
                phase("串行完整解压与 MD5")
                "串行完整解压\n" + scan(entry.name, it, entry.size, progress = progress)
            }
        }
    }

    private fun matchesArchive(channel: SeekableByteChannel, phase: (String) -> Unit, progress: (Long, Long) -> Unit): Boolean {
        phase("原包 SHA-256")
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(1024 * 1024)
        channel.position(0)
        var count = 0L
        while (count < ARCHIVE_SIZE) {
            buf.clear()
            val n = channel.read(buf)
            check(n > 0) { "压缩包读取中断" }
            digest.update(buf.array(), 0, n)
            count += n
            progress(count, ARCHIVE_SIZE)
        }
        return count == ARCHIVE_SIZE && channel.size() == count &&
            digest.digest().joinToString("") { "%02x".format(it) } == V5_ARCHIVE
    }

    private fun scan(
        name: String, input: InputStream, size: Long, entryCrc: Long? = null, staging: RandomAccessFile? = null,
        progress: (Long, Long) -> Unit
    ): String {
        require(size in 512..LIMIT) { "镜像大小异常或文件不可随机读取，请先保存到手机本地" }
        val digest = MessageDigest.getInstance("MD5")
        val crc = entryCrc?.let { CRC32() }
        val header = ByteArray(minOf(size, 4L * 1024 * 1024).toInt())
        val buffer = ByteArray(256 * 1024)
        var count = 0L
        var layout: String? = null
        var simulation: Simulation? = null
        progress(0, size)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            check(n > 0 && count + n <= size) { "镜像数据长度异常" }
            if (count < header.size) {
                val start = count.toInt()
                buffer.copyInto(header, start, 0, minOf(n, header.size - start))
                if (start + n >= header.size) {
                    layout = imageLayout(header, size)
                    if (size == IMAGE_SIZE && header.copyOfRange(0, 4).contentEquals("RKFW".toByteArray())) {
                        simulation = Simulation(payloadPlan(header, size))
                        simulation.accept(0, header, header.size)
                        // A decoder read may cross the end of the buffered prefix.
                        val extra = start + n - header.size
                        if (extra > 0) simulation.accept(header.size.toLong(), buffer.copyOfRange(n - extra, n), extra)
                    }
                }
            } else {
                simulation?.accept(count, buffer, n)
            }
            digest.update(buffer, 0, n)
            crc?.update(buffer, 0, n)
            staging?.write(buffer, 0, n)
            count += n
            progress(count, size)
        }
        check(count == size) { "镜像截断：$count / $size B" }
        check(crc == null || crc.value == entryCrc) { "7Z 条目 CRC32 不符" }
        val md5 = digest.digest().joinToString("") { "%02x".format(it) }
        val expected = checksum.find(name)?.groupValues?.get(1)
        check(expected == null || expected.equals(md5, true)) { "文件名 MD5 不符：预期 $expected，实际 $md5" }
        val verification = when {
            md5 == V5 -> "官方 V0.5.0 · MD5 通过"
            expected != null -> "文件名 MD5 一致 · 未匹配已知官方镜像"
            else -> "无已知校验值 · 仅供分析"
        }
        val report = if (md5 == V5) "\n\n" + checkNotNull(simulation).report(true) + "\n\n" + bootPreview(header) else ""
        return "$verification\n$name\n$size B · MD5 $md5\n${checkNotNull(layout)}$report"
    }
}
