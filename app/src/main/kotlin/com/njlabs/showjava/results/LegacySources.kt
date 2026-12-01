package com.njlabs.showjava.results

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.CancellationException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

private const val MAX_METADATA_BYTES = 16 * 1024
private const val MAX_DIRECTORY_ROWS = 4096
private const val MAX_QUERY_ROWS = 50_000
private const val MAX_DEPTH = 32
private const val BINARY_PREVIEW_BYTES = 256

internal class InvalidLegacyFolder : IOException()
internal class LegacyHistoryLimit : IOException()

internal data class LegacyResult(
    val directoryId: String,
    val name: String,
    val label: String,
    val hasJava: Boolean,
    val hasResources: Boolean,
)

internal class LegacyTree(private val resolver: ContentResolver, private val tree: Uri) {
    fun results(checkActive: () -> Unit): List<LegacyResult> = readFromTree {
        val queries = Queries(checkActive)
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val root = queries.readDocuments(documentUri(rootId)).singleOrNull()
            ?.takeIf { it.directory && it.id == rootId } ?: throw InvalidLegacyFolder()
        val sources = when (root.name) {
            "sources" -> root
            "show-java" -> queries.children(root.id).singleOrNull { it.name == "sources" && it.directory }
            else -> null
        } ?: throw InvalidLegacyFolder()

        queries.children(sources.id).filter { it.directory && it.name != ".cache" }
            .mapNotNull { queries.readResult(it) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it: LegacyResult -> it.label }.thenBy { it.name })
    }

    fun sources(result: LegacyResult): BrowseSources = object : BrowseSources {
        override fun readDirectory(
            relative: String,
            anchor: String?,
            previousPage: Boolean,
            checkActive: () -> Unit,
        ): DirectoryPage = readFromTree {
            val queries = Queries(checkActive)
            val children = queries.browse(result, relative)
            val ordered = children.asSequence()
                .map { SourceEntry(it.name, it.directory) }
                .filter { anchor == null || if (previousPage) it.pageKey < anchor else it.pageKey > anchor }
                .sortedBy(SourceEntry::pageKey)
                .toList()
            val more = ordered.size > DIRECTORY_PAGE_SIZE
            DirectoryPage(
                if (previousPage) ordered.takeLast(DIRECTORY_PAGE_SIZE) else ordered.take(DIRECTORY_PAGE_SIZE),
                hasPrevious = if (previousPage) more else anchor != null,
                hasNext = if (previousPage) anchor != null else more,
                totalPages = pageCount(children.size),
            )
        }

        override fun openSource(relative: String, name: String, checkActive: () -> Unit): SourceDocument = readFromTree {
            val source = Queries(checkActive).browse(result, relative).singleOrNull { it.name == name && !it.directory }
                ?: throw IOException("Legacy source is unavailable")
            val uri = documentUri(source.id)
            fun <T> read(active: () -> Unit, block: (ParcelFileDescriptor.AutoCloseInputStream, Boolean) -> T): T = readFromTree {
                active()
                val descriptor = resolver.openFileDescriptor(uri, "r") ?: throw IOException("Legacy source is unavailable")
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { block(it, descriptor.statSize >= 0) }
            }
            val text = source.mimeType.startsWith("text/") || source.mimeType == "application/xml" ||
                source.name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS
            read(checkActive) { input, seekable ->
                if (text && seekable) {
                    SourceDocument.index(input.channel, checkActive, load = { page, active ->
                        read(active) { current, _ -> current.channel.readTextPage(page.toLong()).lines }
                    }, copy = { active -> read(active) { current, _ -> current.channel.copySourceText(active) } })
                } else {
                    input.readPreview(binary = !text)
                }
            }
        }
    }

    private fun documentUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private inner class Queries(private val checkActive: () -> Unit) {
        private var remainingRows = MAX_QUERY_ROWS

        fun children(id: String): List<LegacyDocument> =
            readDocuments(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id))

        fun readDocuments(uri: Uri): List<LegacyDocument> {
            checkActive()
            val cursor = resolver.query(uri, PROJECTION, null, null, null)
                ?: throw IOException("Legacy folder is unavailable")
            return cursor.use {
                val idColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val nameColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val mimeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                val flagsColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_FLAGS)
                val documents = mutableMapOf<String, LegacyDocument>()
                val ambiguous = mutableSetOf<String>()
                var rows = 0
                while (cursor.moveToNext()) {
                    checkActive()
                    if (++rows > MAX_DIRECTORY_ROWS || --remainingRows < 0) throw LegacyHistoryLimit()
                    val id = cursor.getString(idColumn)?.takeIf { it.length in 1..4096 } ?: continue
                    val name = cursor.getString(nameColumn)?.takeIf(String::isLegacyComponent) ?: continue
                    val mime = cursor.getString(mimeColumn)?.takeIf { it.length in 1..255 } ?: continue
                    if (cursor.getInt(flagsColumn) and Document.FLAG_VIRTUAL_DOCUMENT != 0) continue
                    if (documents.put(name, LegacyDocument(id, name, mime)) != null) ambiguous.add(name)
                }
                documents.values.filterNot { it.name in ambiguous }
            }
        }

        fun readResult(directory: LegacyDocument): LegacyResult? {
            val entries = children(directory.id)
            val info = entries.find { it.name == "info.json" && !it.directory } ?: return null
            val json = readMetadata(info.id) ?: return null
            val metadata = parseLegacyMetadata(json, directory.name) ?: return null
            val sourceEntries = entries.find { it.name == "src" && it.directory }?.let { children(it.id) }.orEmpty()
            if (metadata.hasJava) {
                val java = sourceEntries.find { it.name == "java" && it.directory } ?: return null
                if (!containsFile(listOf(java), depth = 1) { it.name.endsWith(".java") }) return null
            }
            if (metadata.hasResources && entries.none { it.name == "AndroidManifest.xml" && !it.directory } &&
                !containsFile(sourceEntries.filterNot { it.name == "java" && it.directory }, depth = 1) { true }
            ) {
                return null
            }
            return LegacyResult(directory.id, directory.name, metadata.label, metadata.hasJava, metadata.hasResources)
        }

        private fun containsFile(
            entries: List<LegacyDocument>,
            depth: Int,
            matches: (LegacyDocument) -> Boolean,
        ): Boolean = entries.any { child ->
            if (child.directory) {
                depth < MAX_DEPTH && containsFile(children(child.id), depth + 1, matches)
            } else {
                matches(child)
            }
        }

        fun browse(result: LegacyResult, relative: String): List<LegacyDocument> {
            val segments = if (relative.isEmpty()) emptyList() else relative.split('/')
            if (segments.size > MAX_DEPTH || !segments.all(String::isLegacyComponent)) {
                throw IOException("Invalid legacy source path")
            }
            var id = result.directoryId
            var location = ""
            for (segment in segments) {
                val directory = visibleChildren(id, location, result).find { it.name == segment && it.directory }
                    ?: throw IOException("Legacy folder is unavailable")
                id = directory.id
                location = if (location.isEmpty()) segment else "$location/$segment"
            }
            return visibleChildren(id, location, result).filter { segments.size < MAX_DEPTH || !it.directory }
        }

        private fun visibleChildren(id: String, relative: String, result: LegacyResult): List<LegacyDocument> =
            children(id).filter {
                when {
                    relative.isEmpty() -> (it.name == "src" && it.directory) ||
                        (result.hasResources && it.name == "AndroidManifest.xml" && !it.directory)
                    relative == "src" -> if (it.name == "java" && it.directory) result.hasJava else result.hasResources
                    relative == "src/java" || relative.startsWith("src/java/") -> it.directory || it.name.endsWith(".java")
                    else -> result.hasResources
                }
            }
    }

    private fun readMetadata(id: String): String? = try {
        resolver.openInputStream(documentUri(id))?.use { input ->
            val bytes = input.readUpTo(MAX_METADATA_BYTES + 1)
            if (bytes.size <= MAX_METADATA_BYTES) bytes.toString(Charsets.UTF_8) else null
        }
    } catch (_: FileNotFoundException) {
        null
    }
}

