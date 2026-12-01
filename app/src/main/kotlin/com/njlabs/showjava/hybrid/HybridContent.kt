package com.njlabs.showjava.hybrid

import com.njlabs.showjava.inspection.ApkArchiveBudget
import com.njlabs.showjava.inspection.BoundedApk
import com.njlabs.showjava.inspection.InspectionLimitException
import com.njlabs.showjava.results.SourceDocument
import com.njlabs.showjava.storage.StagedInput
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal const val HYBRID_SEGMENT_BYTES = 64 * 1024
internal const val HYBRID_PREVIEW_BYTES = 32L * 1024 * 1024
internal const val HYBRID_OUTPUT_BYTES = 128L * 1024 * 1024

internal data class HybridPreview(
    val document: SourceDocument,
    val start: Long,
    val endExclusive: Long,
    val segmentCount: Int,
    val limited: Boolean,
    val formatted: Boolean = false,
)

internal enum class HybridMapOrigin { PACKAGED, REFERENCED, ADJACENT, INLINE, USER_ASSOCIATED }

internal data class HybridSources(
    val origin: HybridMapOrigin,
    val map: HybridArtifact?,
    val bundle: HybridArtifact?,
    val sources: List<HybridMapSource>,
)

internal class HybridBusyException : IOException()
internal class HybridFormatUnavailable : IOException()
internal class HybridInputUnavailable : IOException()

internal fun boundedHybridCheckpoint(checkpoint: () -> Unit): () -> Unit {
    val start = TimeSource.Monotonic.markNow()
    return {
        checkpoint()
        if (start.elapsedNow() >= 30.seconds) throw InspectionLimitException("Hybrid operation exceeded its time limit")
    }
}

internal fun <T> StagedInput.openHybridPart(
    part: Int,
    budget: ApkArchiveBudget,
    checkpoint: () -> Unit,
    action: (BoundedApk) -> T,
): T {
    val file = files.getOrNull(part) ?: throw HybridInputUnavailable()
    return BoundedApk.openHybrid(file, budget, checkpoint).use(action)
}

internal fun StagedInput.requireArtifact(artifact: HybridArtifact) {
    if (artifact.id.snapshot != id || artifact.id.part !in 0 until apkCount ||
        !safeHybridPath(artifact.id.path) || artifact.size < 0
    ) throw HybridInputUnavailable()
}

internal fun previewHybrid(
    input: StagedInput,
    artifact: HybridArtifact,
    segment: Int,
    formatted: Boolean,
    check: () -> Unit,
): HybridPreview {
    input.requireArtifact(artifact)
    if (!artifact.textPreview) throw IOException("No text preview is available")
    val path = artifact.id.path
    return input.openHybridPart(artifact.id.part, ApkArchiveBudget(HYBRID_PREVIEW_BYTES + 8), check) { apk ->
        if (apk.fileSize(path) != artifact.size) throw HybridInputUnavailable()
        if (!formatted) {
            textPreview(artifact.size, segment, check) { offset, length -> apk.readSlice(path, offset, length) }
        } else {
            if (artifact.kind != HybridKind.JAVASCRIPT || artifact.size > HYBRID_FORMAT_INPUT_BYTES) {
                throw HybridFormatUnavailable()
            }
            val original = apk.read(path, HYBRID_FORMAT_INPUT_BYTES) ?: throw HybridInputUnavailable()
            val result = HybridJavaScriptFormatter.format(original.toString(Charsets.UTF_8), check)
                ?: throw HybridFormatUnavailable()
            val bytes = result.toByteArray(Charsets.UTF_8)
            previewHybridText(bytes, segment, check).copy(formatted = true)
        }
    }
}

internal fun previewHybridText(bytes: ByteArray, segment: Int, check: () -> Unit): HybridPreview =
    textPreview(bytes.size.toLong(), segment, check) { offset, length ->
        bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
    }

private fun textPreview(
    size: Long,
    segment: Int,
    check: () -> Unit,
    slice: (Long, Int) -> ByteArray,
): HybridPreview {
    val ceiling = minOf(size, HYBRID_PREVIEW_BYTES)
    val segmentCount = ((ceiling - 1).coerceAtLeast(0) / HYBRID_SEGMENT_BYTES + 1).toInt()
    if (segment !in 0 until segmentCount) throw IOException("Preview segment is out of range")
    val start = segment.toLong() * HYBRID_SEGMENT_BYTES
    val end = minOf(ceiling, start + HYBRID_SEGMENT_BYTES)
    val offset = (start - 3).coerceAtLeast(0)
    val bytes = slice(offset, (end - offset + minOf(size - end, 1)).toInt())
    val from = bytes.textBoundary((start - offset).toInt())
    val to = bytes.textBoundary((end - offset).toInt())
    val document = SourceDocument.textSegment(bytes.copyOfRange(from, to), check)
    return HybridPreview(document, offset + from, offset + to, segmentCount, size > ceiling)
}

