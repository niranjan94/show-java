package com.njlabs.showjava.hybrid

import com.njlabs.showjava.storage.InputDocument
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.InstalledApkSet
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedInputStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class HybridInventoryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun scansBaseAndSplitWithIdenticalPathsAndExportsOriginalBytes() = runBlocking {
        val base = temporary.newFile("base.apk")
        val feature = temporary.newFile("feature.apk")
        val path = "assets/public/chunk.js"
        val rawBase = "const base = 'é';\r\n".toByteArray()
        val rawFeature = "const split = true;\n".toByteArray()
        val renamed = hermes(0xf1234567)
        writeApk(base, path to rawBase, "assets/capacitor.config.json" to "{}".toByteArray())
        writeApk(feature, path to rawFeature, "assets/media/blob.png" to renamed)
        val store = StagedInputStore({ temporary.root.resolve("snapshots") })
        val input = store.stageInstalledApp { InstalledApkSet("Hybrid", listOf(base, feature)) {} }

        val updates = mutableListOf<HybridScan>()
        val scan = scanHybrid(input, onProgress = updates::add)
        assertEquals(HybridOutcome.COMPLETE, scan.outcome)
        assertEquals(listOf("base.apk", "feature.apk"), scan.parts.map { it.name })
        assertEquals(listOf(HybridFramework.CAPACITOR), scan.evidence.map { it.framework }.distinct())
        val chunks = scan.artifacts.filter { it.id.path == path }
        assertEquals(listOf(0, 1), chunks.map { it.id.part })
        assertNotEquals(chunks[0].id.key, chunks[1].id.key)
        assertTrue(updates.first().artifacts.isNotEmpty())
        assertFalse(updates.first().parts.first().scanned)
        val bytecode = scan.artifacts.single { it.kind == HybridKind.HERMES }
        assertEquals(0xf1234567, bytecode.hermesVersion)
        assertEquals(HermesForm.EXECUTION, bytecode.hermesForm)

        val output = ByteArrayOutputStream()
        writeHybridExport(input, HybridExportRequest.Packaged(scan, chunks + bytecode, false), output) {}
        val zip = zipFiles(output.toByteArray())
        val manifest = JSONObject(zip.getValue("manifest.json").toString(Charsets.UTF_8))
        assertEquals(1, manifest.getInt("version"))
        assertEquals(input.id.toString(), manifest.getString("snapshotId"))
        assertEquals("complete", manifest.getString("scanOutcome"))
        val files = manifest.getJSONArray("artifacts")
        val entries = listOf(rawBase, rawFeature, renamed)
        for (index in entries.indices) {
            val entry = files.getJSONObject(index)
            val exported = entry.getString("exportPath")
            val part = if (index == 0) 0 else 1
            assertTrue(exported.startsWith("parts/${part + 1}/"))
            assertEquals(part, entry.getInt("partOrdinal"))
            assertArrayEquals(entries[index], zip.getValue(exported))
        }
        val raw = ByteArrayOutputStream()
        writeHybridExport(input, HybridExportRequest.Packaged(scan, listOf(bytecode), true), raw) {}
        assertArrayEquals(renamed, raw.toByteArray())
    }

    @Test
    fun discoversFrameworkEvidenceAndLeavesGenericWebWithoutAFramework() {
        val apk = temporary.newFile("frameworks.apk")
        writeApk(
            apk,
            "assets/index.android.bundle" to "console.log('release');".toByteArray(),
            "assets/custom.data" to hermes(96),
            "assets/app.manifest" to "{}".toByteArray(),
            "assets/www/cordova.js" to "var cordova = {};".toByteArray(),
            "assets/public/assets/47.js" to "let ionic = {};".toByteArray(),
            "assets/public/index.html" to "<html><ion-app></ion-app></html>".toByteArray(),
            "assets/capacitor.plugins.json" to "[]".toByteArray(),
            "assets/app/bundle.js" to "var native = {};".toByteArray(),
            "lib/arm64-v8a/libNativeScript.so" to byteArrayOf(0),
            "assets/custom-metro.bundle" to "var __BUNDLE_START_TIME__ = 0;".toByteArray(),
        )
        val scan = scanHybrid(staged(apk))
        assertEquals(HybridOutcome.COMPLETE, scan.outcome)
        assertEquals(HybridFramework.entries.toSet(), scan.evidence.map { it.framework }.toSet())
        assertEquals(5, scan.artifacts.count { it.kind == HybridKind.JAVASCRIPT })
        assertEquals(1, scan.artifacts.count { it.kind == HybridKind.HERMES })
        assertNull(staged(apk).hybridHint())

        val generic = temporary.newFile("webview.apk")
        writeApk(generic, "assets/site/index.html" to "<html></html>".toByteArray())
        val genericScan = scanHybrid(staged(generic))
        assertEquals(HybridKind.WEB, genericScan.artifacts.single().kind)
        assertTrue(genericScan.evidence.isEmpty())

        val javaOnly = temporary.newFile("java.apk")
        writeApk(javaOnly, "classes.dex" to byteArrayOf(0))
        val empty = scanHybrid(staged(javaOnly))
        assertEquals(HybridOutcome.COMPLETE, empty.outcome)
        assertTrue(empty.parts.single().scanned)
        assertTrue(empty.artifacts.isEmpty())
    }

    @Test
    fun keepsValidFilesWhenNamesAreUnsafeAmbiguousOrUnprobed() {
        val file = temporary.newFile("duplicates.apk")
        writeApk(
            file,
            "assets/one.js" to byteArrayOf(1),
            "assets/two.js" to byteArrayOf(2),
            "../outside.js" to "raw".toByteArray(),
            "assets/" + "x".repeat(4100) + ".js" to "long".toByteArray(),
            "assets/feature.js" to "let readable = true;".toByteArray(),
        )
        val original = file.readBytes()
        val oldName = "assets/two.js".toByteArray()
        val newName = "assets/one.js".toByteArray()
        for (offset in 0..original.size - oldName.size) {
            if (oldName.indices.all { original[offset + it] == oldName[it] }) newName.copyInto(original, offset)
        }
        file.writeBytes(original)

        val input = staged(file)
        val scan = scanHybrid(input, probeBytes = 0)
        assertEquals(HybridOutcome.PARTIAL, scan.outcome)
        val valid = scan.artifacts.single()
        assertEquals("assets/feature.js", valid.id.path)
        assertEquals(mapOf(HybridGap.UNSAFE_PATH to 2, HybridGap.DUPLICATE to 1, HybridGap.PROBE_LIMIT to 1),
            scan.parts.single().gaps)
        assertEquals("let readable = true;", previewHybrid(input, valid, 0, formatted = false) {}.document.copyText {})
        val output = ByteArrayOutputStream()
        writeHybridExport(input, HybridExportRequest.Packaged(scan, listOf(valid), raw = true), output) {}
        assertArrayEquals("let readable = true;".toByteArray(), output.toByteArray())
    }

    @Test
    fun reportsUnreadablePartsArchiveCeilingsAndCancellation() {
        val directory = temporary.newFolder("parts")
        val base = directory.resolve("base.apk")
        writeApk(base, "assets/app/app.js" to "const app = {};".toByteArray())
        val input = staged(directory, apkCount = 2)
        assertEquals(HybridOutcome.PARTIAL, scanHybrid(input).outcome)
        val skipped = scanHybrid(input).parts.last()
        assertFalse(skipped.scanned)
        assertEquals(1, skipped.gaps[HybridGap.UNREADABLE])
        assertEquals(HybridOutcome.CANCELLED, scanHybrid(input, cancelled = { true }).outcome)

        val oversized = temporary.newFile("huge-index.apk")
        val directoryBytes = 16 * 1024 * 1024 + 1
        val end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x06054b50).putShort(0).putShort(0).putShort(1).putShort(1)
            .putInt(directoryBytes).putInt(0).putShort(0).array()
        java.io.RandomAccessFile(oversized, "rw").use {
            it.seek(directoryBytes.toLong())
            it.write(end)
        }
        val failed = scanHybrid(staged(oversized))
        assertEquals(HybridOutcome.FAILED, failed.outcome)
        assertEquals(1, failed.parts.single().gaps[HybridGap.ARCHIVE_LIMIT])
    }

    @Test
    fun segmentedMinifiedPreviewPreservesUtf8AndCrLfAcrossBoundaries() {
        val text = "x".repeat(HYBRID_SEGMENT_BYTES - 2) + "🛰" +
            "y".repeat(HYBRID_SEGMENT_BYTES - 3) + "\r\nend"
        val bytes = text.toByteArray()
        val file = temporary.newFile("minified.apk")
        writeApk(file, "assets/bundle.js" to bytes)
        val input = staged(file)
        val artifact = scanHybrid(input).artifacts.single()
        val first = previewHybrid(input, artifact, 0, false) {}
        assertEquals(3, first.segmentCount)
        assertEquals(HYBRID_SEGMENT_BYTES.toLong() - 2, first.endExclusive)
        assertTrue(first.document.rowCount > 1)
        assertEquals(1L, first.document.lineCount)
        val all = (0 until first.segmentCount).map { previewHybrid(input, artifact, it, false) {} }
        assertEquals(bytes.size.toLong(), all.last().endExclusive)
        assertEquals(all.dropLast(1).map { it.endExclusive }, all.drop(1).map { it.start })
        assertEquals(text, all.joinToString("") { requireNotNull(it.document.copyText {}) })
    }

    @Test
    fun replacementRetiresSnapshotsAfterTheLastReaderCloses() = runBlocking {
        val root = temporary.newFolder()
        val first = temporary.newFile("first.apk")
        val second = temporary.newFile("second.apk")
        writeApk(first, "assets/first.js" to "var first = 1;".toByteArray())
        writeApk(second, "assets/second.js" to "var second = 1;".toByteArray())
        val store = StagedInputStore({ root })
        val previous = store.stage { InputDocument(first.name, { null }, first::inputStream) }
        val acquired = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reader = launch {
            store.withInput(previous.id) { input ->
                acquired.complete(Unit)
                release.await()
                assertTrue(input.file.isFile)
            }
        }
        acquired.await()
        val replacement = store.stage { InputDocument(second.name, { null }, second::inputStream) }
        assertEquals(replacement, store.load())
        assertNull(store.withInput(previous.id) { true })
        assertTrue(previous.file.isFile)
        reader.cancelAndJoin()
        assertFalse(previous.file.exists())
        assertEquals(replacement.id, store.withInput(replacement.id) { it.id })
    }

    private fun staged(file: File, apkCount: Int = 1): StagedInput =
        StagedInput(UUID.randomUUID(), file, file.name, InputFormat.APK, file.length(), apkCount)

    private fun hermes(version: Long): ByteArray = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        .putLong(0x1F1903C103BC1FC6).putInt(version.toInt()).array()

    private fun writeApk(file: File, vararg entries: Pair<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun zipFiles(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
            }
        }
    }
}
