package com.njlabs.showjava.hybrid

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.charset.CharacterCodingException
import java.util.Base64

internal const val HYBRID_MAP_BYTES = 16 * 1024 * 1024
internal const val HYBRID_MAP_TAIL_BYTES = 1024 * 1024

internal enum class HybridMapFailure { MALFORMED, LIMIT, UNSUPPORTED }

internal class HybridMapException(val reason: HybridMapFailure, cause: Throwable? = null) : IOException(reason.name, cause)

internal data class HybridMapSource(
    val ordinal: Int,
    val name: String?,
    val text: String?,
    val sectionOrdinals: List<Int>,
    val sourceRoot: String?,
)

internal data class HybridSourceMap(val generatedFile: String?, val sources: List<HybridMapSource>)

internal object HybridSourceMaps {
    private const val MAX_JSON_DEPTH = 32
    private const val MAX_JSON_VALUES = 200_000
    private const val MAX_SOURCES = 10_000
    private const val MAX_SECTIONS = 256
    private const val MAX_SECTION_DEPTH = 4
    private const val MAX_NAME_LENGTH = 4096
    private const val MAX_ARCHIVE_DEPTH = 64
    private val number = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
    private val annotation = Regex("""^[#@][ \t]*sourceMappingURL[ \t]*=[ \t]*""")