private data class LegacyDocument(val id: String, val name: String, val mimeType: String) {
    val directory: Boolean get() = mimeType == Document.MIME_TYPE_DIR
}

private data class LegacyMetadata(val label: String, val hasJava: Boolean, val hasResources: Boolean)

private fun parseLegacyMetadata(json: String, directoryName: String): LegacyMetadata? {
    val info = try {
        JsonReader(json.reader()).use { reader ->
            val fields = mutableMapOf<String, Any?>()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                fields[name] = when (reader.peek()) {
                    JsonToken.STRING -> reader.nextString()
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.NUMBER -> reader.nextString().toLongOrNull()
                    else -> {
                        reader.skipValue()
                        null
                    }
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) return null
            fields
        }
    } catch (_: IOException) {
        return null
    } catch (_: IllegalStateException) {
        return null
    }
    val name = info["package_name"] as? String ?: return null
    val label = info["package_label"] as? String ?: return null
    val java = info["has_java_sources"] as? Boolean ?: return null
    val resources = info["has_xml_sources"] as? Boolean ?: return null
    val size = info["source_size"] as? Long
    val created = info["created_at"] as? String
    val updated = info["updated_at"] as? String
    if (name != directoryName || !name.isLegacyComponent() ||
        (!java && !resources) || size == null || size < 0 ||
        created.isNullOrBlank() || updated.isNullOrBlank()
    ) {
        return null
    }
    val displayLabel = label.take(255).trimEnd { it.isHighSurrogate() }.ifBlank { name }
    return LegacyMetadata(displayLabel, java, resources)
}

