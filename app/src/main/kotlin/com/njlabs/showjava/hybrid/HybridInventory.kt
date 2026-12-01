package com.njlabs.showjava.hybrid

import com.njlabs.showjava.inspection.ApkArchiveBudget
import com.njlabs.showjava.inspection.BoundedApk
import com.njlabs.showjava.inspection.InspectionLimitException
import com.njlabs.showjava.inspection.u32
import com.njlabs.showjava.storage.StagedInput
import java.io.IOException
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal data class HybridArtifactId(val snapshot: UUID, val part: Int, val path: String) {
    val key: String get() = "$part/$path"
}

internal enum class HybridKind { JAVASCRIPT, WEB, MAP, HERMES }
internal enum class HermesForm { EXECUTION, DELTA, TRUNCATED }
internal enum class HybridClassification { ARCHIVE_NAME, SCRIPT_PREFIX, HERMES_HEADER, SOURCE_MAP_REFERENCE }

internal data class HybridArtifact(
    val id: HybridArtifactId,
    val kind: HybridKind,
    val size: Long,
    val hermesVersion: Long? = null,
    val hermesForm: HermesForm? = null,
    val textPreview: Boolean = false,
    val compressedSize: Long? = null,
    val classification: HybridClassification = HybridClassification.ARCHIVE_NAME,
)

internal enum class HybridFramework { REACT_NATIVE, EXPO, CORDOVA, IONIC, CAPACITOR, NATIVESCRIPT }
internal enum class HybridOutcome { SCANNING, COMPLETE, PARTIAL, FAILED, CANCELLED }

internal enum class HybridGap {
    ARCHIVE_LIMIT, UNREADABLE, UNSAFE_PATH, DUPLICATE, PROBE_LIMIT, ENTRY_UNREADABLE, ARTIFACT_LIMIT, TIME_LIMIT,
}

internal data class HybridPartCoverage(
    val ordinal: Int,
    val name: String,
    val scanned: Boolean = false,
    val gaps: Map<HybridGap, Int> = emptyMap(),
)

internal data class HybridEvidence(val framework: HybridFramework, val part: Int, val path: String)

internal data class HybridScan(
    val outcome: HybridOutcome,
    val artifacts: List<HybridArtifact>,
    val parts: List<HybridPartCoverage>,
    val evidence: List<HybridEvidence>,
)

internal fun StagedInput.hybridPartName(part: Int): String =
    apkPartNames.getOrNull(part) ?: if (apkCount == 1) displayName else files[part].name

internal fun StagedInput.hybridHint(): HybridFramework? {
    val names = (listOf(displayName, packageName.orEmpty()) + apkPartNames).joinToString(" ").lowercase()
    return when {
        "capacitor" in names -> HybridFramework.CAPACITOR
        "cordova" in names -> HybridFramework.CORDOVA
        "ionic" in names -> HybridFramework.IONIC
        "nativescript" in names -> HybridFramework.NATIVESCRIPT
        "react-native" in names || "reactnative" in names -> HybridFramework.REACT_NATIVE
        Regex("(^|[^a-z])expo([^a-z]|$)").containsMatchIn(names) -> HybridFramework.EXPO
        else -> null
    }
}

