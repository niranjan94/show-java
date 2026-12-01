package com.njlabs.showjava.inspection

import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private const val NO_INDEX = 0xffffffffL
private const val MAX_XML_DEPTH = 48
private const val MAX_XML_NODES = 24_000
private const val MAX_XML_ATTRIBUTES = 128

internal data class ApkValue(
    val text: String,
    val resourceId: Long? = null,
) {
    val isReference: Boolean get() = resourceId != null || text.startsWith('@') || text.startsWith('?')
    val boolean: Boolean? get() = if (isReference) null else text.toBooleanStrictOrNull()
    val integer: Int? get() = if (isReference) null else text.toIntOrNull() ?: text.removePrefix("0x")
        .takeIf { text.startsWith("0x") }?.toIntOrNull(16)
}

internal class ApkXmlNode(
    val name: String,
    val position: String,
    val attributes: Map<String, ApkValue>,
) {
    val children = mutableListOf<ApkXmlNode>()
    var text: String = ""

    operator fun get(name: String): ApkValue? = attributes[name]

    fun android(name: String): ApkValue? = attributes["android:" + name]
}

internal data class ApkXml(val root: ApkXmlNode, val binary: Boolean)

internal class ApkXmlBudget {
    private var nodes = 0
    private var attributes = 0
    private var characters = 0L

    fun record(position: String, values: Map<String, ApkValue>) {
        nodes++
        attributes += values.size
        characters += position.length + values.entries.sumOf { it.key.length.toLong() + it.value.text.length }
        if (nodes > 24_000 || attributes > 120_000 || characters > 6_000_000) {
            throw InspectionLimitException("Decoded XML exceeds the scan limit")
        }
    }
}

internal fun parseApkXml(bytes: ByteArray, checkpoint: () -> Unit, budget: ApkXmlBudget = ApkXmlBudget()): ApkXml {
    if (bytes.size >= 8 && bytes.u16(0) == 0x0003) return ApkXml(parseBinaryXml(bytes, checkpoint, budget), true)
    return ApkXml(parseTextXml(bytes, checkpoint, budget), false)
}

private fun parseBinaryXml(bytes: ByteArray, checkpoint: () -> Unit, budget: ApkXmlBudget): ApkXmlNode {
    val document = bytes.chunk(0, bytes.size)
    if (document.end != bytes.size) throw IOException("Trailing bytes after binary XML")
    val builder = XmlTreeBuilder(budget)
    var strings: AndroidStringPool? = null
    var start = document.offset + document.header
    while (start < document.end) {
        checkpoint()
        val chunk = bytes.chunk(start, document.end)
        when (chunk.type) {
            0x0001 -> {
                if (strings != null) throw IOException("Duplicate XML string pool")
                strings = AndroidStringPool(bytes, chunk)
            }
            0x0102 -> {
                val pool = strings ?: throw IOException("Missing XML string pool")
                val element = chunk.offset + chunk.header
                chunk.requireRange(element, 20)
                val name = pool.get(bytes.u32(element + 4))
                val attributesStart = bytes.u16(element + 8)
                val attributesSize = bytes.u16(element + 10)
                val count = bytes.u16(element + 12)
                if (count > MAX_XML_ATTRIBUTES) throw InspectionLimitException("XML attribute count exceeds the scan limit")
                if (attributesStart < 20 || attributesSize < 20) throw IOException("Invalid XML attribute layout")
                var attributeOffset = element + attributesStart
                chunk.requireRange(attributeOffset, attributesSize * count)
                val attributes = linkedMapOf<String, ApkValue>()
                repeat(count) {
                    val namespace = bytes.u32(attributeOffset).takeUnless { it == NO_INDEX }?.let(pool::get)
                    val key = qualifiedAttribute(namespace, pool.get(bytes.u32(attributeOffset + 4)))
                    val raw = bytes.u32(attributeOffset + 8)
                    if (bytes.u16(attributeOffset + 12) != 8) throw IOException("Invalid XML attribute value")
                    val type = bytes[attributeOffset + 15].toInt() and 0xff
                    val data = bytes.u32(attributeOffset + 16)
                    val value = when (type) {
                        0x01 -> ApkValue("@0x" + data.toString(16).padStart(8, '0'), data)
                        0x02, 0x07, 0x08 -> ApkValue("?0x" + data.toString(16).padStart(8, '0'))
                        0x03 -> ApkValue(pool.get(data))
                        0x10 -> ApkValue(data.toInt().toString())
                        0x11 -> ApkValue("0x" + data.toString(16))
                        0x12 -> ApkValue((data != 0L).toString())
                        else -> ApkValue(raw.takeUnless { it == NO_INDEX }?.let(pool::get) ?: "0x" + data.toString(16))
                    }
                    if (attributes.putIfAbsent(key, value) != null) throw IOException("Duplicate XML attribute")
                    attributeOffset += attributesSize
                }
                builder.start(name, attributes)
            }
            0x0103 -> {
                val element = chunk.offset + chunk.header
                chunk.requireRange(element, 8)
                val pool = strings ?: throw IOException("Missing XML string pool")
                builder.end(pool.get(bytes.u32(element + 4)))
            }
            0x0104 -> {
                val element = chunk.offset + chunk.header
                chunk.requireRange(element, 12)
                val pool = strings ?: throw IOException("Missing XML string pool")
                builder.addText(pool.get(bytes.u32(element)))
            }
            0x0180, 0x0100, 0x0101 -> Unit
            else -> throw IOException("Unsupported binary XML chunk")
        }
        start = chunk.end
    }
    return builder.finish()
}

