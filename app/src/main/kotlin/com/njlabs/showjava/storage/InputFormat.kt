package com.njlabs.showjava.storage

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.Locale

internal enum class InputFormat(val extension: String, private vararg val mimeTypes: String) {
    APK("apk", "application/vnd.android.package-archive"),
    JAR("jar", "application/java-archive", "application/x-java-archive", "application/x-jar"),
    DEX("dex", "application/vnd.android.dex", "application/x-dex"),
    ODEX("odex", "application/vnd.android.odex", "application/x-odex");

    fun matches(file: File): Boolean = RandomAccessFile(file, "r").use { input ->
        val length = input.length()
        when (this) {
            APK, JAR -> input.hasZipHeaders(length, allowEmpty = this == JAR)
            DEX -> input.hasDexHeader(0, length)
            ODEX -> input.hasOdexHeader(length)
        }
    }

    companion object {
        fun fromName(name: String): InputFormat? {
            val extension = name.substringAfterLast('.', "")
            return entries.firstOrNull { it.extension.equals(extension, ignoreCase = true) }
        }

        fun fromMimeType(mimeType: String?): InputFormat? {
            val type = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            return entries.firstOrNull { type in it.mimeTypes }
        }
    }
}

private fun RandomAccessFile.hasZipHeaders(length: Long, allowEmpty: Boolean): Boolean {
    val footerLength = 22
    if (length < footerLength) return false
    val signature = readInt()
    val startsWithEntry = signature == 0x504b0304
    if (!startsWithEntry && !(allowEmpty && signature == 0x504b0506)) return false

    // The end record can be followed by at most 65,535 bytes of comment.
    val tail = ByteArray(minOf(length, footerLength + 65535L).toInt())
    seek(length - tail.size)
    readFully(tail)
    val footer = ByteBuffer.wrap(tail).order(LITTLE_ENDIAN)
    for (index in tail.size - footerLength downTo 0) {
        if (footer.getInt(index) != 0x06054b50) continue
        val commentSize = footer.getShort(index + 20).toInt() and 0xffff
        if (index + footerLength + commentSize != tail.size) continue

        val footerOffset = length - tail.size + index
        val directorySize = footer.getInt(index + 12).toLong() and 0xffffffffL
        val directoryOffset = footer.getInt(index + 16).toLong() and 0xffffffffL
        if (!startsWithEntry) return footerOffset == 0L && directorySize == 0L && directoryOffset == 0L
        if (directorySize == 0xffffffffL || directoryOffset == 0xffffffffL) {
            if (footerOffset < 20) continue
            seek(footerOffset - 20)
            if (readInt() == 0x504b0607) return true
        } else if (directorySize >= 46 && directoryOffset >= 30 && directoryOffset + directorySize <= footerOffset) {
            seek(directoryOffset)
            if (readInt() == 0x504b0102) return true
        }
    }
    return false
}

private fun RandomAccessFile.hasDexHeader(offset: Long, length: Long): Boolean {
    if (length < 112) return false
    seek(offset)
    if (readInt() != 0x6465780a || readVersion() == null) return false
    seek(offset + 32)
    val fileSize = readLittleEndianInt()
    val headerSize = readLittleEndianInt()
    val endianTag = readInt()
    return (headerSize == 112L || headerSize == 120L) && fileSize in headerSize..length &&
        endianTag == 0x78563412
}

private fun RandomAccessFile.hasOdexHeader(length: Long): Boolean {
    if (length < 40 || readInt() != 0x6465790a) return false
    val version = readVersion()
    if (version != "035" && version != "036") return false
    val dexOffset = readLittleEndianInt()
    val dexLength = readLittleEndianInt()
    return dexOffset >= 40 && dexOffset + dexLength <= length && hasDexHeader(dexOffset, dexLength)
}

private fun RandomAccessFile.readVersion(): String? {
    val digits = ByteArray(3)
    readFully(digits)
    if (readByte() != 0.toByte() || digits.any { it.toInt() !in '0'.code..'9'.code }) return null
    return digits.toString(Charsets.US_ASCII)
}

private fun RandomAccessFile.readLittleEndianInt(): Long =
    Integer.reverseBytes(readInt()).toLong() and 0xffffffffL
