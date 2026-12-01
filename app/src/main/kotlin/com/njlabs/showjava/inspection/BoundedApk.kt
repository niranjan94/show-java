package com.njlabs.showjava.inspection

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.CharacterCodingException
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal class ApkArchiveBudget(
    private val inflatedLimit: Long = 48L * 1024 * 1024,
) {
    private var entries = 0
    private var directoryBytes = 0L
    private var inflatedBytes = 0L
    private val indexedFiles = mutableSetOf<File>()

    fun index(file: File, count: Int, size: Long) {
        if (file in indexedFiles) return
        if (entries + count > 100_000 || directoryBytes + size > 32L * 1024 * 1024) {
            throw InspectionLimitException("APK set archive index exceeds the scan limit")
        }
        indexedFiles.add(file)
        entries += count
        directoryBytes += size
    }

    fun inflate(count: Int) {
        inflatedBytes += count
        if (inflatedBytes > inflatedLimit) throw InspectionLimitException("APK set inflated bytes exceed the scan limit")
    }
}

internal class BoundedApk private constructor(
    private val source: Closeable,
    private val openStream: (ZipEntry) -> InputStream,
    private val entries: Map<String, ZipEntry>,
    val duplicates: Set<String>,
    val invalidNames: Int,
    private val budget: ApkArchiveBudget,
    private val checkpoint: () -> Unit,
) : Closeable {
    val names: List<String> get() = entries.keys.toList()

    fun fileSize(path: String): Long? = entries[path]?.takeUnless { it.isDirectory }?.size

    fun compressedSize(path: String): Long? = entries[path]?.compressedSize?.takeIf { it >= 0 }

    fun readSlice(path: String, offset: Long, limit: Int): ByteArray {
        val entry = fileEntry(path)
        require(offset in 0..entry.size && limit >= 0)
        val bytes = ByteArray(minOf(entry.size - offset, limit.toLong()).toInt())
        openStream(entry).use { stream ->
            val discard = ByteArray(minOf(offset, 64L * 1024).toInt())
            var skipped = 0L
            while (skipped < offset) {
                checkpoint()
                val count = stream.read(discard, 0, minOf(offset - skipped, discard.size.toLong()).toInt())
                if (count <= 0) throw IOException("Truncated archive entry")
                budget.inflate(count)
                skipped += count
            }
            var read = 0
            while (read < bytes.size) {
                checkpoint()
                val count = stream.read(bytes, read, bytes.size - read)
                if (count <= 0) throw IOException("Truncated archive entry")
                budget.inflate(count)
                read += count
            }
        }
        return bytes
    }

    fun copyEntry(path: String, output: OutputStream, limit: Long): Long {
        val entry = fileEntry(path)
        if (entry.size > limit) throw InspectionLimitException("Archive entry exceeds the output limit")
        val checksum = CRC32()
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        openStream(entry).use { stream ->
            while (true) {
                checkpoint()
                val count = stream.read(buffer, 0, minOf(entry.size - size + 1, buffer.size.toLong()).toInt())
                if (count < 0) break
                budget.inflate(count)
                size += count
                if (count == 0 || size > entry.size) throw IOException("Invalid archive entry length")
                checksum.update(buffer, 0, count)
                output.write(buffer, 0, count)
            }
        }
        if (size != entry.size || checksum.value != entry.crc) throw IOException("Invalid archive entry contents")
        return size
    }

    private fun fileEntry(path: String): ZipEntry {
        if (path in duplicates) throw IOException("Duplicate archive entry")
        val entry = entries[path] ?: throw IOException("Missing archive entry")
        if (entry.isDirectory || entry.size < 0) throw IOException("Invalid archive entry")
        return entry
    }

    fun validateLegacySigningEntries(consume: (Int) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        for ((name, entry) in entries) {
            if (entry.isDirectory) continue
            if (entry.size < 0) throw IOException("Invalid signed ZIP entry size")
            if (name.startsWith("META-INF/", ignoreCase = true) && entry.size > 2L * 1024 * 1024) {
                throw InspectionLimitException("Legacy signature metadata exceeds the scan limit")
            }
            val checksum = CRC32()
            var remaining = entry.size
            openStream(entry).use { stream ->
                while (true) {
                    checkpoint()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    consume(count)
                    if (count == 0 || count > remaining) throw IOException("Invalid signed ZIP entry length")
                    remaining -= count
                    checksum.update(buffer, 0, count)
                }
            }
            if (remaining != 0L || checksum.value != entry.crc) throw IOException("Invalid signed ZIP entry contents")
        }
    }

    fun read(path: String, limit: Int): ByteArray? {
        if (path in duplicates) throw IOException("Duplicate archive entry")
        val entry = entries[path] ?: return null
        if (entry.isDirectory || entry.size < 0) throw IOException("Invalid archive entry")
        if (entry.size > limit) throw InspectionLimitException("Archive entry exceeds the scan limit")
        val result = ByteArray(entry.size.toInt())
        val checksum = CRC32()
        openStream(entry).use { stream ->
            var offset = 0
            while (offset < result.size) {
                checkpoint()
                val count = stream.read(result, offset, minOf(result.size - offset, 64 * 1024))
                if (count <= 0) throw IOException("Truncated archive entry")
                budget.inflate(count)
                checksum.update(result, offset, count)
                offset += count
            }
            if (stream.read() != -1 || checksum.value != entry.crc) throw IOException("Invalid archive entry contents")
        }
        return result
    }

    override fun close() = source.close()

    companion object {
        fun open(
            file: File,
            budget: ApkArchiveBudget = ApkArchiveBudget(),
            checkpoint: () -> Unit = {},
        ): BoundedApk {
            val end = RandomAccessFile(file, "r").use { input ->
                readDirectory(input).also { directory ->
                    walkDirectory(input, directory, checkpoint) { header ->
                        if (header.u32(42) >= directory.start) throw IOException("Invalid ZIP central directory entry")
                    }
                    budget.index(file, directory.count, directory.bytes)
                }
            }
            val zip = ZipFile(file)
            try {
                val entries = linkedMapOf<String, ZipEntry>()
                val duplicates = linkedSetOf<String>()
                var count = 0
                val members = zip.entries()
                while (members.hasMoreElements()) {
                    checkpoint()
                    if (++count > end.count) throw IOException("Archive entry count disagrees with directory")
                    val entry = members.nextElement()
                    if (entry.name.length > 4096) {
                        throw InspectionLimitException("Archive entry path exceeds the scan limit")
                    }
                    if (entries.putIfAbsent(entry.name, entry) != null) duplicates += entry.name
                }
                if (count != end.count) throw IOException("Archive entry count disagrees with directory")
                return BoundedApk(zip, zip::getInputStream, entries, duplicates, 0, budget, checkpoint)
            } catch (error: Throwable) {
                zip.close()
                throw error
            }
        }

        fun openHybrid(file: File, budget: ApkArchiveBudget, checkpoint: () -> Unit): BoundedApk {
            val input = RandomAccessFile(file, "r")
            try {
                val directory = readDirectory(input)
                budget.index(file, directory.count, directory.bytes)
                val entries = linkedMapOf<String, ZipEntry>()
                val duplicates = linkedSetOf<String>()
                var unsafePaths = 0
                walkDirectory(input, directory, checkpoint) { header ->
                    val length = header.u16(28)
                    val name = if (length in 1..16_384) {
                        try {
                            ByteArray(length).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
                        } catch (_: CharacterCodingException) {
                            null
                        }
                    } else null
                    if (name == null || name.length > 4096) {
                        unsafePaths++
                    } else {
                        val entry = CentralEntry(name, header)
                        if (entries.putIfAbsent(name, entry) != null) duplicates += name
                    }
                }
                // Android's ZipFile can reject the archive before unsafe paths and duplicates can be skipped.
                return BoundedApk(input, { (it as CentralEntry).open(input, directory.start, checkpoint) }, entries, duplicates,
                    unsafePaths, budget, checkpoint)
            } catch (error: Throwable) {
                input.close()
                throw error
            }
        }
    }
}

