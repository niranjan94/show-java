package com.njlabs.showjava.results

import com.njlabs.showjava.jobs.DecompileService
import com.njlabs.showjava.jobs.DecompileJobStore
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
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

internal data class SourceEntry(val name: String, val directory: Boolean)

internal data class DirectoryPage(
    val entries: List<SourceEntry>,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
)

internal data class SourcePage(
    val lines: List<String>,
    val hasNext: Boolean,
    val binary: Boolean = false,
    val truncated: Boolean = false,
)

internal interface BrowseSources {
    fun readDirectory(relative: String, anchor: String?, previousPage: Boolean, checkActive: () -> Unit): DirectoryPage
    fun readSource(relative: String, name: String, page: Long, checkActive: () -> Unit): SourcePage
}

internal class PublishedSources(private val noBackupDirectory: () -> File, private val resultId: UUID) : BrowseSources {
    override fun readDirectory(
        relative: String,
        anchor: String?,
        previousPage: Boolean,
        checkActive: () -> Unit,
    ): DirectoryPage = withDirectory(relative) { directory ->
        val entries = TreeMap<String, SourceEntry>()
        for (entry in directory) {
            checkActive()
            val child = entry.fileName
            val name = child.toString()
            if (anchor != null && (if (previousPage) name >= anchor else name <= anchor)) continue
            val attributes = directory.getFileAttributeView(child, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                .readAttributes()
            if (!attributes.isDirectory && !(attributes.isRegularFile && name.endsWith(".java"))) continue
            entries[name] = SourceEntry(name, attributes.isDirectory)
            if (entries.size > DIRECTORY_PAGE_SIZE + 1) {
                if (previousPage) entries.pollFirstEntry() else entries.pollLastEntry()
            }
        }
        val more = entries.size > DIRECTORY_PAGE_SIZE
        if (more) {
            if (previousPage) entries.pollFirstEntry() else entries.pollLastEntry()
        }
        DirectoryPage(
            entries.values.toList(),
            hasPrevious = if (previousPage) more else anchor != null,
            hasNext = if (previousPage) anchor != null else more,
        )
    }

    override fun readSource(relative: String, name: String, page: Long, checkActive: () -> Unit): SourcePage =
        withDirectory(relative) { directory ->
            checkActive()
            val child = component(name)
            val attributes = directory.getFileAttributeView(child, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                .readAttributes()
            if (!attributes.isRegularFile || !name.endsWith(".java")) throw IOException("Invalid Java source")
            directory.newByteChannel(child, setOf(READ, NOFOLLOW_LINKS)).use { it.readTextPage(page) }
        }

    fun writeZip(zip: ZipOutputStream, expectedFileCount: Int, checkActive: () -> Unit) {
        openDirectory("").use { root ->
            val fileCount = writeDirectory(root, "", zip, ByteBuffer.allocate(64 * 1024), checkActive)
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
                    writeDirectory(it, "$path/", zip, buffer, checkActive)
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

internal fun SeekableByteChannel.readTextPage(page: Long): SourcePage {
    val size = size()
    if (page !in 0..((size - 1).coerceAtLeast(0) / SOURCE_PAGE_BYTES)) {
        throw IOException("Source page is out of range")
    }
    val offset = page * SOURCE_PAGE_BYTES
    val start = pageBoundary(offset, size)
    val end = pageBoundary(offset + minOf(size - offset, SOURCE_PAGE_BYTES.toLong()), size)
    val text = readBytes(start, (end - start).toInt()).toString(Charsets.UTF_8)
    val visibleText = if (end < size) text.removeSuffix("\n").removeSuffix("\r") else text
    return SourcePage(visibleText.lines(), end < size)
}

private fun SeekableByteChannel.pageBoundary(offset: Long, size: Long): Long {
    if (offset == 0L || offset == size) return offset
    val nearby = readBytes(offset - 1, minOf(size - offset + 1, LINE_BREAK_LOOKAHEAD.toLong()).toInt())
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
