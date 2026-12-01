package com.njlabs.showjava.results

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.UUID

class PublishedSourcePagingTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun foldersSortFirstAcrossPageBoundariesAndCountTheirSources() {
        val root = temporary.newFolder()
        val jobs = root.resolve("decompile-jobs")
        val resultId = UUID.randomUUID()
        val sources = jobs.resolve("$resultId/sources").apply { mkdirs() }
        val folder = sources.resolve("zFolder").apply { mkdir() }
        folder.resolve("First.java").writeText("class First {}")
        folder.resolve("nested").apply { mkdir() }.resolve("Second.java").writeText("class Second {}")
        repeat(DIRECTORY_PAGE_SIZE + 4) {
            sources.resolve("File${it.toString().padStart(3, '0')}.java").writeText("class Fixture {}")
        }
        val result = JSONObject().put("id", resultId.toString()).put("inputName", "Fixture.apk")
            .put("fileCount", DIRECTORY_PAGE_SIZE + 6)
        jobs.resolve("state.json").writeText(JSONObject().put("results", JSONArray(listOf(result))).toString())
        val published = PublishedSources({ root }, resultId)

        val first = published.readDirectory("", null, false) {}
        assertEquals(SourceEntry("zFolder", directory = true, folderFiles = 2), first.entries.first())
        assertEquals(DIRECTORY_PAGE_SIZE, first.entries.size)
        assertEquals(2, first.totalPages)
        assertTrue(first.hasNext)

        val second = published.readDirectory("", first.entries.last().pageKey, false) {}
        assertEquals("File099.java", second.entries.first().name)
        assertFalse(second.hasNext)
        assertEquals(2, second.totalPages)
        val previous = published.readDirectory("", second.entries.first().pageKey, true) {}
        assertEquals(first, previous)
    }

    @Test
    fun lineOffsetCountsCrLfAtTheByteBoundaryOnce() {
        val repetitions = SOURCE_PAGE_BYTES / 5
        val (first, second) = readFirstTwoPages("one\r\n".repeat(repetitions) + "x\r\nfollowing")

        assertTrue(first.hasNext)
        assertEquals(repetitions + 1, first.nextPageLineOffset)
        assertEquals("x", first.lines.last())
        assertEquals(listOf("following"), second.lines)
    }

    @Test
    fun lineOffsetKeepsTheSameNumberWhenALineContinuesOnTheNextPage() {
        val longLine = "x".repeat(SOURCE_PAGE_BYTES + 512)
        val (first, second) = readFirstTwoPages("first\n$longLine\nlast")

        assertTrue(first.hasNext)
        assertEquals(1, first.nextPageLineOffset)
        assertEquals(longLine, first.lines.last() + second.lines.first())
        assertEquals("last", second.lines.last())
    }

    @Test
    fun sourceIndexSeeksAcrossBlankLinesCrLfAndLongLineContinuations() {
        val prefix = "one\r\n\r\n".repeat(SOURCE_PAGE_BYTES / 7)
        val longLine = "é".repeat(SOURCE_PAGE_BYTES)
        val text = "$prefix$longLine\r\nfollowing\r\n"
        val expected = text.lines()
        val file = temporary.newFile().apply { writeText(text) }
        val document = Files.newByteChannel(file.toPath()).use { channel ->
            SourceDocument.index(channel, {}, load = { page, _ ->
                Files.newByteChannel(file.toPath()).use { it.readTextPage(page.toLong()).lines }
            }, copy = { checkActive ->
                Files.newByteChannel(file.toPath()).use { it.copySourceText(checkActive) }
            })
        }

        assertEquals(expected.size.toLong(), document.lineCount)
        assertTrue(document.pageCount > 1)
        val rebuilt = List(document.lineCount.toInt()) { StringBuilder() }
        repeat(document.pageCount) { page ->
            document.readPage(page) {}.forEachIndexed { offset, fragment ->
                val row = document.firstRow(page) + offset
                val line = document.lineAt(row)
                val firstRow = document.rowForLine(line)
                assertEquals(document.startsLine(row), firstRow == row)
                assertTrue(firstRow <= row)
                rebuilt[(line - 1).toInt()].append(fragment)
            }
        }
        assertEquals(expected, rebuilt.map(StringBuilder::toString))
        assertEquals(text, document.copyText {})
    }

    private fun readFirstTwoPages(text: String): Pair<SourcePage, SourcePage> {
        val file = temporary.newFile().apply { writeText(text) }
        return Files.newByteChannel(file.toPath()).use { it.readTextPage(0) to it.readTextPage(1) }
    }
}