    fun parse(bytes: ByteArray, checkpoint: () -> Unit = {}): HybridSourceMap {
        if (bytes.size > HYBRID_MAP_BYTES) mapLimit()
        checkpoint()
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        } catch (error: CharacterCodingException) {
            throw HybridMapException(HybridMapFailure.MALFORMED, error)
        }
        checkJsonBudget(text, checkpoint)
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject ?: malformedMap()
        } catch (error: SerializationException) {
            throw HybridMapException(HybridMapFailure.MALFORMED, error)
        }
        val reader = MapReader(checkpoint)
        reader.read(root, emptyList())
        return HybridSourceMap(root.metadata("file"), reader.sources.toList())
    }

    fun reference(generatedTail: String): String? {
        if (generatedTail.length > HYBRID_MAP_TAIL_BYTES) mapLimit()
        var end = generatedTail.length
        while (end > 0 && generatedTail[end - 1].isWhitespace()) end--
        if (end >= 2 && generatedTail.regionMatches(end - 2, "*/", 0, 2)) {
            val first = generatedTail.lastIndexOf("/*", end - 4)
            if (first >= 0) {
                val comment = generatedTail.substring(first + 2, end - 2).trimEnd()
                if (comment.any { it in "'\"`" } || "*/" in comment) return null
                return annotationValue(comment)
            }
        }

        while (end > 0) {
            var start = end
            while (start > 0 && !generatedTail[start - 1].isMapLineBreak()) start--
            var commentStart = start
            while (commentStart < end && generatedTail[commentStart].isWhitespace()) commentStart++
            if (commentStart + 2 > end || !generatedTail.regionMatches(commentStart, "//", 0, 2)) return null
            val comment = generatedTail.substring(commentStart + 2, end)
            if (comment.any { it in "'\"`" } || "*/" in comment) return null
            annotationValue(comment)?.let { return it }
            end = start
            while (end > 0 && generatedTail[end - 1].isWhitespace()) end--
        }
        return null
    }

    private fun annotationValue(comment: String): String? {
        val marker = annotation.find(comment) ?: return null
        return comment.substring(marker.range.last + 1).trimEnd()
            .takeIf { value -> value.isNotEmpty() && value.none { it.isWhitespace() || it.isISOControl() } }
    }

    fun packagedPath(bundlePath: String, reference: String): String? {
        if (reference.length !in 1..MAX_NAME_LENGTH || '\\' in reference) return null
        val uri = try {
            URI(reference)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.scheme != null || uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val rawPath = uri.rawPath ?: return null
        if (rawPath.isEmpty() || rawPath.startsWith('/') || rawPath.endsWith('/')) return null
        val lastPart = rawPath.substringAfterLast('/')
        if (lastPart == "." || lastPart == "..") return null
        val parts = bundlePath.substringBeforeLast('/', "").split('/').filter(String::isNotEmpty).toMutableList()
        if (parts.any { !isPathPart(it) }) return null
        for (rawPart in rawPath.split('/')) {
            when (rawPart) {
                "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
                else -> {
                    val decoded = URI.create("./$rawPart").path.removePrefix("./")
                    if ('\uFFFD' in decoded || !isPathPart(decoded)) return null
                    parts += decoded
                }
            }
            if (parts.size > MAX_ARCHIVE_DEPTH) return null
        }
        return parts.joinToString("/").takeIf { it.isNotEmpty() && it.length <= MAX_NAME_LENGTH }
    }

    fun inlineBytes(reference: String, checkpoint: () -> Unit = {}): ByteArray? {
        if (!reference.startsWith("data:", ignoreCase = true)) return null
        if (reference.length > HYBRID_MAP_TAIL_BYTES) mapLimit()
        val comma = reference.indexOf(',')
        if (comma !in 5..128) malformedMap()
        val fields = reference.substring(5, comma).lowercase().split(';')
        if (fields.first() != "application/json") return null
        val parameters = fields.drop(1)
        val base64 = parameters.lastOrNull() == "base64"
        if (parameters.dropLast(if (base64) 1 else 0).any { it != "charset=utf-8" }) return null

        val output = ByteArrayOutputStream(reference.length - comma - 1)
        var index = comma + 1
        var checkedAt = index
        while (index < reference.length) {
            if (index - checkedAt >= 4096) {
                checkpoint()
                checkedAt = index
            }
            val current = reference[index++]
            if (current == '%') {
                if (index + 2 > reference.length) malformedMap()
                val high = reference[index++].digitToIntOrNull(16) ?: malformedMap()
                val low = reference[index++].digitToIntOrNull(16) ?: malformedMap()
                output.write((high shl 4) or low)
            } else {
                if (current.code !in 0x21..0x7e || current == '#') malformedMap()
                output.write(current.code)
            }
        }
        checkpoint()
        val bytes = output.toByteArray()
        return if (base64) {
            try {
                Base64.getDecoder().decode(bytes)
            } catch (error: IllegalArgumentException) {
                throw HybridMapException(HybridMapFailure.MALFORMED, error)
            }
        } else bytes
    }

    private fun isPathPart(value: String): Boolean =
        value.isNotEmpty() && value != "." && value != ".." &&
            value.none { it == '/' || it == '\\' || it.isISOControl() || it.category == CharCategory.FORMAT }

    private fun checkJsonBudget(text: String, checkpoint: () -> Unit) {
        var depth = 0
        var values = 0
        var index = 0
        var checkedAt = 0
        while (index < text.length) {
            if (index - checkedAt >= 4096) {
                checkpoint()
                checkedAt = index
            }
            when (text[index++]) {
                '{', '[' -> {
                    if (++depth > MAX_JSON_DEPTH || ++values > MAX_JSON_VALUES) mapLimit()
                }
                '}', ']' -> if (--depth < 0) malformedMap()
                ' ', '\t', '\r', '\n', ',', ':' -> Unit
                '"' -> {
                    if (++values > MAX_JSON_VALUES) mapLimit()
                    while (true) {
                        if (index == text.length) malformedMap()
                        if (index - checkedAt >= 4096) {
                            checkpoint()
                            checkedAt = index
                        }
                        val current = text[index++]
                        if (current == '"') break
                        if (current == '\\') {
                            if (index == text.length) malformedMap()
                            index++
                        } else if (current.code < 0x20) malformedMap()
                    }
                }
                else -> {
                    if (++values > MAX_JSON_VALUES) mapLimit()
                    val start = index - 1
                    while (index < text.length && text[index] !in ",}]: \r\n\t") {
                        if (index - start >= 128) mapLimit()
                        index++
                    }
                    val literal = text.substring(start, index)
                    if (literal != "true" && literal != "false" && literal != "null" && !number.matches(literal)) malformedMap()
                }
            }
        }
        if (depth != 0) malformedMap()
        checkpoint()
    }

    private class MapReader(private val checkpoint: () -> Unit) {
        val sources = mutableListOf<HybridMapSource>()
        private var sections = 0
        private var extractedBytes = 0L

        fun read(map: JsonObject, path: List<Int>): MapPosition? {
            checkpoint()
            val version = map["version"] as? JsonPrimitive ?: malformedMap()
            if (version.isString) malformedMap()
            val versionNumber = version.content.toDoubleOrNull() ?: malformedMap()
            if (versionNumber != 3.0) throw HybridMapException(HybridMapFailure.UNSUPPORTED)
            val sectionField = map["sections"]
            if (sectionField != null) return readSections(sectionField, path)

            val entries = map["sources"] as? JsonArray ?: malformedMap()
            val content = map["sourcesContent"].nullableArray()
            if (entries.size > MAX_SOURCES - sources.size || (content?.size ?: 0) > MAX_SOURCES) mapLimit()
            val sourceRoot = map.metadata("sourceRoot")
            entries.forEachIndexed { index, name ->
                checkpoint()
                val label = name.nullableText()
                if ((label?.length ?: 0) > MAX_NAME_LENGTH) mapLimit()
                val embedded = content?.getOrNull(index).nullableText()
                if (embedded != null) {
                    extractedBytes += embedded.utf8Length(checkpoint)
                    if (extractedBytes > HYBRID_MAP_BYTES) mapLimit()
                }
                sources += HybridMapSource(sources.size, label, embedded, path, sourceRoot)
            }
            return mappingEnd(map["mappings"].nullableText() ?: malformedMap(), checkpoint)
        }

        private fun readSections(field: JsonElement, path: List<Int>): MapPosition? {
            val entries = field as? JsonArray ?: malformedMap()
            if (path.size >= MAX_SECTION_DEPTH || entries.size > MAX_SECTIONS - sections) mapLimit()
            sections += entries.size
            var previousOffset: MapPosition? = null
            var end: MapPosition? = null
            entries.forEachIndexed { index, value ->
                checkpoint()
                val section = value as? JsonObject ?: malformedMap()
                val offset = section["offset"] as? JsonObject ?: malformedMap()
                val position = MapPosition(offset.coordinate("line"), offset.coordinate("column"))
                if (previousOffset?.let { position <= it } == true || end?.let { position <= it } == true) malformedMap()
                if ("url" in section) throw HybridMapException(HybridMapFailure.UNSUPPORTED)
                val child = section["map"] as? JsonObject ?: malformedMap()
                val childEnd = read(child, path + index)
                if (childEnd != null) {
                    val line = position.line.toLong() + childEnd.line
                    val column = (if (childEnd.line == 0) position.column.toLong() else 0L) + childEnd.column
                    if (line > Int.MAX_VALUE || column > Int.MAX_VALUE) malformedMap()
                    end = MapPosition(line.toInt(), column.toInt())
                }
                previousOffset = position
            }
            return end
        }
    }

    private data class MapPosition(val line: Int, val column: Int) : Comparable<MapPosition> {
        override fun compareTo(other: MapPosition): Int =
            if (line == other.line) column.compareTo(other.column) else line.compareTo(other.line)
    }

    private fun mappingEnd(mappings: String, checkpoint: () -> Unit): MapPosition? {
        var line = 0
        var column = 0L
        var segmentFields = 0
        var continuation = 0
        var value = 0L
        var endLine = -1
        var endColumn = 0
        var afterComma = false
        fun finishSegment() {
            if (continuation != 0 || segmentFields != 1 && segmentFields != 4 && segmentFields != 5) malformedMap()
            if (line != endLine || column > endColumn) {
                endLine = line
                endColumn = column.toInt()
            }
            segmentFields = 0
        }
        mappings.forEachIndexed { index, character ->
            if (index % 4096 == 0) checkpoint()
            when (character) {
                ',' -> {
                    finishSegment()
                    afterComma = true
                }
                ';' -> {
                    if (afterComma) malformedMap()
                    if (segmentFields > 0 || continuation > 0) finishSegment()
                    column = 0
                    line++
                }
                else -> {
                    afterComma = false
                    val digit = when (character) {
                        in 'A'..'Z' -> character - 'A'
                        in 'a'..'z' -> character - 'a' + 26
                        in '0'..'9' -> character - '0' + 52
                        '+' -> 62
                        '/' -> 63
                        else -> malformedMap()
                    }
                    value = value or ((digit and 31).toLong() shl continuation)
                    if (value >= 0x1_0000_0000L) malformedMap()
                    if (digit >= 32) {
                        continuation += 5
                        if (continuation >= 32) malformedMap()
                    } else {
                        if (++segmentFields > 5) malformedMap()
                        if (segmentFields == 1) {
                            val magnitude = value / 2
                            val delta = if (value % 2 == 0L) magnitude
                                else if (magnitude == 0L) Int.MIN_VALUE.toLong() else -magnitude
                            column += delta
                            if (column !in 0..Int.MAX_VALUE.toLong()) malformedMap()
                        }
                        continuation = 0
                        value = 0
                    }
                }
            }
        }
        if (afterComma) malformedMap()
        if (segmentFields > 0 || continuation > 0) finishSegment()
        return if (endLine >= 0) MapPosition(endLine, endColumn) else null
    }
}