private fun parseTextXml(bytes: ByteArray, checkpoint: () -> Unit, budget: ApkXmlBudget): ApkXmlNode {
    val content = bytes.decodeXmlString(0, bytes.size, utf8 = true).removePrefix("\uFEFF")
    if (content.contains("<!DOCTYPE", ignoreCase = true) || content.contains("<!ENTITY", ignoreCase = true)) {
        throw IOException("XML document types and entities are unsupported")
    }
    val builder = XmlTreeBuilder(budget)
    val handler = object : DefaultHandler() {
        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            checkpoint()
            if (attributes.length > MAX_XML_ATTRIBUTES) throw InspectionLimitException("XML attribute count exceeds the scan limit")
            val values = linkedMapOf<String, ApkValue>()
            for (index in 0 until attributes.length) {
                val name = qualifiedAttribute(attributes.getURI(index), attributes.getLocalName(index))
                val value = attributes.getValue(index)
                if (value.length > 8192) throw InspectionLimitException("XML attribute exceeds the scan limit")
                if (values.putIfAbsent(name, ApkValue(value)) != null) throw IOException("Duplicate XML attribute")
            }
            builder.start(localName.ifEmpty { qName }, values)
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            checkpoint()
            builder.end(localName.ifEmpty { qName })
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (length > 8192) throw InspectionLimitException("XML text exceeds the scan limit")
            builder.addText(String(ch, start, length))
        }

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw SAXException("External XML resolution is disabled")
    }
    try {
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        reader.contentHandler = handler
        reader.entityResolver = handler
        reader.errorHandler = handler
        reader.parse(InputSource(StringReader(content)))
    } catch (error: SAXException) {
        val cause = error.cause
        if (cause is IOException) throw cause
        if (cause is RuntimeException) throw cause
        throw IOException("Unable to parse XML", error)
    } catch (error: ParserConfigurationException) {
        throw IOException("Unable to configure XML parser", error)
    }
    return builder.finish()
}

private class XmlTreeBuilder(private val budget: ApkXmlBudget) {
    private val stack = mutableListOf<ApkXmlNode>()
    private var root: ApkXmlNode? = null
    private var count = 0

    fun start(name: String, attributes: Map<String, ApkValue>) {
        if (++count > MAX_XML_NODES || stack.size >= MAX_XML_DEPTH) {
            throw InspectionLimitException("XML structure exceeds the scan limit")
        }
        val parent = stack.lastOrNull()
        val index = (parent?.children?.size ?: 0) + 1
        if (!name.matches(xmlName)) throw IOException("Invalid XML element name")
        val position = parent?.position.orEmpty() + "/" + name + "[" + index + "]"
        budget.record(position, attributes)
        val node = ApkXmlNode(name, position, attributes)
        if (parent == null) {
            if (root != null) throw IOException("XML has more than one root")
            root = node
        } else {
            parent.children += node
        }
        stack += node
    }

    fun end(name: String) {
        if (stack.lastOrNull()?.name != name) throw IOException("Unbalanced XML element")
        stack.removeAt(stack.lastIndex)
    }

    fun addText(value: String) {
        val node = stack.lastOrNull()?.takeIf { it.name == "domain" } ?: return
        if (node.text.length + value.length > 8192) throw InspectionLimitException("XML text exceeds the scan limit")
        node.text += value
    }

    fun finish(): ApkXmlNode {
        if (stack.isNotEmpty()) throw IOException("Unclosed XML element")
        return root ?: throw IOException("Missing XML root")
    }
}

private val xmlName = Regex("[A-Za-z_][A-Za-z0-9_.-]{0,128}")

