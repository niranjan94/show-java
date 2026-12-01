package com.njlabs.showjava.inspection

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

internal const val MANIFEST_PATH = "AndroidManifest.xml"
internal const val XML_LIMIT = 1536 * 1024

internal fun inspectApk(
    input: InspectionInput,
    checkpoint: () -> Unit = {},
    progress: (Int, Int) -> Unit = { _, _ -> },
    permissionType: (String) -> String? = { null },
): InspectionReport {
    if (input.parts.size !in 1..1024) throw InspectionLimitException("APK part count exceeds the scan limit")
    require(input.parts.map { it.ordinal }.distinct().size == input.parts.size)
    val sink = InspectionFacts()
    val archiveBudget = ApkArchiveBudget()
    val signingBudget = SigningReadBudget()
    val xmlBudget = ApkXmlBudget()
    var inputBytes = 0L
    val packages = input.parts.sortedBy { it.ordinal }.mapIndexed { index, part ->
        checkpoint()
        val inspected = inspectPart(part, sink, archiveBudget, signingBudget, xmlBudget, checkpoint) { bytes ->
            inputBytes += bytes
            if (inputBytes > 2L * 1024 * 1024 * 1024) throw InspectionLimitException("APK set size exceeds the scan limit")
        }
        progress(index + 1, input.parts.size)
        inspected
    }
    val roots = packages.filter { it.part.role == PartRole.BASE }
    val base = roots.singleOrNull()
    if (roots.size > 1) {
        sink.unresolved("package.base", InspectionArea.PACKAGE, "Multiple parts identify themselves as the base APK.")
    }
    val identity = base ?: packages.firstOrNull { it.manifest != null }
    val name = identity?.packageName ?: input.installedPackage?.let(::safeDisplay)
    val sdk = sdkContext(base, sink)
    val version = packageVersion(identity?.manifest?.root)
    val splitNames = packages.mapNotNull { it.part.splitName }.groupingBy { it }.eachCount()
    val missing = mutableListOf<InspectionPart>()
    var unknownCount = false
    if (base == null && packages.any { it.part.role == PartRole.SPLIT }) {
        unknownCount = true
        if (packages.none { it.input.ordinal == 0 && it.part.status != PartStatus.SCANNED }) {
            missing += InspectionPart(nextOrdinal(packages, missing), "base.apk", null, PartRole.BASE, PartStatus.MISSING)
        }
        sink.unresolved("package.base", InspectionArea.PACKAGE, "The base APK is missing. Other expected splits are unknown.")
    }
    for (archive in packages) {
        checkpoint()
        if (archive.manifest == null) continue
        val root = archive.manifest.root
        if (archive.packageName != name || (input.installedPackage != null && archive.packageName != input.installedPackage)) {
            sink.unresolved(
                "package.identity", InspectionArea.PACKAGE, "This part declares a different package identity.", archive.part.ordinal,
                evidence = listOf(archive.evidence(root, "package")),
            )
        }
        if (archive.part.splitName?.let { splitNames.getValue(it) > 1 } == true) {
            sink.unresolved(
                "package.split-identity", InspectionArea.PACKAGE, "More than one APK declares this split name.", archive.part.ordinal,
                evidence = listOf(archive.evidence(root, "split")),
            )
        }
        val dependencies = root.children.filter { it.name == "uses-split" }.mapNotNull { it.android("name")?.text }
        val configForSplit = root["configForSplit"]?.text?.takeIf { it.isNotEmpty() }
        for (split in (dependencies + listOfNotNull(configForSplit)).distinct()) {
            checkpoint()
            if (splitNames.containsKey(split) || missing.any { it.splitName == split }) continue
            val display = safeDisplay(split)
            val ordinal = nextOrdinal(packages, missing)
            missing += InspectionPart(ordinal, display, display, PartRole.SPLIT, PartStatus.MISSING)
            sink.unresolved("package.split-dependency", InspectionArea.PACKAGE, "A referenced split is missing: " + display, ordinal)
        }
        if (root.android("isSplitRequired")?.boolean == true && packages.size == 1) {
            unknownCount = true
            sink.unresolved(
                "package.required-splits", InspectionArea.PACKAGE, "The manifest requires splits whose complete list is unavailable.",
                archive.part.ordinal, evidence = listOf(archive.evidence(root, "android:isSplitRequired")),
            )
        }
        val requiredTypes = root.android("requiredSplitTypes")?.text.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
        val availableTypes = packages.flatMap { part ->
            part.manifest?.root?.android("splitTypes")?.text.orEmpty().split(',').map(String::trim)
        }.toSet()
        if (requiredTypes.any { it !in availableTypes }) {
            unknownCount = true
            sink.unresolved(
                "package.required-split-types", InspectionArea.PACKAGE, "Required split types are missing or unresolved.",
                archive.part.ordinal, evidence = listOf(archive.evidence(root, "android:requiredSplitTypes")),
            )
        }
    }
    inspectPackageFacts(identity, name, version, sdk, sink)
    inspectSignerSets(packages, sink)
    val compatible = packages.filter { it.packageName == name }
    val settings = ManifestSettings(base, sdk, sink, permissionType)
    for (archive in packages) {
        checkpoint()
        archive.manifest?.let { settings.inspect(archive, checkpoint) }
    }
    inspectNetworkSettings(compatible, base, sdk, sink, archiveBudget, checkpoint, missing.isEmpty() && !unknownCount &&
        compatible.size == packages.size && compatible.all { it.part.status == PartStatus.SCANNED })
    val parts = packages.map(ScannedApk::part) + missing
    val bundledSdks = inspectBundledSdks(packages, identity, missing.isEmpty() && !unknownCount, sink.coverage, checkpoint)
    return InspectionReport(
        input.snapshotId,
        safeDisplay(input.displayName),
        name,
        version,
        sdk.min,
        sdk.target,
        parts,
        sink.facts.toList(),
        sink.findings.toList(),
        sink.coverage.toList(),
        expectedPartCount = parts.size.takeUnless { unknownCount },
        bundledSdks = bundledSdks,
    )
}

