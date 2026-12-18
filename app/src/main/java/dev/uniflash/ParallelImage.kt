package dev.uniflash

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.tukaani.xz.BasicArrayCache
import org.tukaani.xz.LZMA2Options

private const val MIB = 1024 * 1024
private const val BLOCK = 16 * MIB
private data class Block(val offset: Long, val packed: Long, val size: Int)

// Only for the exact SHA-256 pinned M10 archive: one LZMA2 stream, 4 MiB dictionary.
// Index reset boundaries by following chunk sizes, never by scanning for marker bytes.
private fun index(channel: SeekableByteChannel, size: Long): List<Block> {
    channel.position(32)
    val stream = DataInputStream(BufferedInputStream(Channels.newInputStream(channel), 64 * 1024))
    val blocks = mutableListOf<Block>()
    var start = 32L
    var pos = start
    var unpacked = 0
    while (true) {
        val control = stream.readUnsignedByte()
        val reset = control == 1 || control >= 0xe0
        if (control == 0 || reset) {
            if (pos > start) {
                check(unpacked in 1..BLOCK)
                blocks.add(Block(start, pos - start, unpacked))
            }
            if (control == 0) break
            start = pos
            unpacked = 0
        }
        check(control in 1..2 || control >= 0x80)
        val low = stream.readUnsignedShort() + 1
        pos += 3
        var skip = low
        unpacked += low
        if (control >= 0x80) {
            unpacked += (control and 31) shl 16
            skip = stream.readUnsignedShort() + 1 + if (control >= 0xc0) 1 else 0
            pos += 2
        }
        pos += skip
        while (skip > 0) {
            val n = stream.skipBytes(skip)
            check(n > 0) { "LZMA2 数据截断" }
            skip -= n
        }
    }
    check(blocks.size == 477 && blocks.sumOf { it.size.toLong() } == size) { "LZMA2 索引不符" }
    return blocks
}

// Multiple workers share the SAF descriptor. Only seek/read is serialized.
private class Segment(private val channel: SeekableByteChannel, block: Block) : InputStream() {
    private var pos = block.offset
    private val end = pos + block.packed
    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos == end) return -1
        val buffer = ByteBuffer.wrap(b, off, minOf(len.toLong(), end - pos).toInt())
        val n = synchronized(channel) { channel.position(pos).read(buffer) }
        check(n > 0) { "压缩块读取中断" }
        pos += n
        return n
    }
}

// Recycle one output buffer per worker. The consumer sees the original byte order
// even if a later (e.g. mostly zero-filled) block finishes first.
internal class ParallelImage(
    private val channel: SeekableByteChannel, size: Long, private val workers: Int
) : InputStream() {
    companion object {
        fun workerCount(): Int {
            val runtime = Runtime.getRuntime()
            val free = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
            // Budget 16 MiB output + 4 MiB dictionary + overhead, leaving room for UI and GC.
            return minOf(4, runtime.availableProcessors() - 1, ((free - 40L * MIB) / (26 * MIB)).toInt())
                .coerceAtLeast(1)
        }
    }

    private val blocks = index(channel, size).iterator()
    private val pool = Executors.newFixedThreadPool(workers)
    private val pending = ArrayDeque<Future<ByteArrayInputStream>>()
    private val cache = BasicArrayCache()
    private var current: ByteArrayInputStream? = null
    private val buffers = ArrayDeque<ByteArray>()

    private fun submit(buffer: ByteArray) {
        val block = blocks.next()
        buffers.addLast(buffer)
        pending.addLast(pool.submit<ByteArrayInputStream> {
            val source = BufferedInputStream(Segment(channel, block), 128 * 1024)
            // Each independent slice needs its own end-of-stream marker.
            val terminated = SequenceInputStream(source, ByteArrayInputStream(byteArrayOf(0)))
            val options = LZMA2Options().apply { dictSize = 4 * MIB }
            DataInputStream(options.getInputStream(terminated, cache)).use {
                it.readFully(buffer, 0, block.size)
                check(it.read() == -1) { "LZMA2 分块长度异常" }
            }
            ByteArrayInputStream(buffer, 0, block.size)
        })
    }

    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (current == null && blocks.hasNext()) repeat(workers) { submit(ByteArray(BLOCK)) }
        if (current?.available() == 0) {
            val buffer = buffers.removeFirst()
            if (blocks.hasNext()) submit(buffer)
            current = null
        }
        if (current == null) current = pending.pollFirst()?.get() ?: return -1
        return checkNotNull(current).read(b, off, len)
    }

    override fun close() {
        pool.shutdownNow()
    }
}