internal fun scanHybrid(
    input: StagedInput,
    checkpoint: () -> Unit = {},
    cancelled: () -> Boolean = { false },
    onProgress: (HybridScan) -> Unit = {},
    probeBytes: Long = 8L * 1024 * 1024,
): HybridScan {
    val archiveBudget = ApkArchiveBudget(probeBytes)
    var probeRemaining = probeBytes
    var probes = 0
    val parts = MutableList(input.apkCount) { HybridPartCoverage(it, input.hybridPartName(it)) }
    val artifacts = mutableListOf<HybridArtifact>()
    val evidence = mutableListOf<HybridEvidence>()
    val evidenceCounts = mutableMapOf<HybridFramework, Int>()
    val started = TimeSource.Monotonic.markNow()
    var published = started
    var publishedArtifacts = 0
    var part = 0
    var gaps = mutableMapOf<HybridGap, Int>()

    fun snapshot(outcome: HybridOutcome): HybridScan = HybridScan(outcome, artifacts.toList(), parts.toList(), evidence.toList())
    fun check() {
        checkpoint()
        if (cancelled()) throw ScanCancelled()
        if (started.elapsedNow() >= 30.seconds) throw ScanTimedOut()
    }
    fun gap(reason: HybridGap, count: Int = 1) {
        gaps[reason] = gaps.getOrDefault(reason, 0) + count
    }
    fun update(force: Boolean = false) {
        if (force || (publishedArtifacts == 0 && artifacts.isNotEmpty()) || published.elapsedNow() >= 150.milliseconds) {
            parts[part] = parts[part].copy(gaps = gaps.toMap())
            onProgress(snapshot(HybridOutcome.SCANNING))
            published = TimeSource.Monotonic.markNow()
            publishedArtifacts = artifacts.size
        }
    }
    fun addEvidence(framework: HybridFramework, path: String) {
        val count = evidenceCounts.getOrDefault(framework, 0)
        if (count >= 16) return
        evidenceCounts[framework] = count + 1
        evidence += HybridEvidence(framework, part, path)
    }
    fun probe(apk: BoundedApk, path: String, size: Long, limit: Int): ByteArray? {
        val count = minOf(size, limit.toLong()).toInt()
        if (count > probeRemaining || probes >= 25_000) {
            gap(HybridGap.PROBE_LIMIT)
            return null
        }
        if (count == 0) return byteArrayOf()
        probes++
        probeRemaining -= count
        return apk.readSlice(path, 0, count)
    }

    try {
        input.files.forEachIndexed { ordinal, file ->
            part = ordinal
            gaps = mutableMapOf()
            try {
                check()
                BoundedApk.openHybrid(file, archiveBudget, ::check).use { apk ->
                    if (apk.invalidNames > 0) gap(HybridGap.UNSAFE_PATH, apk.invalidNames)
                    for (path in apk.names) {
                        check()
                        if (!safeHybridPath(path.removeSuffix("/"))) {
                            gap(HybridGap.UNSAFE_PATH)
                            continue
                        }
                        if (path in apk.duplicates) {
                            gap(HybridGap.DUPLICATE)
                            continue
                        }
                        val size = apk.fileSize(path) ?: continue
                        if (size < 0) {
                            gap(HybridGap.ENTRY_UNREADABLE)
                            continue
                        }
                        val name = path.lowercase()
                        frameworksFor(name).forEach { addEvidence(it, path) }
                        val guessed = namedKind(name)
                        if (guessed == null && !name.startsWith("assets/") && !name.startsWith("res/raw/")) continue
                        val prefix = try {
                            probe(apk, path, size, 12)
                        } catch (_: IOException) {
                            gap(HybridGap.ENTRY_UNREADABLE)
                            continue
                        }
                        val hermes = prefix?.let(::hermesHeader)
                        val probeIonic = name == "assets/public/index.html" || name == "assets/www/index.html"
                        val probeScript = guessed == null && needsTextProbe(name)
                        val sample = if (hermes == null && (probeScript || probeIonic) && prefix != null && size > 12) {
                            try {
                                probe(apk, path, size, 4096 - prefix.size) ?: prefix
                            } catch (_: IOException) {
                                gap(HybridGap.ENTRY_UNREADABLE)
                                continue
                            }
                        } else prefix
                        val metro = sample != null && probeScript && hasMetroSignature(sample)
                        if (metro) addEvidence(HybridFramework.REACT_NATIVE, path)
                        if (hermes == null && probeIonic && sample != null &&
                            ionicHtml.containsMatchIn(sample.toString(Charsets.UTF_8))
                        ) addEvidence(HybridFramework.IONIC, path)
                        val textBundle = sample != null && sample.isNotEmpty() && sample.none { it == 0.toByte() } &&
                            (name == "assets/index.android.bundle" || probeScript && looksLikeScript(sample))
                        val kind = when {
                            hermes != null -> HybridKind.HERMES
                            guessed != null -> guessed
                            metro || textBundle -> HybridKind.JAVASCRIPT
                            else -> continue
                        }
                        if (artifacts.size == 10_000) {
                            gap(HybridGap.ARTIFACT_LIMIT)
                            continue
                        }
                        artifacts += HybridArtifact(
                            HybridArtifactId(input.id, part, path), kind, size, hermes?.second, hermes?.first,
                            textPreview = kind != HybridKind.HERMES && name.extension() !in binaryWebExtensions &&
                                (prefix == null || prefix.none { it == 0.toByte() }),
                            compressedSize = apk.compressedSize(path),
                            classification = when {
                                hermes != null -> HybridClassification.HERMES_HEADER
                                metro || textBundle -> HybridClassification.SCRIPT_PREFIX
                                else -> HybridClassification.ARCHIVE_NAME
                            },
                        )
                        update()
                    }
                    parts[part] = parts[part].copy(scanned = true)
                }
            } catch (_: InspectionLimitException) {
                gap(HybridGap.ARCHIVE_LIMIT)
            } catch (_: IOException) {
                gap(HybridGap.UNREADABLE)
            } catch (_: SecurityException) {
                gap(HybridGap.UNREADABLE)
            }
            update(force = true)
        }
    } catch (_: ScanCancelled) {
        parts[part] = parts[part].copy(gaps = gaps.toMap())
        return snapshot(HybridOutcome.CANCELLED)
    } catch (_: ScanTimedOut) {
        for (remaining in part until parts.size) {
            parts[remaining] = parts[remaining].copy(
                gaps = (if (remaining == part) gaps else emptyMap()) + (HybridGap.TIME_LIMIT to 1),
            )
        }
    }
    val outcome = when {
        parts.all { it.scanned && it.gaps.isEmpty() } -> HybridOutcome.COMPLETE
        parts.any { it.scanned } || artifacts.isNotEmpty() -> HybridOutcome.PARTIAL
        else -> HybridOutcome.FAILED
    }
    return snapshot(outcome)
}

