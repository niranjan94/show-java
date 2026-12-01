package com.njlabs.showjava.inspection

import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class InspectionInput(
    val snapshotId: String,
    val displayName: String,
    val installedPackage: String?,
    val parts: List<InspectionInputPart>,
)

internal data class InspectionInputPart(val ordinal: Int, val sourceName: String, val file: File?)

@Serializable
internal data class InspectionReport(
    val snapshotId: String,
    val displayName: String,
    val packageName: String?,
    val version: String?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val parts: List<InspectionPart>,
    val facts: List<InspectionFact>,
    val findings: List<InspectionFinding>,
    val coverage: List<InspectionCoverage>,
    val expectedPartCount: Int? = parts.size,
    val schemaVersion: Int = 1,
    val rulesetVersion: Int = 1,
    val expandedDex: Boolean = false,
    val bundledSdks: BundledSdkInventory? = null,
)

@Serializable
internal data class InspectionPart(
    val ordinal: Int,
    val sourceName: String,
    val splitName: String?,
    val role: PartRole,
    val status: PartStatus,
    val sha256: String? = null,
    val dex: List<String> = emptyList(),
    val nativeLibraries: Map<String, List<String>> = emptyMap(),
    val signing: SigningIdentity? = null,
)

internal enum class PartRole { BASE, SPLIT, UNKNOWN }
internal enum class PartStatus { SCANNED, MISSING, UNREADABLE }

@Serializable
internal data class SigningIdentity(
    val status: SigningStatus,
    val fingerprints: List<String>,
    val provenance: String,
    val lineageResolved: Boolean = false,
    val signerSetKnown: Boolean = status == SigningStatus.VERIFIED,
)

internal enum class SigningStatus { VERIFIED, OBSERVED_ONLY, UNAVAILABLE }
internal enum class InspectionArea { PACKAGE, PERMISSIONS, CONFIGURATION, BYTECODE }
internal enum class FactKind { PACKAGE, PERMISSION, COMPONENT, SIGNER, APP_SETTING, NETWORK, OTHER, DEEP_LINK }
internal enum class FactBadge { RUNTIME, INSTALL_TIME, APP_LINK_CONFIGURED, APP_LINK_VERIFIED }
internal enum class FindingState { REVIEW, INFO, NOT_CHECKED }

@Serializable
internal data class InspectionFact(
    val id: String,
    val area: InspectionArea,
    val title: String,
    val value: String,
    val partOrdinal: Int? = null,
    val applicability: String? = null,
    val detail: String? = null,
    val evidence: List<InspectionEvidence> = emptyList(),
    val kind: FactKind = FactKind.OTHER,
    val badge: FactBadge? = null,
    val state: FindingState = FindingState.INFO,
)

@Serializable
internal data class InspectionFinding(
    val ruleId: String,
    val evidenceId: String,
    val state: FindingState,
    val area: InspectionArea,
    val title: String,
    val observed: String?,
    val guard: String?,
    val applies: String?,
    val why: String,
    val check: String?,
    val evidence: List<InspectionEvidence>,
    val referenceUrl: String?,
    val partOrdinal: Int? = null,
)

@Serializable
internal data class InspectionEvidence(
    val partOrdinal: Int,
    val entryPath: String,
    val position: String,
    val snippet: String,
    val highlight: String? = null,
    val reconstructed: Boolean = false,
)

@Serializable
internal data class InspectionCoverage(
    val checkId: String,
    val area: InspectionArea,
    val message: String,
    val partOrdinal: Int? = null,
)

internal class InspectionLimitException(message: String) : IOException(message)

internal data class InspectionComparisonCandidate(val id: UUID, val label: String)
