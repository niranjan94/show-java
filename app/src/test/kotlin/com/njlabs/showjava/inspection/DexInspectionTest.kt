package com.njlabs.showjava.inspection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class DexInspectionTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun findsOnlyTheEnabledWebViewCallFromCompiledDex() {
        val file = directory.copyInspectionFixture("base")
        val (input, report) = inputAndReport(file)

        val expanded = inspectDex(input, report)
        val finding = expanded.findings.single()
        val evidence = finding.evidence.single()

        assertTrue(expanded.expandedDex)
        assertFalse(report.expandedDex)
        assertTrue(expanded.coverage.isEmpty())
        assertEquals("bytecode.webview.debugging", finding.ruleId)
        assertEquals(FindingState.REVIEW, finding.state)
        assertEquals("classes.dex", evidence.entryPath)
        assertTrue(evidence.position.startsWith("Ltest/fixture/inspection/Launcher;->enableDebugging()V @ 0x"))
        assertEquals(finding.evidenceId, inspectDex(input, report).findings.single().evidenceId)
        assertEquals(expanded, InspectionJson.decode(InspectionJson.encode(expanded)))
    }

    @Test
    fun rejectsAnOversizedDecodedStringBeforeDexParsing() {
        val bytes = ZipFile(directory.copyInspectionFixture("base")).use { archive ->
            archive.getInputStream(archive.getEntry("classes.dex")).use { it.readBytes() }
        }
        val stringIds = bytes.u32(60).toInt()
        val string = bytes.u32(stringIds).toInt()
        byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x03).copyInto(bytes, string)
        val damaged = dexArchive { it.write(bytes) }
        val (input, report) = inputAndReport(damaged)

        val expanded = inspectDex(input, report)

        assertEquals(FindingState.NOT_CHECKED, expanded.findings.single().state)
        assertEquals(InspectionArea.BYTECODE, expanded.coverage.single().area)
        assertTrue(expanded.coverage.single().message.contains("scan limits"))
    }

    @Test
    fun reportsAnOversizedInflatedDexEntryAndPreservesExistingCoverage() {
        val file = dexArchive { archive ->
            val chunk = ByteArray(64 * 1024)
            repeat(257) { archive.write(chunk) }
        }
        val (input, report) = inputAndReport(file)
        val manifestCoverage = InspectionCoverage("manifest.test", InspectionArea.CONFIGURATION, "Existing coverage")

        val expanded = inspectDex(input, report.copy(coverage = listOf(manifestCoverage)))

        assertEquals(FindingState.NOT_CHECKED, expanded.findings.single().state)
        assertEquals(manifestCoverage, expanded.coverage.first())
        assertEquals(expanded.coverage.last().partOrdinal, expanded.findings.single().partOrdinal)
        assertTrue(expanded.coverage.last().message.contains("classes.dex"))
    }

    @Test
    fun propagatesCancellationFromTheArchiveScan() {
        val (input, report) = inputAndReport(directory.copyInspectionFixture("base"))
        var checkpoints = 0
        assertThrows(CancellationException::class.java) {
            inspectDex(input, report) { if (++checkpoints == 3) throw CancellationException() }
        }
    }

    private fun inputAndReport(file: File): Pair<InspectionInput, InspectionReport> {
        val stagedPart = InspectionInputPart(0, file.name, file)
        val input = InspectionInput("fixture", file.name, null, listOf(stagedPart))
        val report = InspectionReport(
            snapshotId = input.snapshotId,
            displayName = input.displayName,
            packageName = null,
            version = null,
            minSdk = null,
            targetSdk = null,
            parts = listOf(InspectionPart(0, file.name, null, PartRole.BASE, PartStatus.SCANNED, dex = listOf("classes.dex"))),
            facts = emptyList(),
            findings = emptyList(),
            coverage = emptyList(),
        )
        return input to report
    }

    private fun dexArchive(write: (ZipOutputStream) -> Unit): File = directory.newFile("synthetic.apk").also { file ->
        ZipOutputStream(file.outputStream()).use { archive ->
            archive.putNextEntry(ZipEntry("classes.dex"))
            write(archive)
            archive.closeEntry()
        }
    }
}

internal fun TemporaryFolder.copyInspectionFixture(name: String): File = newFile("$name.apk").also { target ->
    val resource = checkNotNull(DexInspectionTest::class.java.getResourceAsStream("/inspection/$name.apk.fixture"))
    resource.use { stream -> target.outputStream().use { stream.copyTo(it) } }
}