private data class CentralDirectory(val start: Long, val bytes: Long, val count: Int)

private fun readDirectory(input: RandomAccessFile): CentralDirectory {
    val endBytes = ByteArray(minOf(input.length(), 65_557).toInt())
    input.seek(input.length() - endBytes.size)
    input.readFully(endBytes)
    val end = (endBytes.size - 22 downTo 0).firstOrNull { offset ->
        endBytes.u32(offset) == 0x06054b50L && offset + 22 + endBytes.u16(offset + 20) == endBytes.size
    } ?: throw IOException("Missing ZIP end record")
    val count = endBytes.u16(end + 10)
    val size = endBytes.u32(end + 12)
    val start = endBytes.u32(end + 16)
    if (endBytes.u16(end + 4) != 0 || endBytes.u16(end + 6) != 0 || endBytes.u16(end + 8) != count) {
        throw IOException("Multipart ZIP archive is unsupported")
    }
    if (count > 50_000 || size > 16L * 1024 * 1024) {
        throw InspectionLimitException("APK archive index exceeds the scan limit")
    }
    if (size < 46L * count || start + size != input.length() - endBytes.size + end) {
        throw IOException("Invalid ZIP central directory")
    }
    return CentralDirectory(start, size, count)
}

private inline fun walkDirectory(
    input: RandomAccessFile,
    directory: CentralDirectory,
    checkpoint: () -> Unit,
    visit: (ByteArray) -> Unit,
) {
    val header = ByteArray(46)
    val end = directory.start + directory.bytes
    var offset = directory.start
    repeat(directory.count) {
        checkpoint()
        if (offset > end - header.size) throw IOException("Truncated ZIP central directory")
        input.seek(offset)
        input.readFully(header)
        if (header.u32(0) != 0x02014b50L) throw IOException("Invalid ZIP central directory entry")
        offset += header.size + header.u16(28) + header.u16(30) + header.u16(32)
        if (offset > end) throw IOException("Truncated ZIP central directory entry")
        visit(header)
    }
    if (offset != end) throw IOException("ZIP central directory has trailing records")
}