private fun String.isLegacyComponent(): Boolean =
    length in 1..255 && this != "." && this != ".." && none { it == '/' || it == '\\' || it.isISOControl() }

private fun InputStream.readPreview(binary: Boolean): SourceDocument {
    val limit = if (binary) BINARY_PREVIEW_BYTES else SOURCE_PAGE_BYTES
    val bytes = readUpTo(limit + 1)
    val truncated = bytes.size > limit
    var end = minOf(limit, bytes.size)
    if (!binary && truncated) {
        while (end > 0 && (bytes[end].toInt() and 0xc0) == 0x80) end--
    }
    val text = if (binary) null else String(bytes, 0, end, Charsets.UTF_8)
    val lines = if (text == null) {
        (0 until end step 8).map { offset ->
            val range = offset until minOf(offset + 8, end)
            val hex = range.joinToString(" ") { index ->
                (bytes[index].toInt() and 0xff).toString(16).padStart(2, '0')
            }
            val ascii = range.map { index -> (bytes[index].toInt() and 0xff).let { if (it in 32..126) it.toChar() else '.' } }
                .joinToString("")
            "${hex.padEnd(23)}  │$ascii│"
        }
    } else {
        text.lines()
    }
    return SourceDocument.preview(SourcePage(lines, hasNext = false, binary = binary, truncated = truncated), text?.takeUnless { truncated })
}

private fun InputStream.readUpTo(limit: Int): ByteArray {
    val bytes = ByteArray(limit)
    var size = 0
    while (size < limit) {
        val count = read(bytes, size, limit - size)
        if (count < 0) break
        if (count == 0) throw IOException("Legacy document returned no bytes")
        size += count
    }
    return if (size == limit) bytes else bytes.copyOf(size)
}

private inline fun <T> readFromTree(read: () -> T): T = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: RuntimeException) {
    throw IOException("Legacy document provider is unavailable", error)
}

private val PROJECTION = arrayOf(
    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS,
)
private val TEXT_EXTENSIONS = setOf(
    "css", "csv", "gradle", "htm", "html", "ini", "java", "js", "json", "kt", "md", "properties", "sass",
    "scss", "sh", "sql", "svg", "toml", "txt", "xml", "yaml", "yml",
)
