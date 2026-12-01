package com.njlabs.showjava.hybrid.hermes

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

private const val HERMES_MAGIC = 0x1F1903C103BC1FC6L
private const val HEADER_BYTES = 128
private const val FOOTER_BYTES = 20
private const val MAX_FUNCTION_COUNT = 200_000
private const val MAX_STRING_COUNT = 2_000_000
private const val WINDOW_BYTES = 8192

internal class HermesReader(
    private val channel: FileChannel,
    val size: Int,
    val checkpoint: () -> Unit,
) {
    private class Window {
        val bytes = ByteArray(WINDOW_BYTES)
        val destination: ByteBuffer = ByteBuffer.wrap(bytes)
        var offset = -1
    }

    private val windows = Array(4) { Window() }
    private var nextWindow = 0
    private var current = windows[0]

    fun byte(offset: Int): Int {
        if (offset !in 0 until size) malformedHermes("Read outside the bytecode")
        val start = offset and (WINDOW_BYTES - 1).inv()
        if (start != current.offset) {
            current = windows.firstOrNull { it.offset == start } ?: loadWindow(start)
        }
        return current.bytes[offset - start].toInt() and 0xff
    }

    fun word(offset: Int): Int = byte(offset) or (byte(offset + 1) shl 8)

    fun int(offset: Int): Int = word(offset) or (word(offset + 2) shl 16)

    fun uint(offset: Int): Long = int(offset).toLong() and 0xffff_ffffL

    fun long(offset: Int): Long = uint(offset) or (uint(offset + 4) shl 32)

    fun verifyFooter(offset: Int) {
        val digest = MessageDigest.getInstance("SHA-1")
        val buffer = ByteBuffer.allocate(32 * 1024)
        var position = 0
        while (position < offset) {
            buffer.clear().limit(minOf(buffer.capacity(), offset - position))
            fill(buffer, position)
            position += buffer.position()
            buffer.flip()
            digest.update(buffer)
        }
        val footer = ByteArray(FOOTER_BYTES) { byte(offset + it).toByte() }
        if (!MessageDigest.isEqual(digest.digest(), footer)) malformedHermes("Bytecode checksum mismatch")
    }

    private fun loadWindow(start: Int): Window {
        val window = windows[nextWindow]
        nextWindow = (nextWindow + 1) % windows.size
        window.destination.clear().limit(minOf(WINDOW_BYTES, size - start))
        fill(window.destination, start)
        window.offset = start
        return window
    }

    private fun fill(target: ByteBuffer, position: Int) {
        while (target.hasRemaining()) {
            checkpoint()
            if (channel.read(target, position.toLong() + target.position()) <= 0) {
                malformedHermes("Truncated bytecode")
            }
        }
    }
}