private fun ByteArray.textBoundary(index: Int): Int {
    if (index >= size) return size
    if (index > 0 && this[index - 1] == 13.toByte() && this[index] == 10.toByte()) return index - 1
    var next = index
    while (next > maxOf(0, index - 3) && (this[next].toInt() and 0xc0) == 0x80) next--
    return next
}

internal fun loadHybridSources(
    input: StagedInput,
    artifact: HybridArtifact,
    selectedMap: HybridArtifact?,
    inventory: List<HybridArtifact>,
    check: () -> Unit,
): HybridSources? {
    input.requireArtifact(artifact)
    val budget = ApkArchiveBudget(HYBRID_PREVIEW_BYTES + HYBRID_MAP_BYTES)
    fun readMap(map: HybridArtifact, bundle: HybridArtifact?, origin: HybridMapOrigin): HybridSources {
        input.requireArtifact(map)
        require(map.kind == HybridKind.MAP)
        if (map.size > HYBRID_MAP_BYTES) throw HybridMapException(HybridMapFailure.LIMIT)
        val bytes = try {
            input.openHybridPart(map.id.part, budget, check) { apk ->
                if (apk.fileSize(map.id.path) != map.size) throw HybridInputUnavailable()
                apk.read(map.id.path, HYBRID_MAP_BYTES) ?: throw HybridInputUnavailable()
            }
        } catch (error: InspectionLimitException) {
            throw HybridMapException(HybridMapFailure.LIMIT, error)
        }
        return HybridSources(origin, map, bundle, HybridSourceMaps.parse(bytes, check).sources)
    }

    if (artifact.kind == HybridKind.MAP) return readMap(artifact, null, HybridMapOrigin.PACKAGED)
    require(artifact.kind == HybridKind.JAVASCRIPT)
    val path = artifact.id.path
    fun mapAt(name: String): HybridArtifact? = inventory.firstOrNull {
        it.kind == HybridKind.MAP && it.id.part == artifact.id.part && it.id.path == name
    }
    val reference = try {
        if (artifact.size !in 1..HYBRID_PREVIEW_BYTES) null else {
            val offset = (artifact.size - HYBRID_MAP_TAIL_BYTES).coerceAtLeast(0)
            input.openHybridPart(artifact.id.part, budget, check) { apk ->
                if (apk.fileSize(path) != artifact.size) throw HybridInputUnavailable()
                HybridSourceMaps.reference(apk.readSlice(path, offset, HYBRID_MAP_TAIL_BYTES).toString(Charsets.UTF_8))
            }
        }
    } catch (error: IOException) {
        if (selectedMap == null) throw error
        null
    }
    val referencedPath = reference?.let { HybridSourceMaps.packagedPath(path, it) }?.takeIf(::safeHybridPath)
    if (selectedMap != null) {
        val origin = if (selectedMap.id.path == referencedPath && selectedMap.id.part == artifact.id.part) {
            HybridMapOrigin.REFERENCED
        } else {
            HybridMapOrigin.USER_ASSOCIATED
        }
        return readMap(selectedMap, artifact, origin)
    }
    if (reference != null) {
        HybridSourceMaps.inlineBytes(reference, check)?.let { bytes ->
            return HybridSources(
                HybridMapOrigin.INLINE, null, artifact, HybridSourceMaps.parse(bytes, check).sources,
            )
        }
        val referencedMap = referencedPath?.let { name ->
            mapAt(name) ?: input.openHybridPart(artifact.id.part, budget, check) { apk ->
                if (name in apk.duplicates) throw IOException("Duplicate archive entry")
                apk.fileSize(name)?.let { size ->
                    HybridArtifact(
                        HybridArtifactId(input.id, artifact.id.part, name), HybridKind.MAP, size,
                        textPreview = true, compressedSize = apk.compressedSize(name),
                        classification = HybridClassification.SOURCE_MAP_REFERENCE,
                    )
                }
            }
        }
        referencedMap?.let { map ->
            return readMap(map, artifact, HybridMapOrigin.REFERENCED)
        }
    }
    return mapAt("$path.map")?.let { readMap(it, artifact, HybridMapOrigin.ADJACENT) }
}
