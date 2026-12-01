package com.njlabs.showjava.hybrid

import com.njlabs.showjava.hybrid.hermes.HermesFunction
import com.njlabs.showjava.hybrid.hermes.HermesWorkerProtocol
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.StagedInput
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipInputStream

class HermesWorkerProtocolTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun parsesBoundedFunctionPagesAndRejectsMisplacedRanges() {
        val transfer = ByteArrayOutputStream()
        val worker = HermesWorkerProtocol.Reply(transfer)
        val functions = List(64) { index -> HermesFunction(index, "function $index", 128 + index, 1) }
        HermesWorkerProtocol.writePage(70, functions, worker::write)
        worker.finish(HermesWorkerProtocol.Status.SUCCESS)
        val bytes = HermesWorkerProtocol.readReply(DataInputStream(transfer.toByteArray().inputStream()))
        val page = HermesWorkerProtocol.readPage(bytes, 0, 512)
        assertEquals(64, page.nextStart)
        assertEquals(70, page.total)
        assertEquals(HybridHermesFunction(63, "function 63", 191, 1), page.functions.last())
        assertThrows(IOException::class.java) { HermesWorkerProtocol.readPage(bytes, 64, 512) }
        assertThrows(IOException::class.java) { HermesWorkerProtocol.readPage(bytes, 0, 128) }
    }

    @Test
    fun interruptedAndOverQuotaOutputCannotPublishExistingFrames() {
        val transfer = ByteArrayOutputStream()
        val worker = HermesWorkerProtocol.Reply(transfer)
        worker.write("first line\n".toByteArray())
        assertThrows(EOFException::class.java) {
            HermesWorkerProtocol.readReply(DataInputStream(transfer.toByteArray().inputStream()))
        }
        val failure = assertThrows(HybridHermesException::class.java) {
            worker.write(ByteArray(HermesWorkerProtocol.MAX_OUTPUT_BYTES))
        }
        assertEquals(HybridHermesFailure.LIMIT, failure.reason)
        worker.finish(HermesWorkerProtocol.Status.LIMIT)
        val reply = assertThrows(HybridHermesException::class.java) {
            HermesWorkerProtocol.readReply(DataInputStream(transfer.toByteArray().inputStream()))
        }
        assertEquals(HybridHermesFailure.LIMIT, reply.reason)
    }

    @Test
    fun brokerChecksAnUntrustedChunkLengthBeforeReadingOrAllocatingIt() {
        val transfer = ByteArrayOutputStream()
        DataOutputStream(transfer).use { it.writeInt(Int.MAX_VALUE) }
        val failure = assertThrows(HybridHermesException::class.java) {
            HermesWorkerProtocol.readReply(DataInputStream(transfer.toByteArray().inputStream()))
        }
        assertEquals(HybridHermesFailure.LIMIT, failure.reason)
    }

    @Test
    fun exportsDisassemblyWithSeparatePathAndBundleProvenance() {
        val input = StagedInput(UUID.randomUUID(), directory.newFile("base.apk"), "base.apk", InputFormat.APK, 512)
        val bundle = HybridArtifact(
            HybridArtifactId(input.id, 0, "assets/renamed.dat"), HybridKind.HERMES, 512,
            hermesVersion = 98, hermesForm = HermesForm.EXECUTION,
        )
        val scan = HybridScan(HybridOutcome.COMPLETE, listOf(bundle), listOf(HybridPartCoverage(0, "base.apk", true)), emptyList())
        val request = HybridExportRequest.HermesDisassembly(scan, bundle, 3)
        val destination = ByteArrayOutputStream()
        val text = "Function #3\n0x0  Ret r0\n".toByteArray()
        writeHybridExport(input, request, destination, decode = { artifact, function ->
            assertEquals(bundle, artifact)
            assertEquals(3, function)
            text
        }) {}

        ZipInputStream(destination.toByteArray().inputStream()).use {
            val path = "disassembly/parts/1/functions/3.txt"
            assertEquals(path, it.nextEntry.name)
            assertArrayEquals(text, it.readBytes())
            assertEquals("manifest.json", it.nextEntry.name)
            val manifest = JSONObject(it.readBytes().toString(Charsets.UTF_8))
            val entry = manifest.getJSONArray("artifacts").getJSONObject(0)
            assertEquals("hermes_disassembly", entry.getString("kind"))
            assertEquals(path, entry.getString("exportPath"))
            assertEquals(3, entry.getInt("functionId"))
            assertEquals(98, entry.getInt("hermesVersion"))
            assertEquals(bundle.id.path, entry.getJSONObject("bundle").getString("originalPath"))
        }
    }
}