private fun inspectPart(
    input: InspectionInputPart,
    sink: InspectionFacts,
    archiveBudget: ApkArchiveBudget,
    signingBudget: SigningReadBudget,
    xmlBudget: ApkXmlBudget,
    checkpoint: () -> Unit,
    chargeInput: (Long) -> Unit,
): ScannedApk {
    val ordinal = input.ordinal
    val name = safeDisplay(input.sourceName)
    val empty = InspectionPart(ordinal, name, null, PartRole.UNKNOWN, PartStatus.MISSING)
    val file = input.file
    if (file == null) {
        sink.unresolved("package.part", InspectionArea.PACKAGE, "The expected APK file is missing.", ordinal)
        return ScannedApk(input, empty)
    }
    var fingerprint: String? = null
    return try {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) throw IOException("APK is not a regular file")
        chargeInput(attributes.size())
        fingerprint = apkFingerprint(file, attributes.size(), checkpoint)
        BoundedApk.open(file, archiveBudget, checkpoint).use { apk ->
            if (apk.duplicates.isNotEmpty()) {
                sink.unresolved("package.duplicates", InspectionArea.PACKAGE, "Archive entry paths are duplicated and ambiguous.", ordinal)
            }
            val members = apk.names.filterNot { it in apk.duplicates }
            val dex = members.filter { dexEntry.matches(it) }.sorted()
            val native = members.mapNotNull { entry ->
                nativeEntry.matchEntire(entry)?.let { it.groupValues[1] to it.groupValues[2] }
            }.groupBy({ it.first }, { it.second }).toSortedMap().mapValues { (_, files) -> files.sorted().map(::safeDisplay) }
            if (dex.size + native.values.sumOf { it.size } > 5000) {
                throw InspectionLimitException("APK inventory exceeds the scan limit")
            }
            val manifest = try {
                val bytes = apk.read(MANIFEST_PATH, XML_LIMIT) ?: throw IOException("Manifest is missing")
                parseApkXml(bytes, checkpoint, xmlBudget).also { xml ->
                    if (xml.root.name != "manifest") throw IOException("Invalid manifest root")
                }
            } catch (error: InspectionLimitException) {
                throw error
            } catch (_: IOException) {
                sink.unresolved("package.manifest", InspectionArea.PACKAGE, "The manifest is missing, ambiguous, or unreadable.", ordinal)
                null
            }
            val signing = inspectSigning(apk, file, signingBudget, checkpoint, verify = manifest != null)
            if (!signing.lineageResolved) {
                sink.unresolved(
                    "signing.lineage", InspectionArea.PACKAGE,
                    "Signature verification or signer lineage could not be confirmed for this part.", ordinal,
                )
            }
            val split = manifest?.root?.get("split")?.text?.takeIf(String::isNotBlank)?.let(::safeDisplay)
            val role = when {
                manifest == null -> PartRole.UNKNOWN
                split != null -> PartRole.SPLIT
                else -> PartRole.BASE
            }
            val status = if (manifest == null) PartStatus.UNREADABLE else PartStatus.SCANNED
            ScannedApk(input, InspectionPart(ordinal, name, split, role, status, fingerprint, dex, native, signing), manifest)
        }
    } catch (error: InspectionLimitException) {
        throw error
    } catch (_: NoSuchFileException) {
        sink.unresolved("package.part", InspectionArea.PACKAGE, "The expected APK file is missing.", ordinal)
        ScannedApk(input, empty)
    } catch (_: IOException) {
        sink.unresolved("package.part", InspectionArea.PACKAGE, "The APK archive could not be read.", ordinal)
        ScannedApk(input, empty.copy(status = PartStatus.UNREADABLE, sha256 = fingerprint))
    }
}

