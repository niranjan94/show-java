package com.njlabs.showjava.results

import com.njlabs.showjava.jobs.DecompileService
import com.njlabs.showjava.jobs.DecompileJobStore
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributeView
import java.util.TreeMap
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val DIRECTORY_PAGE_SIZE = 100
internal const val SOURCE_PAGE_BYTES = 8 * 1024
private const val LINE_BREAK_LOOKAHEAD = 256

internal data class SourceEntry(
    val name: String, val directory: Boolean, val bytes: Long? = null, val folderFiles: Int? = null,
) {
    val pageKey: String get() = (if (directory) "0" else "1") + name
}

internal data class DirectoryPage(
    val entries: List<SourceEntry>,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
    val totalPages: Int? = null,
)

internal data class SourcePage(
    val lines: List<String>,
    val hasNext: Boolean,
    val binary: Boolean = false,
    val truncated: Boolean = false,
    val nextPageLineOffset: Int = 0,
    val totalPages: Long = 1,
)

internal interface BrowseSources {
    fun readDirectory(relative: String, anchor: String?, previousPage: Boolean, checkActive: () -> Unit): DirectoryPage
    fun openSource(relative: String, name: String, checkActive: () -> Unit): SourceDocument
}

internal class PublishedSources(private val noBackupDirectory: () -> File, private val resultId: UUID) : BrowseSources {
    override fun readDirectory(
        relative: String,
        anchor: String?,
        previousPage: Boolean,
        checkActive: () -> Unit,
    ): DirectoryPage = withDirectory(relative) { directory ->
        val entries = TreeMap<String, SourceEntry>()
        var matchingEntries = 0
        for (entry in directory) {
            checkActive()
            val child = entry.fileName
            val name = child.toString()
            val attributes = directory.getFileAttributeView(child, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                .readAttributes()
            if (!attributes.isDirectory && !(attributes.isRegularFile && name.endsWith(".java"))) continue
            matchingEntries++
            val bytes = attributes.size().takeIf { attributes.isRegularFile }
            val source = SourceEntry(name, attributes.isDirectory, bytes)
            val key = source.pageKey
            if (anchor != null && (if (previousPage) key >= anchor else key <= anchor)) continue
            entries[key] = source
            if (entries.size > DIRECTORY_PAGE_SIZE + 1) {
                if (previousPage) entries.pollFirstEntry() else entries.pollLastEntry()
            }
        }
        val more = entries.size > DIRECTORY_PAGE_SIZE
        if (more) {
            if (previousPage) entries.pollFirstEntry() else entries.pollLastEntry()
        }
        val counts = FolderCounts(checkActive)
        DirectoryPage(
            entries.values.map { entry ->
                if (entry.directory) entry.copy(folderFiles = counts.read(directory, component(entry.name))) else entry
            },
            hasPrevious = if (previousPage) more else anchor != null,
            hasNext = if (previousPage) anchor != null else more,
            totalPages = pageCount(matchingEntries),
        )
    }

    override fun openSource(relative: String, name: String, checkActive: () -> Unit): SourceDocument =
        withSource(relative, name, checkActive) { source ->
            SourceDocument.index(source, checkActive, load = { page, active ->
                withSource(relative, name, active) { it.readTextPage(page.toLong()).lines }
            }, copy = { active -> withSource(relative, name, active) { it.copySourceText(active) } })
        }

    fun containsSource(relative: String, name: String): Boolean = try {
        withDirectory(relative) { directory ->
            val child = component(name)
            name.endsWith(".java") &&
                directory.getFileAttributeView(child, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                    .readAttributes().isRegularFile
        }
    } catch (_: IOException) {
        false
    }

    private fun <T> withSource(relative: String, name: String, checkActive: () -> Unit, read: (SeekableByteChannel) -> T): T =
        withDirectory(relative) { directory ->
            checkActive()
            val child = component(name)
            val attributes = directory.getFileAttributeView(child, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                .readAttributes()
            if (!attributes.isRegularFile || !name.endsWith(".java")) throw IOException("Invalid Java source")
            directory.newByteChannel(child, setOf(READ, NOFOLLOW_LINKS)).use(read)
        }

    fun writeZip(zip: ZipOutputStream, expectedFileCount: Int, onFileWritten: () -> Unit, checkActive: () -> Unit) {
        openDirectory("").use { root ->
            val fileCount = writeDirectory(root, "", zip, ByteBuffer.allocate(64 * 1024), onFileWritten, checkActive)
            if (fileCount != expectedFileCount) throw IOException("Published source count changed")
        }
    }

    fun retain() = DecompileJobStore(noBackupDirectory().resolve(DecompileService.JOBS_DIRECTORY)).openResult(resultId)
        ?: throw IOException("Published result is unavailable")

    private inline fun <T> withDirectory(relative: String, read: (SecureDirectoryStream<Path>) -> T): T =
        retain().use { openDirectory(relative).use(read) }

    private fun openDirectory(relative: String): SecureDirectoryStream<Path> {
        val segments = listOf(DecompileService.JOBS_DIRECTORY, resultId.toString(), "sources") +
            if (relative.isEmpty()) emptyList() else relative.split('/')
        val base = Files.newDirectoryStream(noBackupDirectory().toPath())
        if (base !is SecureDirectoryStream<Path>) {
            base.close()
            throw IOException("Secure access to published sources is unavailable")
        }
        var directory: SecureDirectoryStream<Path> = base
        try {
            for (name in segments) {
                val parent = directory
                directory = parent.newDirectoryStream(component(name), NOFOLLOW_LINKS)
                parent.close()
            }
            return directory
        } catch (error: Exception) {
            try {
                directory.close()
            } catch (closeError: IOException) {
                error.addSuppressed(closeError)
            }
            throw error
        }
    }

    private fun writeDirectory(
        directory: SecureDirectoryStream<Path>,
        prefix: String,
        zip: ZipOutputStream,
        buffer: ByteBuffer,
        onFileWritten: () -> Unit,
        checkActive: () -> Unit,
    ): Int {
        var fileCount = 0
        for (entry in directory) {
            checkActive()
            val child = entry.fileName
            val name = child.toString()
            if ('\\' in name || ':' in name) throw IOException("Invalid ZIP entry name")
            val path = prefix + name
            val attributes = directory.getFileAttributeView(child, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                .readAttributes()
            if (attributes.isDirectory) {
                zip.putNextEntry(ZipEntry("$path/"))
                zip.closeEntry()
                fileCount += directory.newDirectoryStream(child, NOFOLLOW_LINKS).use {
                    writeDirectory(it, "$path/", zip, buffer, onFileWritten, checkActive)
                }
            } else {
                if (!attributes.isRegularFile || !name.endsWith(".java")) throw IOException("Invalid Java source")
                directory.newByteChannel(child, setOf(READ, NOFOLLOW_LINKS)).use { source ->
                    zip.putNextEntry(ZipEntry(path))
                    while (true) {
                        checkActive()
                        buffer.clear()
                        val count = source.read(buffer)
                        if (count < 0) break
                        zip.write(buffer.array(), 0, count)
                    }
                    zip.closeEntry()
                }
                fileCount++
                onFileWritten()
            }
        }
        return fileCount
    }

    private fun component(name: String): Path {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name) {
            throw IOException("Invalid source path")
        }
        return Paths.get(name)
    }
}

private class FolderCounts(private val checkActive: () -> Unit) {
    // Counting is optional metadata, with one traversal budget shared by the displayed page.
    private var remaining = 2_048

    fun read(parent: SecureDirectoryStream<Path>, name: Path): Int? {
        if (remaining <= 0) return null
        return try {
            parent.newDirectoryStream(name, NOFOLLOW_LINKS).use { count(it, depth = 0) }
        } catch (_: IOException) {
            null
        } catch (_: DirectoryIteratorException) {
            null
        }
    }

    private fun count(directory: SecureDirectoryStream<Path>, depth: Int): Int? {
        if (depth >= 32) return null
        var files = 0
        for (entry in directory) {
            checkActive()
            if (remaining-- <= 0) return null
            val name = entry.fileName
            val attributes = directory.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
            if (attributes.isDirectory) {
                files += directory.newDirectoryStream(name, NOFOLLOW_LINKS).use { count(it, depth + 1) } ?: return null
            } else if (attributes.isRegularFile && name.toString().endsWith(".java")) {
                files++
            }
        }
        return files
    }
}

internal fun SeekableByteChannel.readTextPage(page: Long, size: Long = size()): SourcePage {
    return readSourceTextPage(page, size, ::readBytes)
}

internal fun readSourceTextPage(page: Long, size: Long, read: (Long, Int) -> ByteArray): SourcePage {
    val totalPages = (size - 1).coerceAtLeast(0) / SOURCE_PAGE_BYTES + 1
    if (page !in 0 until totalPages) {
        throw IOException("Source page is out of range")
    }
    val offset = page * SOURCE_PAGE_BYTES
    val start = pageBoundary(offset, size, read)
    val end = pageBoundary(offset + minOf(size - offset, SOURCE_PAGE_BYTES.toLong()), size, read)
    val text = read(start, (end - start).toInt()).toString(Charsets.UTF_8)
    val hasNext = end < size
    val visibleText = if (hasNext) text.removeSuffix("\n").removeSuffix("\r") else text
    val lines = visibleText.lines()
    val nextPageLineOffset = if (visibleText.length < text.length) lines.size else lines.lastIndex
    return SourcePage(lines, hasNext, nextPageLineOffset = nextPageLineOffset, totalPages = totalPages)
}

internal fun pageCount(entries: Int): Int = (entries - 1).coerceAtLeast(0) / DIRECTORY_PAGE_SIZE + 1

private fun pageBoundary(offset: Long, size: Long, read: (Long, Int) -> ByteArray): Long {
    if (offset == 0L || offset == size) return offset
    val nearby = read(offset - 1, minOf(size - offset + 1, LINE_BREAK_LOOKAHEAD.toLong()).toInt())
    // Neighboring pages must agree on the boundary, including across a UTF-8 character or CRLF.
    val newline = nearby.indexOf('\n'.code.toByte())
    if (newline >= 0 && offset + newline < size) return offset + newline
    if (nearby[0] == '\r'.code.toByte() && nearby[1] == '\n'.code.toByte()) return offset + 1
    var index = 1
    while (index < minOf(nearby.size, 4) && (nearby[index].toInt() and 0xc0) == 0x80) index++
    return offset + index - 1
}

private fun SeekableByteChannel.readBytes(offset: Long, size: Int): ByteArray {
    position(offset)
    val buffer = ByteBuffer.allocate(size)
    while (buffer.hasRemaining()) {
        if (read(buffer) < 0) throw EOFException("Source file changed while reading")
    }
    return buffer.array()
}