private class CentralEntry(name: String, header: ByteArray) : ZipEntry(name) {
    private val flags = header.u16(8)
    private val compression = header.u16(10)
    private val disk = header.u16(34)
    private val localOffset = header.u32(42)

    init {
        crc = header.u32(16)
        compressedSize = header.u32(20)
        size = header.u32(24)
    }

    fun open(input: RandomAccessFile, centralStart: Long, checkpoint: () -> Unit): InputStream {
        val header = ByteArray(30)
        if (disk != 0 || flags and 0x2041 != 0 || localOffset > centralStart - header.size ||
            (compression != STORED && compression != DEFLATED) ||
            size == 0xffff_ffffL || compressedSize == 0xffff_ffffL
        ) throw IOException("Unsupported ZIP entry")
        input.seek(localOffset)
        input.readFully(header)
        val nameBytes = name.encodeToByteArray()
        val dataOffset = localOffset + header.size + header.u16(26) + header.u16(28)
        if (header.u32(0) != 0x04034b50L || header.u16(6) != flags || header.u16(8) != compression ||
            header.u16(26) != nameBytes.size || dataOffset > centralStart ||
            compressedSize > centralStart - dataOffset || compression == STORED && size != compressedSize
        ) throw IOException("Invalid ZIP local header")
        val localName = ByteArray(nameBytes.size).also(input::readFully)
        if (!localName.contentEquals(nameBytes)) throw IOException("ZIP local name disagrees with directory")
        val stream = ZipEntryBytes(input, dataOffset, compressedSize, compression == DEFLATED, checkpoint)
        if (compression == STORED) return stream
        val inflater = Inflater(true)
        return object : InflaterInputStream(stream, inflater, 8192) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    inflater.end()
                }
            }
        }
    }
}

private class ZipEntryBytes(
    private val input: RandomAccessFile,
    offset: Long,
    length: Long,
    private var padDeflate: Boolean,
    private val checkpoint: () -> Unit,
) : InputStream() {
    private var position = offset
    private val end = offset + length
    private val oneByte = ByteArray(1)

    override fun read(): Int = if (read(oneByte, 0, 1) < 0) -1 else oneByte[0].toInt() and 0xff

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        checkpoint()
        if (position == end) {
            if (!padDeflate) return -1
            // The raw inflater requires one padding byte beyond the compressed data.
            padDeflate = false
            buffer[offset] = 0
            return 1
        }
        input.seek(position)
        val count = input.read(buffer, offset, minOf(length.toLong(), end - position).toInt())
        if (count <= 0) throw EOFException("Truncated ZIP entry")
        position += count
        return count
    }
}

internal fun ByteArray.u16(offset: Int): Int =
    (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)

internal fun ByteArray.u32(offset: Int): Long =
    u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)
