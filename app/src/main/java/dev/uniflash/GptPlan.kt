package dev.uniflash

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.UUID
import java.util.zip.CRC32

internal const val ROOT_PARTUUID = "2a975457-7408-4fda-bd37-22b8d2df5b6f"

// GPT GUIDs store the first three components in little endian, then eight network-order bytes.
private fun ByteBuffer.guid(id: UUID) {
    putInt((id.mostSignificantBits ushr 32).toInt())
    putShort((id.mostSignificantBits ushr 16).toShort())
    putShort(id.mostSignificantBits.toShort())
    putLong(java.lang.Long.reverseBytes(id.leastSignificantBits))
}

// Mirrors rkdeveloptool create_gpt_buffer / prepare_gpt_backup, for in-memory rehearsal only.
internal class GptPlan(val sectors: Long) {
    init {
        require(sectors in (v5Layout.last().start + 34)..0xffffffffL) { "容量不足以容纳 V0.5.0 布局" }
    }
    val lastUsable = sectors - 34
    private val diskId = UUID.randomUUID()
    private val entries = ByteBuffer.allocate(128 * 128).order(LITTLE_ENDIAN).apply {
        v5Layout.forEachIndexed { i, part ->
            position(i * 128)
            guid(UUID.randomUUID())
            guid(if (part.name == "rootfs") UUID.fromString(ROOT_PARTUUID) else UUID.randomUUID())
            putLong(part.start)
            putLong(part.sectors?.let { part.start + it - 1 } ?: lastUsable)
            putLong(0)
            put(part.name.toByteArray(Charsets.UTF_16LE))
        }
    }.array()

    private fun header(backup: Boolean) = ByteBuffer.allocate(512).order(LITTLE_ENDIAN).apply {
        put("EFI PART".toByteArray()).putInt(0x10000).putInt(92)
        position(24)
        putLong(if (backup) sectors - 1 else 1).putLong(if (backup) 1 else sectors - 1)
        putLong(34).putLong(lastUsable)
        guid(diskId)
        putLong(if (backup) sectors - 33 else 2).putInt(128).putInt(128)
        putInt(CRC32().apply { update(entries) }.value.toInt())
        putInt(16, CRC32().apply { update(array(), 0, 92) }.value.toInt())
    }.array()

    private val protective = ByteBuffer.allocate(512).order(LITTLE_ENDIAN).apply {
        put(450, 0xee.toByte()).putInt(454, 1).putInt(458, -1).putShort(510, 0xaa55.toShort())
    }.array()
    val primary = protective + header(false) + entries
    val backup = entries + header(true)

    fun read(start: Long, count: Int): ByteArray {
        val tail = start >= sectors - 33
        val data = if (tail) backup else primary
        val offset = if (tail) start - (sectors - 33) else start
        require(count in 1..34 && offset in 0..(data.size / 512 - count).toLong())
        return data.copyOfRange(offset.toInt() * 512, (offset.toInt() + count) * 512)
    }
}