private fun JsonObject.metadata(key: String): String? =
    this[key].nullableText()?.also { if (it.length > 4096) mapLimit() }

private fun JsonObject.coordinate(key: String): Int {
    val value = this[key] as? JsonPrimitive ?: malformedMap()
    if (value.isString) malformedMap()
    return value.content.toIntOrNull()?.takeIf { it >= 0 } ?: malformedMap()
}

private fun JsonElement?.nullableText(): String? {
    if (this == null || this === JsonNull) return null
    return (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: malformedMap()
}

private fun JsonElement?.nullableArray(): JsonArray? {
    if (this == null || this === JsonNull) return null
    return this as? JsonArray ?: malformedMap()
}

internal fun String.utf8Length(checkpoint: () -> Unit): Long {
    var size = 0L
    forEachIndexed { index, character ->
        if (index % 4096 == 0) checkpoint()
        size += when {
            character.code < 0x80 -> 1
            character.code < 0x800 -> 2
            character.isHighSurrogate() && getOrNull(index + 1)?.isLowSurrogate() == true -> 2
            character.isLowSurrogate() && getOrNull(index - 1)?.isHighSurrogate() == true -> 2
            else -> 3
        }
    }
    return size
}

private fun Char.isMapLineBreak() = this == '\r' || this == '\n' || this == '\u2028' || this == '\u2029'

private fun malformedMap(): Nothing = throw HybridMapException(HybridMapFailure.MALFORMED)

private fun mapLimit(): Nothing = throw HybridMapException(HybridMapFailure.LIMIT)