private class ScanTimedOut : RuntimeException()
private class ScanCancelled : RuntimeException()

internal fun safeHybridPath(path: String): Boolean {
    if (path.length !in 1..1024 || path.any { it == '\\' || it == ':' || it.isISOControl() }) return false
    val segments = path.split('/')
    return segments.size <= 32 && segments.none { it.isEmpty() || it == "." || it == ".." }
}

private fun frameworksFor(name: String): List<HybridFramework> = buildList {
    if (name == "assets/index.android.bundle" || name.endsWith("/libreactnative.so") ||
        name.endsWith("/libreactnativejni.so")) add(HybridFramework.REACT_NATIVE)
    if (name == "assets/app.manifest" || name.startsWith("assets/expo-updates/") ||
        name.endsWith("/libexpo-modules-core.so")) add(HybridFramework.EXPO)
    if (name == "assets/www/cordova.js" || name == "assets/www/cordova_plugins.js") add(HybridFramework.CORDOVA)
    if (name.startsWith("assets/www/") || name.startsWith("assets/public/")) {
        if (name.substringAfterLast('/').let { it.startsWith("ionic.") || it.startsWith("ionic-") }) {
            add(HybridFramework.IONIC)
        }
    }
    if (name in capacitorMetadata) add(HybridFramework.CAPACITOR)
    if (name == "assets/app/tns_modules/tns-core-modules/package.json" ||
        name.endsWith("/libNativeScript.so", ignoreCase = true)) add(HybridFramework.NATIVESCRIPT)
}

private val capacitorMetadata = setOf("assets/capacitor.config.json", "assets/capacitor.plugins.json")
private val scripts = setOf("js", "mjs", "cjs", "jsx", "ts", "tsx")
private val bundleExtensions = setOf("bundle", "jsbundle")
private val probedExtensions = bundleExtensions + setOf("", "bin", "dat", "hbc")
private val webTextExtensions = setOf("html", "htm", "css", "json", "xml", "svg", "webmanifest", "txt")
private val genericWebExtensions = setOf("html", "htm", "css", "webmanifest")
private val binaryWebExtensions = setOf("wasm", "png", "jpg", "jpeg", "gif", "webp", "ico", "avif", "woff", "woff2", "ttf", "otf")

private fun namedKind(name: String): HybridKind? {
    val extension = name.extension()
    val asset = name.startsWith("assets/") || name.startsWith("res/raw/")
    val webRoot = name.startsWith("assets/www/") || name.startsWith("assets/public/") || name.startsWith("assets/app/")
    return when {
        extension in scripts -> HybridKind.JAVASCRIPT
        extension == "map" -> HybridKind.MAP
        name in capacitorMetadata || name == "assets/app.manifest" ||
            asset && extension in genericWebExtensions ||
            webRoot && (extension in webTextExtensions || extension in binaryWebExtensions) -> HybridKind.WEB
        else -> null
    }
}

private fun String.extension(): String = substringAfterLast('/').substringAfterLast('.', "")

private fun needsTextProbe(name: String): Boolean = name.extension() in probedExtensions

private fun hasMetroSignature(bytes: ByteArray): Boolean {
    if (bytes.any { it == 0.toByte() }) return false
    val sample = bytes.toString(Charsets.UTF_8)
    return "__BUNDLE_START_TIME__" in sample || "__METRO_GLOBAL_PREFIX__" in sample || "__d(function" in sample
}

private val scriptStart = Regex("""^\s*(?:["']use strict|(?:var|let|const|function|import|export)\s|[!(]+function|console\.)""")
private val ionicHtml = Regex("""<ion-(?:app|content)(?:\s|>)""", RegexOption.IGNORE_CASE)

private fun looksLikeScript(bytes: ByteArray): Boolean = scriptStart.containsMatchIn(bytes.toString(Charsets.UTF_8))

private const val HERMES_MAGIC = 0x1F1903C103BC1FC6L

private fun hermesHeader(bytes: ByteArray): Pair<HermesForm, Long?>? {
    if (bytes.size < 8) return null
    val magic = bytes.u32(0) or (bytes.u32(4) shl 32)
    if (magic != HERMES_MAGIC && magic != HERMES_MAGIC.inv()) return null
    if (bytes.size < 12) return HermesForm.TRUNCATED to null
    val form = if (magic == HERMES_MAGIC) HermesForm.EXECUTION else HermesForm.DELTA
    return form to bytes.u32(8)
}
