package com.njlabs.showjava.results

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

private const val MAX_CLIPBOARD_BYTES = 256 * 1024

internal class SourceDocument private constructor(
    private val pages: List<Page>,
    val rowCount: Int,
    val lineCount: Long,
    val binary: Boolean,
    val truncated: Boolean,
    private val load: (Int, () -> Unit) -> List<String>,
    private val copy: ((() -> Unit) -> String?)?,
) {
    val pageCount: Int get() = pages.size
    fun pageForRow(row: Int): Int {
        val found = pages.binarySearchBy(row) { it.firstRow }
        return if (found >= 0) found else (-found - 2).coerceAtLeast(0)
    }

    fun firstRow(page: Int): Int = pages[page].firstRow

    fun lineAt(row: Int): Long {
        val page = pages[pageForRow(row)]
        return page.firstLine + (row - page.firstRow)
    }

    fun startsLine(row: Int): Boolean {
        val page = pages[pageForRow(row)]
        return row != page.firstRow || !page.continued
    }

    fun rowForLine(line: Long): Int {
        require(line in 1..lineCount)
        var low = 0
        var high = pages.lastIndex
        while (low < high) {
            val middle = (low + high) / 2
            if (pages[middle].lastLine < line) low = middle + 1 else high = middle
        }
        val page = pages[low]
        return page.firstRow + (line - page.firstLine).toInt()
    }

    fun readPage(page: Int, checkActive: () -> Unit): List<String> {
        val lines = load(page, checkActive)
        val expected = (pages.getOrNull(page + 1)?.firstRow ?: rowCount) - firstRow(page)
        if (lines.size != expected) throw IOException("Source file changed while reading")
        return lines
    }

    val canCopy: Boolean get() = copy != null

    fun copyText(checkActive: () -> Unit): String? = copy?.invoke(checkActive)

    private data class Page(val firstRow: Int, val firstLine: Long, val lastLine: Long, val continued: Boolean)

    companion object {
        fun index(
            channel: SeekableByteChannel,
            checkActive: () -> Unit,
            load: (Int, () -> Unit) -> List<String>,
            copy: (() -> Unit) -> String?,
        ): SourceDocument {
            val size = channel.size()
            return indexPages(size, checkActive, { channel.readTextPage(it, size) }, load, copy)
        }

        fun textSegment(bytes: ByteArray, checkActive: () -> Unit): SourceDocument {
            val size = bytes.size.toLong()
            fun page(number: Long): SourcePage = readSourceTextPage(number, size) { offset, length ->
                bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            }
            return indexPages(size, checkActive, ::page, { index, active ->
                active()
                page(index.toLong()).lines
            }) { active ->
                active()
                bytes.takeIf { it.size <= MAX_CLIPBOARD_BYTES }?.toString(Charsets.UTF_8)
            }
        }

        private fun indexPages(
            size: Long,
            checkActive: () -> Unit,
            readPage: (Long) -> SourcePage,
            load: (Int, () -> Unit) -> List<String>,
            copy: (() -> Unit) -> String?,
        ): SourceDocument {
            val pages = mutableListOf<Page>()
            var row = 0
            var line = 1L
            var continued = false
            val pageCount = (size - 1).coerceAtLeast(0) / SOURCE_PAGE_BYTES + 1
            if (pageCount > Int.MAX_VALUE / SOURCE_PAGE_BYTES) throw IOException("Source is too large to index")
            for (number in 0 until pageCount) {
                checkActive()
                val page = readPage(number)
                val last = line + page.lines.lastIndex
                pages += Page(row, line, last, continued)
                row += page.lines.size
                line += page.nextPageLineOffset
                continued = line == last
            }
            return SourceDocument(pages, row, pages.last().lastLine, false, false, load, copy)
        }

        fun preview(page: SourcePage, text: String?): SourceDocument {
            val lines = page.lines.ifEmpty { listOf("") }
            val copy: ((() -> Unit) -> String?)? = text?.let { value -> { checkActive -> checkActive(); value } }
            return SourceDocument(listOf(Page(0, 1L, lines.size.toLong(), false)), lines.size, lines.size.toLong(),
                page.binary, page.truncated, { _, _ -> lines }, copy)
        }
    }
}

internal fun SeekableByteChannel.copySourceText(checkActive: () -> Unit): String? {
    val length = size()
    if (length !in 0..MAX_CLIPBOARD_BYTES.toLong()) return null
    val output = ByteBuffer.allocate(length.toInt())
    position(0)
    while (output.hasRemaining()) {
        checkActive()
        if (read(output) <= 0) throw IOException("Source file changed while reading")
    }
    if (size() != length) throw IOException("Source file changed while reading")
    return output.array().toString(Charsets.UTF_8)
}
