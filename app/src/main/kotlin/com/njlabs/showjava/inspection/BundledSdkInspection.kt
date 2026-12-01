package com.njlabs.showjava.inspection

import java.io.IOException

private const val MAX_SDK_DEX_ENTRIES = 64
private const val MAX_SDK_DEX_ENTRY_BYTES = 16 * 1024 * 1024
private const val MAX_SDK_DEX_TOTAL_BYTES = 128L * 1024 * 1024
private const val SDK_CHECK = "bundled-sdk.inventory"
private val packagedDex = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
private val sdkDescriptors = bundledSdkCatalog.flatMap { listOf(it.first, it.second) }.toSet()

internal fun inspectBundledSdks(
    packages: List<ScannedApk>,
    identity: ScannedApk?,
    completePartSet: Boolean,
    packageCoverage: List<InspectionCoverage>,
    checkpoint: () -> Unit,
): BundledSdkInventory {
    val archiveBudget = ApkArchiveBudget(inflatedLimit = MAX_SDK_DEX_TOTAL_BYTES)
    val matches = mutableMapOf<String, BundledSdkEvidence>()
    val splitCounts = packages.mapNotNull(ScannedApk::rawSplitName).groupingBy { it }.eachCount()
    val packageName = identity?.rawPackageName
    val signers = identity?.part?.knownSigners()
    val duplicateEntryParts = packageCoverage.filter { it.checkId == "package.duplicates" }
        .mapTo(mutableSetOf(), InspectionCoverage::partOrdinal)
    val coverage = mutableListOf<InspectionCoverage>()
    fun gap(part: Int, message: String) {
        coverage += InspectionCoverage(SDK_CHECK, InspectionArea.PACKAGE, message, part)
    }
    var complete = completePartSet
    var entries = 0
    for (archive in packages) {
        checkpoint()
        val part = archive.part
        val file = archive.input.file
        if (part.status != PartStatus.SCANNED || file == null || packageName == null ||
            archive.rawPackageName != packageName || (part.role == PartRole.BASE && archive != identity) ||
            archive.rawSplitName?.let { splitCounts.getValue(it) > 1 } == true
        ) {
            complete = false
            continue
        }
        val partSigners = part.knownSigners()
        if (signers != null && partSigners != null && partSigners != signers) {
            gap(part.ordinal, "Bundled SDK inspection skipped a part with a different signing identity.")
            continue
        }
        if (part.dex.none(packagedDex::matches) && part.ordinal !in duplicateEntryParts) continue

        var firstUnreadable: String? = null
        try {
            BoundedApk.open(file, archiveBudget, checkpoint).use { apk ->
                val paths = apk.names.filter(packagedDex::matches).sorted()
                for (path in paths) {
                    checkpoint()
                    if (entries == MAX_SDK_DEX_ENTRIES) throw SdkDexEntryLimit()
                    entries++
                    try {
                        val bytes = apk.read(path, MAX_SDK_DEX_ENTRY_BYTES) ?: throw IOException("Missing DEX entry")
                        for (descriptor in matchDexClassDescriptors(bytes, sdkDescriptors, checkpoint)) {
                            matches.putIfAbsent(descriptor, BundledSdkEvidence(part.ordinal, path, descriptor))
                        }
                    } catch (_: IOException) {
                        if (firstUnreadable == null) firstUnreadable = path
                    }
                }
            }
        } catch (_: SdkDexEntryLimit) {
            gap(part.ordinal, "The bundled SDK DEX entry limit was reached.")
            break
        } catch (_: IOException) {
            gap(part.ordinal, "The archive could not be opened for bundled SDK inspection.")
        }
        firstUnreadable?.let { path ->
            gap(part.ordinal, "Bundled SDK inspection could not read or check all DEX class definitions, including $path.")
        }
    }

    return BundledSdkInventory(bundledSdkCatalog.mapNotNull { signature ->
        val first = matches[signature.first] ?: return@mapNotNull null
        val second = matches[signature.second] ?: return@mapNotNull null
        BundledSdkMatch(signature.id, signature.name, signature.vendor, signature.purpose, listOf(first, second))
    }, complete && coverage.isEmpty(), coverage)
}

private val ScannedApk.rawPackageName: String?
    get() = manifest?.root?.get("package")?.text?.takeIf(String::isNotBlank)

private fun InspectionPart.knownSigners(): Set<String>? = signing?.takeIf { it.signerSetKnown }
    ?.fingerprints?.toSet()?.takeIf(Set<String>::isNotEmpty)

private class SdkDexEntryLimit : IOException()
