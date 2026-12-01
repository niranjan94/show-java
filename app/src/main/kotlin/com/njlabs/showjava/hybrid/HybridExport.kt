package com.njlabs.showjava.hybrid

import com.njlabs.showjava.hybrid.hermes.HermesWorkerProtocol
import com.njlabs.showjava.inspection.ApkArchiveBudget
import com.njlabs.showjava.inspection.InspectionLimitException
import com.njlabs.showjava.results.writeProviderZip
import com.njlabs.showjava.storage.StagedInput
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

internal sealed interface HybridExportRequest {
    val scan: HybridScan

    data class Packaged(
        override val scan: HybridScan,
        val files: List<HybridArtifact>,
        val raw: Boolean,
    ) : HybridExportRequest

    data class MapSource(
        override val scan: HybridScan,
        val sources: HybridSources,
        val source: HybridMapSource,
    ) : HybridExportRequest

    data class HermesDisassembly(
        override val scan: HybridScan,
        val artifact: HybridArtifact,
        val functionId: Int,
    ) : HybridExportRequest
}

internal fun writeHybridExport(
    input: StagedInput,
    request: HybridExportRequest,
    destination: OutputStream,
    decode: (HybridArtifact, Int) -> ByteArray = { _, _ -> throw HybridInputUnavailable() },
    check: () -> Unit,
) {
    val limited = LimitedOutput(destination)
    if (request is HybridExportRequest.Packaged && request.raw) {
        val artifact = request.files.single()
        input.requireArtifact(artifact)
        input.openHybridPart(artifact.id.part, ApkArchiveBudget(HYBRID_OUTPUT_BYTES), check) { apk ->
            if (apk.fileSize(artifact.id.path) != artifact.size) throw HybridInputUnavailable()
            apk.copyEntry(artifact.id.path, limited, HYBRID_OUTPUT_BYTES)
        }
        return
    }

    writeProviderZip(limited) { zip ->
        val contents = LimitedOutput(zip)
        val manifest = when (request) {
            is HybridExportRequest.Packaged -> exportPackaged(input, request, zip, contents, check)
            is HybridExportRequest.MapSource -> exportMapSource(input, request, zip, contents, check)
            is HybridExportRequest.HermesDisassembly -> exportDisassembly(input, request, zip, contents, decode, check)
        }
        zip.putNextEntry(ZipEntry("manifest.json"))
        val scan = request.scan
        val metadata = JSONObject()
            .put("version", 1)
            .put("snapshotId", input.id.toString())
            .put("inputName", input.displayName)
            .put("scanOutcome", scan.outcome.name.lowercase())
            .put("parts", JSONArray().apply {
                for (part in scan.parts) put(
                    JSONObject().put("ordinal", part.ordinal).put("name", part.name).put("scanned", part.scanned)
                        .put("gaps", JSONObject().apply {
                            for ((reason, count) in part.gaps) put(reason.name.lowercase(), count)
                        }),
                )
            })
        contents.write(metadata.toString().dropLast(1).toByteArray(Charsets.UTF_8))
        contents.write(",\"artifacts\":[".toByteArray(Charsets.UTF_8))
        manifest.forEachIndexed { index, row ->
            check()
            if (index > 0) contents.write(','.code)
            contents.write(row().toString().toByteArray(Charsets.UTF_8))
        }
        contents.write("]}".toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}

private fun exportDisassembly(
    input: StagedInput,
    request: HybridExportRequest.HermesDisassembly,
    zip: ZipOutputStream,
    contents: LimitedOutput,
    decode: (HybridArtifact, Int) -> ByteArray,
    check: () -> Unit,
): List<() -> JSONObject> {
    val artifact = request.artifact
    input.requireArtifact(artifact)
    val version = artifact.requireHermesVersion()
    if (request.functionId < 0) throw HybridInputUnavailable()
    val bytes = decode(artifact, request.functionId)
    if (bytes.size > HermesWorkerProtocol.MAX_OUTPUT_BYTES) throw InspectionLimitException("Disassembly exceeds the output limit")
    check()
    val exportPath = "disassembly/parts/${artifact.id.part + 1}/functions/${request.functionId}.txt"
    zip.putNextEntry(ZipEntry(exportPath))
    contents.write(bytes)
    zip.closeEntry()
    return listOf({
        JSONObject()
            .put("kind", "hermes_disassembly")
            .put("exportPath", exportPath)
            .put("functionId", request.functionId)
            .put("hermesVersion", version)
            .put("bundle", manifestArtifact(artifact))
    })
}

private fun exportPackaged(
    input: StagedInput,
    request: HybridExportRequest.Packaged,
    zip: ZipOutputStream,
    contents: LimitedOutput,
    check: () -> Unit,
): List<() -> JSONObject> {
    val files = request.files.distinctBy { it.id }
    if (files.isEmpty() || files.size > 10_000) throw HybridInputUnavailable()
    var remaining = HYBRID_OUTPUT_BYTES
    files.forEach { file ->
        input.requireArtifact(file)
        if (file.size > remaining) throw InspectionLimitException("Selected files exceed the export limit")
        remaining -= file.size
    }

    val budget = ApkArchiveBudget(HYBRID_OUTPUT_BYTES)
    val manifest = mutableListOf<() -> JSONObject>()
    val groups = files.groupBy { it.id.part }.toSortedMap()
    for ((part, entries) in groups) {
        input.openHybridPart(part, budget, check) { apk ->
            entries.forEachIndexed { ordinal, artifact ->
                check()
                if (apk.fileSize(artifact.id.path) != artifact.size) throw HybridInputUnavailable()
                val name = exportFileName(artifact.id.path)
                val exportPath = "parts/${part + 1}/${ordinal + 1}/$name"
                zip.putNextEntry(ZipEntry(exportPath))
                apk.copyEntry(artifact.id.path, contents, contents.remaining)
                zip.closeEntry()
                manifest += {
                    manifestArtifact(artifact).put("exportPath", exportPath)
                }
            }
        }
    }
    return manifest
}

private fun exportMapSource(
    input: StagedInput,
    request: HybridExportRequest.MapSource,
    zip: ZipOutputStream,
    contents: LimitedOutput,
    check: () -> Unit,
): List<() -> JSONObject> {
    val (origin, map, bundle, _) = request.sources
    map?.let(input::requireArtifact)
    bundle?.let(input::requireArtifact)
    val source = request.source
    val text = source.text ?: throw HybridInputUnavailable()
    val exportPath = "map-sources/${source.ordinal + 1}/${exportFileName(source.name.orEmpty())}"
    zip.putNextEntry(ZipEntry(exportPath))
    contents.writer(Charsets.UTF_8).use { writer ->
        var offset = 0
        while (offset < text.length) {
            check()
            val length = minOf(4096, text.length - offset)
            writer.write(text, offset, length)
            offset += length
        }
    }
    zip.closeEntry()
    return listOf({
        JSONObject()
            .put("kind", "map_source")
            .put("exportPath", exportPath)
            .put("sourceOrdinal", source.ordinal)
            .put("sourceName", source.name ?: JSONObject.NULL)
            .put("sourceRoot", source.sourceRoot ?: JSONObject.NULL)
            .put("sectionOrdinals", JSONArray(source.sectionOrdinals))
            .put("association", origin.name.lowercase())
            .put("map", map?.let(::manifestArtifact) ?: JSONObject.NULL)
            .put("bundle", bundle?.let(::manifestArtifact) ?: JSONObject.NULL)
    })
}

private fun manifestArtifact(artifact: HybridArtifact): JSONObject = JSONObject()
    .put("kind", artifact.kind.name.lowercase())
    .put("originalPath", artifact.id.path)
    .put("partOrdinal", artifact.id.part)
    .put("sizeBytes", artifact.size)
    .put("compressedBytes", artifact.compressedSize ?: JSONObject.NULL)
    .put("classification", artifact.classification.name.lowercase())
    .put("hermesVersion", artifact.hermesVersion ?: JSONObject.NULL)
    .put("hermesForm", artifact.hermesForm?.name?.lowercase() ?: JSONObject.NULL)

private fun exportFileName(path: String): String {
    val name = path.substringAfterLast('/').map { char ->
        if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "._-") char else '_'
    }.joinToString("").take(100).trim('.')
    return if (name.isEmpty()) "file" else "entry-$name"
}

private class LimitedOutput(private val destination: OutputStream) : OutputStream() {
    var remaining = HYBRID_OUTPUT_BYTES
        private set

    override fun write(value: Int) {
        consume(1)
        destination.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        consume(length)
        destination.write(bytes, offset, length)
    }

    override fun flush() = destination.flush()

    private fun consume(bytes: Int) {
        if (bytes > remaining) throw InspectionLimitException("Hybrid export exceeds the output limit")
        remaining -= bytes
    }
}
