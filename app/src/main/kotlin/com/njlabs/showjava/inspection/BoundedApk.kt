package com.njlabs.showjava.inspection

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.CRC32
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
        if (!indexedFiles.add(file)) return
        entries += count
        directoryBytes += size
        if (entries > 100_000 || directoryBytes > 32L * 1024 * 1024) {
            throw InspectionLimitException("APK set archive index exceeds the scan limit")
        }
    }

    fun inflate(count: Int) {
        inflatedBytes += count
        if (inflatedBytes > inflatedLimit) throw InspectionLimitException("APK set inflated bytes exceed the scan limit")
    }
}

internal class BoundedApk private constructor(
    private val zip: ZipFile,
    private val entries: Map<String, ZipEntry>,
    val duplicates: Set<String>,
    private val budget: ApkArchiveBudget,
    private val checkpoint: () -> Unit,
) : Closeable {
    val names: List<String> get() = entries.keys.toList()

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
            zip.getInputStream(entry).use { stream ->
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
        zip.getInputStream(entry).use { stream ->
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

    override fun close() = zip.close()

    companion object {
        fun open(
            file: File,
            budget: ApkArchiveBudget = ApkArchiveBudget(),
            checkpoint: () -> Unit = {},
        ): BoundedApk {
            val end = readDirectory(file, checkpoint)
            budget.index(file, end.count, end.bytes)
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
                    if (entry.name.length > 4096) throw InspectionLimitException("Archive entry path exceeds the scan limit")
                    if (entries.putIfAbsent(entry.name, entry) != null) duplicates += entry.name
                }
                if (count != end.count) throw IOException("Archive entry count disagrees with directory")
                return BoundedApk(zip, entries, duplicates, budget, checkpoint)
            } catch (error: Throwable) {
                zip.close()
                throw error
            }
        }
    }
}

private data class CentralDirectory(val bytes: Long, val count: Int)

private fun readDirectory(file: File, checkpoint: () -> Unit): CentralDirectory = RandomAccessFile(file, "r").use { input ->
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
    val header = ByteArray(46)
    var offset = start
    repeat(count) {
        checkpoint()
        if (offset > start + size - header.size) throw IOException("Truncated ZIP central directory")
        input.seek(offset)
        input.readFully(header)
        if (header.u32(0) != 0x02014b50L || header.u32(42) >= start) {
            throw IOException("Invalid ZIP central directory entry")
        }
        offset += header.size + header.u16(28) + header.u16(30) + header.u16(32)
    }
    if (offset != start + size) throw IOException("ZIP central directory has trailing records")
    CentralDirectory(size, count)
}

internal fun ByteArray.u16(offset: Int): Int =
    (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)

internal fun ByteArray.u32(offset: Int): Long =
    u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)