internal data class ScannedApk(
    val input: InspectionInputPart,
    val part: InspectionPart,
    val manifest: ApkXml? = null,
) {
    val packageName: String? get() = manifest?.root?.get("package")?.text?.takeIf(String::isNotBlank)?.let(::safeDisplay)
    val rawSplitName: String? get() = manifest?.root?.get("split")?.text?.takeIf(String::isNotBlank)
    val app: ApkXmlNode? get() = manifest?.root?.children?.singleOrNull { it.name == "application" }

    fun evidence(node: ApkXmlNode, highlight: String? = null): InspectionEvidence =
        xmlEvidence(part.ordinal, MANIFEST_PATH, node, manifest?.binary == true, highlight)
}

internal data class SdkContext(val min: Int?, val target: Int?) {
    fun display(): String = min?.let { "Android API " + it + "+" } ?: "Supported Android versions are unresolved"
}

private fun sdkContext(base: ScannedApk?, sink: InspectionFacts): SdkContext {
    val manifest = base?.manifest ?: return SdkContext(null, null)
    val node = manifest.root.children.singleOrNull { it.name == "uses-sdk" }
    val minimum = node?.android("minSdkVersion")
    val target = node?.android("targetSdkVersion")
    val min = minimum?.integer?.takeIf { it > 0 } ?: 1.takeIf { minimum == null }
    val activeTarget = target?.integer?.takeIf { it > 0 } ?: min.takeIf { target == null }
    if (min == null || activeTarget == null) {
        sink.unresolved("package.sdk", InspectionArea.PACKAGE, "One or more SDK levels could not be resolved.", base.part.ordinal,
            evidence = listOf(base.evidence(node ?: manifest.root)))
    }
    return SdkContext(min, activeTarget)
}

private fun packageVersion(node: ApkXmlNode?): String? {
    val name = node?.android("versionName")?.takeUnless { it.isReference }?.text
    val code = node?.android("versionCode")?.takeUnless { it.isReference }?.text
    val major = node?.android("versionCodeMajor")?.integer?.toLong()?.and(0xffffffffL)
    val combined = if (major != null && code?.toIntOrNull() != null) {
        ((major shl 32) or ((code.toIntOrNull() ?: 0).toLong() and 0xffffffffL)).toString()
    } else code
    return safeDisplay(listOfNotNull(name, combined).distinct().joinToString(" · ")).takeIf(String::isNotBlank)
}