internal class HermesFormat private constructor(
    val version: Int,
    val functionCount: Int,
    val headerStride: Int,
    val stringCount: Int,
    val stringTable: Int,
    val overflowCount: Int,
    val overflowTable: Int,
    val stringStorage: Int,
    val stringStorageBytes: Int,
    val bigIntCount: Int,
    val stringSwitchCount: Int,
    val codeStart: Int,
    val debugStart: Int,
    val debugBytes: Long,
) {
    fun function(reader: HermesReader, id: Int): HermesFunctionHeader {
        val position = HEADER_BYTES + id * headerStride
        val first = reader.int(position)
        val second = reader.int(position + 4)
        val flags = reader.byte(position + headerStride - 1)
        val modern = version == 98
        val sizeBits = if (modern) 14 else 15
        val offset = first and 0x1ff_ffff
        val name = if (modern) (second ushr sizeBits) and 0xff else second ushr sizeBits
        val legacyInfo = if (modern) 0 else reader.int(position + 8) and 0x1ff_ffff
        if (flags and FLAG_OVERFLOW != 0) {
            val largePosition = if (modern) {
                (name.toLong() shl 24) or offset.toLong()
            } else {
                (legacyInfo.toLong() shl 16) or offset.toLong()
            }
            val headerBytes = if (modern) 40 else 32
            if (largePosition < codeStart || largePosition + headerBytes > debugStart || largePosition % 4 != 0L) {
                malformedHermes("Invalid large function header")
            }
            val start = largePosition.toInt()
            val infoFlags = reader.byte(start + if (modern) 36 else 30)
            return HermesFunctionHeader(
                reader.uint(start),
                reader.uint(start + if (modern) 12 else 8),
                reader.uint(start + if (modern) 16 else 12),
                start,
                start + headerBytes,
                infoFlags,
            )
        }
        val hasInfo = flags and (FLAG_EXCEPTIONS or FLAG_DEBUG) != 0
        if (modern && hasInfo) malformedHermes("Missing large function header")
        return HermesFunctionHeader(
            offset.toLong(),
            (second and ((1 shl sizeBits) - 1)).toLong(),
            name.toLong(),
            if (hasInfo) legacyInfo else 0,
            if (hasInfo) legacyInfo else 0,
            flags,
        )
    }

    companion object {
        fun read(reader: HermesReader): HermesFormat {
            if (reader.size < 12) malformedHermes("Truncated bytecode header")
            val magic = reader.long(0)
            if (magic == HERMES_MAGIC.inv()) unsupportedHermes("Delta bytecode")
            if (magic != HERMES_MAGIC) malformedHermes("Invalid bytecode magic")
            val version = reader.uint(8)
            if (!HermesDecoder.supports(version)) unsupportedHermes("Unsupported Hermes bytecode version")
            if (reader.size < HEADER_BYTES + FOOTER_BYTES) malformedHermes("Truncated bytecode header")

            fun field(offset: Int): Long = reader.uint(offset)
            val modern = version == 98L
            val fileBytes = field(32)
            if (fileBytes !in (HEADER_BYTES + FOOTER_BYTES).toLong()..reader.size.toLong()) {
                malformedHermes("Invalid bytecode length")
            }
            val footer = fileBytes.toInt() - FOOTER_BYTES
            val debugOffset = field(if (modern) 108 else 104)
            val debugHeaderBytes = if (modern) 16 else 28
            if (debugOffset < HEADER_BYTES || debugOffset + debugHeaderBytes > footer || debugOffset % 4 != 0L) {
                malformedHermes("Invalid debug section")
            }
            val debug = debugOffset.toInt()
            val debugBytes = field(debug + debugHeaderBytes - 4)
            val debugEnd = debugOffset + debugHeaderBytes + field(debug) * 8 +
                field(debug + 4) + field(debug + 8) * 12 + debugBytes
            if (debugEnd != footer.toLong()) malformedHermes("Invalid debug section length")

            val functions = field(40)
            val strings = field(52)
            val overflow = field(56)
            val identifiers = field(48)
            val kinds = field(44)
            if (functions == 0L || field(36) >= functions || strings == 0L ||
                kinds !in 1..strings || identifiers > strings || overflow > strings
            ) malformedHermes("Invalid bytecode table counts")
            if (functions > MAX_FUNCTION_COUNT || strings > MAX_STRING_COUNT) {
                limitHermes("Bytecode table count exceeds the decoder limit")
            }
            val stride = if (modern) 12 else 16
            val sections = Sections(debugOffset)
            sections.take(functions, stride)
            val kindOffset = sections.take(kinds, 4)
            sections.take(identifiers, 4)
            val stringTable = sections.take(strings, 4)
            val overflowTable = sections.take(overflow, 8)
            val storageBytes = field(60)
            val storage = sections.take(storageBytes)
            sections.take(field(80))
            sections.take(field(84))
            sections.take(field(88), if (modern) 8 else 1)
            val bigInts = field(64)
            sections.take(bigInts, 8)
            sections.take(field(68))
            sections.take(field(72), 8)
            sections.take(field(76))
            sections.take(field(if (modern) 100 else 96), 8)
            sections.take(field(if (modern) 104 else 100), 8)

            var countedStrings = 0L
            var countedIdentifiers = 0L
            repeat(kinds.toInt()) { index ->
                if (index % 256 == 0) reader.checkpoint()
                val kind = field(kindOffset + index * 4)
                val count = kind and 0x7fff_ffff
                if (count == 0L) malformedHermes("Invalid string kind count")
                countedStrings += count
                if (kind and 0x8000_0000 != 0L) countedIdentifiers += count
            }
            if (countedStrings != strings || countedIdentifiers != identifiers) {
                malformedHermes("Invalid string kind table")
            }
            reader.verifyFooter(footer)
            return HermesFormat(
                version.toInt(), functions.toInt(), stride, strings.toInt(), stringTable, overflow.toInt(),
                overflowTable, storage, storageBytes.toInt(), bigInts.toInt(),
                if (modern) field(92).also {
                    if (it > fileBytes) malformedHermes("Invalid string switch count")
                }.toInt() else 0, sections.position.toInt(), debug, debugBytes,
            )
        }
    }

    private class Sections(private val end: Long) {
        var position = HEADER_BYTES.toLong()
            private set

        fun take(count: Long, stride: Int = 1): Int {
            val start = (position + 3) and -4L
            position = start + count * stride
            if (position > end) malformedHermes("Bytecode table outside the payload")
            return start.toInt()
        }
    }
}

internal data class HermesFunctionHeader(
    val offset: Long,
    val byteLength: Long,
    val nameIndex: Long,
    val infoStart: Int,
    val extraStart: Int,
    val flags: Int,
) {
    val hasExceptions: Boolean get() = flags and FLAG_EXCEPTIONS != 0
    val hasDebug: Boolean get() = flags and FLAG_DEBUG != 0
}

private const val FLAG_EXCEPTIONS = 1 shl 3
private const val FLAG_DEBUG = 1 shl 4
private const val FLAG_OVERFLOW = 1 shl 5
