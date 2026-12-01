package com.njlabs.showjava.inspection

import java.io.IOException

internal data class ResourceConfiguration(val sdk: Int, val other: Boolean) {
    val description: String get() = when {
        other && sdk > 0 -> "Device-qualified resources on API " + sdk + "+"
        other -> "Device-qualified resources"
        sdk > 0 -> "API " + sdk + "+ resources"
        else -> "Default resources"
    }
}

internal data class ApkResourceValue(val value: ApkValue?, val configuration: ResourceConfiguration)

internal fun lookupApkResource(
    bytes: ByteArray,
    id: Long,
    checkpoint: () -> Unit,
): List<ApkResourceValue> {
    val table = bytes.chunk(0, bytes.size)
    if (table.type != 0x0002 || table.header < 12 || table.end != bytes.size) throw IOException("Invalid resource table")
    val packageId = (id shr 24).toInt() and 0xff
    val typeId = (id shr 16).toInt() and 0xff
    val entryId = id.toInt() and 0xffff
    var strings: AndroidStringPool? = null
    val result = mutableListOf<ApkResourceValue>()
    var start = table.header
    while (start < table.end) {
        checkpoint()
        val child = bytes.chunk(start, table.end)
        when (child.type) {
            0x0001 -> if (strings == null) strings = AndroidStringPool(bytes, child)
            0x0200 -> {
                if (child.header < 284) throw IOException("Invalid resource package")
                if (bytes.u32(child.offset + 8) == packageId.toLong()) {
                    val pool = strings ?: throw IOException("Missing table string pool")
                    val typeIdOffset = if (child.header >= 288) bytes.u32(child.offset + 284) else 0
                    var itemStart = child.offset + child.header
                    while (itemStart < child.end) {
                        checkpoint()
                        val item = bytes.chunk(itemStart, child.end)
                        if (item.type == 0x0201) {
                            if (item.header < 24) throw IOException("Invalid resource type")
                            val actual = bytes[item.offset + 8].toInt() and 0xff
                            if (actual + typeIdOffset == typeId.toLong()) {
                                parseTypeValue(bytes, item, entryId, pool)?.let(result::add)
                                if (result.size > 48) throw InspectionLimitException("Resource variants exceed the scan limit")
                            }
                        }
                        itemStart = item.end
                    }
                }
            }
        }
        start = child.end
    }
    return result
}

private fun parseTypeValue(
    bytes: ByteArray,
    chunk: AndroidChunk,
    entryId: Int,
    strings: AndroidStringPool,
): ApkResourceValue? {
    val configOffset = chunk.offset + 20
    val configSize = bytes.u32(configOffset)
    if (configSize !in 4L..(chunk.header - 20).toLong()) throw IOException("Invalid resource configuration")
    val flags = bytes[chunk.offset + 9].toInt() and 0xff
    val count = bytes.u32(chunk.offset + 12)
    val valuesOffset = bytes.u32(chunk.offset + 16)
    val offsets = chunk.offset + chunk.header
    val width = if (flags and 0x01 != 0 || flags and 0x02 == 0) 4 else 2
    if (count > 65_536 || valuesOffset < chunk.header + width * count || valuesOffset > chunk.end - chunk.offset) {
        throw IOException("Invalid resource type offsets")
    }
    val entryOffset = when {
        flags and 0x01 != 0 -> sparseOffset(bytes, offsets, count.toInt(), entryId) ?: return null
        entryId >= count -> return null
        flags and 0x02 != 0 -> bytes.u16(offsets + 2 * entryId).takeIf { it != 0xffff }?.times(4L) ?: return null
        else -> bytes.u32(offsets + 4 * entryId).takeIf { it != 0xffffffffL } ?: return null
    }
    if (entryOffset > chunk.end - chunk.offset - valuesOffset - 8) throw IOException("Invalid resource value offset")
    val entry = chunk.offset + valuesOffset.toInt() + entryOffset.toInt()
    val entryFlags = bytes.u16(entry + 2)
    val sdk = if (configSize >= 28) bytes.u16(configOffset + 24) else 0
    val other = (4 until configSize.toInt()).any { it !in 24..25 && bytes[configOffset + it] != 0.toByte() }
    val config = ResourceConfiguration(sdk, other)
    if (entryFlags and 0x01 != 0) return ApkResourceValue(null, config)
    val type: Int
    val data: Long
    if (entryFlags and 0x08 != 0) {
        type = entryFlags shr 8
        data = bytes.u32(entry + 4)
    } else {
        val headerSize = bytes.u16(entry)
        if (headerSize < 8) throw IOException("Invalid resource value header")
        val valueStart = entry + headerSize
        chunk.requireRange(valueStart, 8)
        if (bytes.u16(valueStart) != 8) throw IOException("Invalid resource value length")
        type = bytes[valueStart + 3].toInt() and 0xff
        data = bytes.u32(valueStart + 4)
    }
    val value = when (type) {
        0x01 -> ApkValue("@0x" + data.toString(16).padStart(8, '0'), data)
        0x03 -> ApkValue(strings.get(data))
        0x12 -> ApkValue((data != 0L).toString())
        else -> null
    }
    return ApkResourceValue(value, config)
}

private fun sparseOffset(bytes: ByteArray, start: Int, count: Int, id: Int): Long? {
    var low = 0
    var high = count - 1
    while (low <= high) {
        val index = (low + high) / 2
        val offset = start + index * 4
        val key = bytes.u16(offset)
        if (key == id) return bytes.u16(offset + 2) * 4L
        if (key < id) low = index + 1 else high = index - 1
    }
    return null
}
