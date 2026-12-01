package com.njlabs.showjava.hybrid

import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.StagedInput
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class HybridSourceAssociationTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun exactReferencesStayInTheirApkPartAndRecognizeExtensionFreeMaps() {
        val bundlePath = "assets/app/scripts/bundle.js"
        val mapPath = "assets/app/maps/bundle-data"
        val code = "const app=1;\n//#sourceMappingURL=../maps/bundle-data"
        val input = split(
            mapOf(bundlePath to code, mapPath to sourceMap("base source")),
            mapOf(bundlePath to code, mapPath to sourceMap("split source"), "assets/app/manual.map" to sourceMap("manual")),
        )
        val scan = scanHybrid(input)
        assertFalse(scan.artifacts.any { it.id.path == mapPath })
        val baseBundle = scan.artifacts.single { it.id.path == bundlePath && it.id.part == 0 }
        val splitBundle = scan.artifacts.single { it.id.path == bundlePath && it.id.part == 1 }
        val base = load(input, baseBundle, scan)
        val split = load(input, splitBundle, scan)
        assertEquals(HybridMapOrigin.REFERENCED, base?.origin)
        assertEquals(0, base?.map?.id?.part)
        assertEquals("base source", base?.sources?.single()?.text)
        assertEquals(HybridMapOrigin.REFERENCED, split?.origin)
        assertEquals(1, split?.map?.id?.part)
        assertEquals("split source", split?.sources?.single()?.text)

        val manual = scan.artifacts.single { it.id.path == "assets/app/manual.map" }
        val associated = load(input, baseBundle, scan, manual)
        assertEquals(HybridMapOrigin.USER_ASSOCIATED, associated?.origin)
        assertEquals(manual.id, associated?.map?.id)
        assertEquals(baseBundle.id, associated?.bundle?.id)
    }

    @Test
    fun distinguishesInlineAdjacentAndExactManualMatchesAndKeepsExternalReferencesInert() {
        val encoded = Base64.getEncoder().encodeToString(sourceMap("inline").encodeToByteArray())
        val input = standalone(
            mapOf(
                "assets/inline.js" to "const app=1;\n//# sourceMappingURL=data:application/json;base64,$encoded",
                "assets/adjacent.js" to "const app=2;",
                "assets/adjacent.js.map" to sourceMap("adjacent"),
                "assets/external.js" to "const app=3;\n//# sourceMappingURL=https://invalid.example/external.map",
                "assets/external.map" to sourceMap("external"),
                "assets/referenced.js" to "const app=4;\n//# sourceMappingURL=target.map",
                "assets/target.map" to sourceMap("referenced"),
            ),
        )
        val scan = scanHybrid(input)
        fun artifact(name: String) = scan.artifacts.single { it.id.path == "assets/$name" }

        val inline = load(input, artifact("inline.js"), scan)
        assertEquals(HybridMapOrigin.INLINE, inline?.origin)
        assertNull(inline?.map)
        assertEquals("inline", inline?.sources?.single()?.text)
        assertEquals(HybridMapOrigin.ADJACENT, load(input, artifact("adjacent.js"), scan)?.origin)
        assertNull(load(input, artifact("external.js"), scan))
        assertEquals(
            HybridMapOrigin.REFERENCED,
            load(input, artifact("referenced.js"), scan, artifact("target.map"))?.origin,
        )
    }

    @Test
    fun exportsMapTextWithProvenanceAndKeepsFormattedBundleBytesRaw() {
        val script = "function render(){return {a:1,b:2};}"
        val text = "export const App = () => <main />;"
        val input = standalone(
            mapOf(
                "assets/bundle.js" to script,
                "assets/bundle.js.map" to sourceMap(text),
            ),
        )
        val scan = scanHybrid(input)
        val bundle = scan.artifacts.single { it.kind == HybridKind.JAVASCRIPT }
        val preview = previewHybrid(input, bundle, 0, formatted = true) {}
        assertTrue(preview.formatted)
        assertTrue(checkNotNull(preview.document.copyText {}).contains("\n"))
        val raw = ByteArrayOutputStream()
        writeHybridExport(input, HybridExportRequest.Packaged(scan, listOf(bundle), raw = true), raw) {}
        assertArrayEquals(script.encodeToByteArray(), raw.toByteArray())

        val sources = checkNotNull(load(input, bundle, scan))
        val output = ByteArrayOutputStream()
        writeHybridExport(input, HybridExportRequest.MapSource(scan, sources, sources.sources.single()), output) {}
        val entries = buildMap {
            ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes().decodeToString())
                }
            }
        }
        val manifest = JSONObject(checkNotNull(entries["manifest.json"])).getJSONArray("artifacts").getJSONObject(0)
        assertEquals("map_source", manifest.getString("kind"))
        assertEquals("adjacent", manifest.getString("association"))
        assertEquals(0, manifest.getInt("sourceOrdinal"))
        assertEquals("../../App.tsx", manifest.getString("sourceName"))
        assertEquals("assets/bundle.js.map", manifest.getJSONObject("map").getString("originalPath"))
        assertEquals("assets/bundle.js", manifest.getJSONObject("bundle").getString("originalPath"))
        val exportPath = manifest.getString("exportPath")
        assertTrue(exportPath.startsWith("map-sources/1/"))
        assertEquals(text, entries[exportPath])
    }

    private fun load(input: StagedInput, bundle: HybridArtifact, scan: HybridScan, map: HybridArtifact? = null) =
        loadHybridSources(input, bundle, map, scan.artifacts) {}

    private fun sourceMap(text: String): String =
        """{"version":3,"sources":["../../App.tsx"],"sourcesContent":["$text"],"mappings":"AAAA"}"""

    private fun standalone(entries: Map<String, String>): StagedInput {
        val file = directory.newFile("bundle.apk")
        writeApk(file, entries)
        return StagedInput(UUID.randomUUID(), file, file.name, InputFormat.APK, file.length())
    }

    private fun split(base: Map<String, String>, split: Map<String, String>): StagedInput {
        val folder = directory.newFolder("apk-set")
        val files = listOf(File(folder, "base.apk"), File(folder, "split-1.apk"))
        files.zip(listOf(base, split)).forEach { (file, entries) -> writeApk(file, entries) }
        return StagedInput(
            UUID.randomUUID(), folder, "fixture.apk", InputFormat.APK, files.sumOf(File::length),
            apkCount = files.size, apkPartNames = listOf("base.apk", "split_feature.apk"),
        )
    }

    private fun writeApk(file: File, entries: Map<String, String>) {
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (path, text) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }
}