private fun inspectPackageFacts(
    identity: ScannedApk?,
    name: String?,
    version: String?,
    sdk: SdkContext,
    sink: InspectionFacts,
) {
    val manifest = identity?.manifest?.root ?: return
    val entry = listOf(identity.evidence(manifest, "package"))
    val sdkNode = manifest.children.firstOrNull { it.name == "uses-sdk" } ?: manifest
    val ordinal = identity.part.ordinal
    name?.let { sink.fact("package.name", InspectionArea.PACKAGE, "Package name", it, ordinal, evidence = entry, kind = FactKind.PACKAGE) }
    version?.let {
        sink.fact("package.version", InspectionArea.PACKAGE, "Version", it, ordinal,
            evidence = listOf(identity.evidence(manifest, "android:versionName")), kind = FactKind.PACKAGE)
    }
    sdk.min?.let {
        sink.fact("package.min-sdk", InspectionArea.PACKAGE, "Minimum SDK", "API " + it, ordinal,
            evidence = listOf(identity.evidence(sdkNode, "android:minSdkVersion")), kind = FactKind.PACKAGE)
    }
    sdk.target?.let {
        sink.fact("package.target-sdk", InspectionArea.PACKAGE, "Target SDK", "API " + it, ordinal,
            evidence = listOf(identity.evidence(sdkNode, "android:targetSdkVersion")), kind = FactKind.PACKAGE)
    }
}

private fun inspectSignerSets(packages: List<ScannedApk>, sink: InspectionFacts) {
    val compared = packages.mapNotNull { entry ->
        entry.part.signing?.takeIf { it.fingerprints.isNotEmpty() && it.signerSetKnown }
            ?.fingerprints?.toSet()
    }
    if (compared.distinct().size > 1) {
        sink.finding("signing.mismatch", InspectionArea.PACKAGE, FindingState.REVIEW, "Signer mismatch",
            "Different signer fingerprints across APK parts", null, null,
            "The APK parts report different signing identities.", "Verify the app source and whether a signing rotation is expected.",
            emptyList(), "https://developer.android.com/studio/publish/app-signing")
    }
}

private fun nextOrdinal(packages: List<ScannedApk>, missing: List<InspectionPart>): Int =
    maxOf(packages.maxOf { it.part.ordinal }, missing.maxOfOrNull { it.ordinal } ?: 0) + 1

internal class InspectionFacts {
    val facts = mutableListOf<InspectionFact>()
    val findings = mutableListOf<InspectionFinding>()
    val coverage = mutableListOf<InspectionCoverage>()
    private val findingIds = mutableSetOf<Pair<String, String>>()

    fun fact(
        id: String,
        area: InspectionArea,
        title: String,
        value: String,
        part: Int?,
        applicability: String? = null,
        detail: String? = null,
        evidence: List<InspectionEvidence> = emptyList(),
        kind: FactKind = FactKind.OTHER,
        badge: FactBadge? = null,
        state: FindingState = FindingState.INFO,
    ) {
        if (facts.size >= 3500) throw InspectionLimitException("Report fact count exceeds the scan limit")
        facts += InspectionFact(id, area, title, safeDisplay(value), part, applicability, detail?.let(::safeDisplay), evidence, kind, badge, state)
    }

    fun finding(
        rule: String,
        area: InspectionArea,
        state: FindingState,
        title: String,
        observed: String?,
        guard: String?,
        applies: String?,
        why: String,
        check: String?,
        evidence: List<InspectionEvidence>,
        reference: String?,
        part: Int? = evidence.firstOrNull()?.partOrdinal,
    ) {
        if (findings.size >= 3000) throw InspectionLimitException("Report finding count exceeds the scan limit")
        val display = observed?.let(::safeDisplay)
        val locators = evidence.flatMap { listOf(it.partOrdinal.toString(), it.entryPath, it.position, it.highlight.orEmpty()) }
        val key = (listOf(part.toString(), state.name, display.orEmpty(), applies.orEmpty()) + locators).joinToString("\u0000")
        val evidenceId = sha256(key.toByteArray()).take(24)
        if (findingIds.add(rule to evidenceId)) {
            findings += InspectionFinding(rule, evidenceId, state, area, title, display,
                guard?.let(::safeDisplay), applies, why, check, evidence, reference, part)
        }
    }