private fun qualifiedAttribute(namespace: String?, name: String): String = when (namespace) {
    null, "" -> name
    ANDROID_NAMESPACE -> "android:" + name
    else -> "{" + namespace + "}" + name
}

internal data class AndroidChunk(val offset: Int, val type: Int, val header: Int, val end: Int) {
    fun requireRange(start: Int, size: Int) {
        if (size < 0 || start < offset || start > end - size) throw IOException("Truncated Android resource chunk")
    }
}

internal fun ByteArray.chunk(offset: Int, limit: Int): AndroidChunk {
    if (offset < 0 || offset > limit - 8 || limit > size) throw IOException("Truncated Android resource chunk")
    val header = u16(offset + 2)
    val chunkBytes = u32(offset + 4)
    if (header < 8 || chunkBytes < header || chunkBytes > limit - offset) throw IOException("Invalid Android resource chunk length")
    return AndroidChunk(offset, u16(offset), header, offset + chunkBytes.toInt())
}

internal class AndroidStringPool(private val bytes: ByteArray, private val chunk: AndroidChunk) {
    private val count: Int
    private val start: Int
    private val end: Int
    private val utf8: Boolean
    private val cache = mutableMapOf<Int, String>()
    private var decodedChars = 0

    init {
        if (chunk.header < 28) throw IOException("Invalid Android string pool")
        val advertisedCount = bytes.u32(chunk.offset + 8)
        val styles = bytes.u32(chunk.offset + 12)
        if (advertisedCount + styles > 100_000) throw InspectionLimitException("Android string pool exceeds the scan limit")
        count = advertisedCount.toInt()
        utf8 = (bytes.u32(chunk.offset + 16) and 0x100) != 0L
        val stringOffset = bytes.u32(chunk.offset + 20)
        val styleOffset = bytes.u32(chunk.offset + 24)
        val size = chunk.end - chunk.offset
        if (stringOffset !in (chunk.header + 4 * (advertisedCount + styles))..size.toLong() ||
            (styleOffset != 0L && styleOffset !in stringOffset..size.toLong())
        ) throw IOException("Invalid Android string pool offsets")
        start = chunk.offset + stringOffset.toInt()
        end = if (styleOffset == 0L) chunk.end else chunk.offset + styleOffset.toInt()
    }

    fun get(index: Long): String {
        if (index !in 0L until count.toLong()) throw IOException("Invalid Android string index")
        return cache.getOrPut(index.toInt()) {
            val relative = bytes.u32(chunk.offset + chunk.header + 4 * index.toInt())
            if (relative >= end - start) throw IOException("Invalid Android string offset")
            val offset = start + relative.toInt()
            val value = if (utf8) {
                val (_, afterCharacters) = length8(offset)
                val (size, content) = length8(afterCharacters)
                checkedString(content, size, true)
            } else {
                val (size, content) = length16(offset)
                if (size > 8192) throw InspectionLimitException("Android resource string exceeds the scan limit")
                checkedString(content, size * 2, false)
            }
            decodedChars += value.length
            if (decodedChars > 2_000_000) throw InspectionLimitException("Decoded Android strings exceed the scan limit")
            value
        }
    }

    private fun length8(offset: Int): Pair<Int, Int> {
        if (offset >= end) throw IOException("Truncated Android resource string")
        val first = bytes[offset].toInt() and 0xff
        if (first < 0x80) return first to offset + 1
        if (offset + 1 >= end) throw IOException("Truncated Android resource string")
        return (((first and 0x7f) shl 8) or (bytes[offset + 1].toInt() and 0xff)) to offset + 2
    }

    private fun length16(offset: Int): Pair<Int, Int> {
        if (offset > end - 2) throw IOException("Truncated Android resource string")
        val first = bytes.u16(offset)
        if (first < 0x8000) return first to offset + 2
        if (offset > end - 4) throw IOException("Truncated Android resource string")
        return (((first and 0x7fff) shl 16) or bytes.u16(offset + 2)) to offset + 4
    }

    private fun checkedString(offset: Int, size: Int, utf8: Boolean): String {
        if (size > 24_576) throw InspectionLimitException("Android resource string exceeds the scan limit")
        val terminator = if (utf8) 1 else 2
        if (offset > end - size - terminator || bytes[offset + size] != 0.toByte() ||
            (!utf8 && bytes[offset + size + 1] != 0.toByte())
        ) throw IOException("Unterminated Android resource string")
        return bytes.decodeXmlString(offset, size, utf8)
    }
}

private fun ByteArray.decodeXmlString(offset: Int, size: Int, utf8: Boolean): String = try {
    val charset = if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE
    charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(this, offset, size)).toString()
} catch (error: CharacterCodingException) {
    throw IOException("Invalid XML string encoding", error)
}