    fun unresolved(
        rule: String,
        area: InspectionArea,
        message: String,
        ordinal: Int? = null,
        evidence: List<InspectionEvidence> = emptyList(),
        reference: String? = null,
    ) {
        if (coverage.size >= 1024) throw InspectionLimitException("Report coverage count exceeds the scan limit")
        val info = InspectionCoverage(rule, area, safeDisplay(message), ordinal)
        if (info !in coverage) {
            coverage += info
            finding(rule, area, FindingState.NOT_CHECKED, unresolvedTitle(rule), null, null, null,
                safeDisplay(message), null, evidence, reference, ordinal)
        }
    }
}

private fun unresolvedTitle(rule: String): String = when {
    rule.startsWith("component.") -> "Entry point not fully checked"
    rule.startsWith("permission.") -> "Permission not fully checked"
    rule.startsWith("network.") -> "Network policy not fully checked"
    rule.startsWith("config.") -> "App setting not fully checked"
    rule.startsWith("signing.") -> "Signing identity not fully checked"
    else -> "APK coverage incomplete"
}

internal fun xmlEvidence(
    ordinal: Int,
    path: String,
    node: ApkXmlNode,
    reconstructed: Boolean,
    highlight: String? = null,
): InspectionEvidence {
    val snippet = buildString {
        append("<").append(node.name)
        for ((name, value) in node.attributes) {
            if (name !in evidenceAttributes && name != highlight) continue
            append("\n  ").append(name).append("=\"").append(escapedXml(safeDisplay(value.text).take(220))).append('"')
            if (length >= 720) break
        }
        if (node.text.isNotBlank()) {
            append(">").append(escapedXml(safeDisplay(node.text.trim()).take(220))).append("</").append(node.name).append(">")
        } else {
            append(if (node.children.isEmpty()) " />" else ">")
        }
    }
    return InspectionEvidence(ordinal, safeDisplay(path), node.position, snippet, highlight, reconstructed)
}

private fun escapedXml(value: String): String =
    value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

internal fun semanticId(vararg fields: String?): String =
    sha256(fields.joinToString("\u0000") { safeDisplay(it.orEmpty()) }.toByteArray()).take(24)

internal const val INSPECTION_TEXT_LIMIT = 1024

internal fun safeDisplay(raw: String): String =
    redactInspectionText(raw.take(8192)).replace(controlCharacters, "").take(INSPECTION_TEXT_LIMIT)

private val controlCharacters = Regex("[\\x00-\\x1f\\x7f\\u202A-\\u202E\\u2066-\\u2069]")
private val dexEntry = Regex("classes[0-9]*\\.dex")
private val nativeEntry = Regex("lib/([A-Za-z0-9_.-]{1,64})/([^/]{1,256}\\.so)")
private val evidenceAttributes = setOf(
    "package", "split", "configForSplit", "android:name", "android:versionName", "android:versionCode",
    "android:versionCodeMajor", "android:minSdkVersion", "android:targetSdkVersion", "android:requiredSplitTypes",
    "android:splitTypes", "android:isSplitRequired", "android:maxSdkVersion", "android:usesPermissionFlags",
    "android:targetActivity", "android:exported", "android:enabled", "android:permission", "android:readPermission",
    "android:writePermission", "android:authorities", "android:grantUriPermissions", "android:debuggable",
    "android:allowBackup", "android:fullBackupContent", "android:dataExtractionRules", "android:networkSecurityConfig",
    "android:usesCleartextTraffic", "android:autoVerify", "android:scheme", "android:host", "android:port",
    "android:path", "android:pathPrefix", "android:pathPattern", "android:pathAdvancedPattern", "android:pathSuffix",
    "android:mimeType", "android:protectionLevel", "cleartextTrafficPermitted", "includeSubdomains",
)
