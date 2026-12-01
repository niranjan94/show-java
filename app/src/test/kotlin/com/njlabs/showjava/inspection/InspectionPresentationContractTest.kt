package com.njlabs.showjava.inspection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InspectionPresentationContractTest {
    @Test
    fun masksObservedCredentialsAndPreservesNonSensitiveEvidence() {
        val excerpt = InspectionEvidence(
            partOrdinal = 1,
            entryPath = "AndroidManifest.xml",
            position = "/manifest[1]/application[1]/meta-data[1]",
            snippet = """<meta-data android:name="private_key" android:value="opaque-manifest-value"/>""",
            highlight = "android:name",
            reconstructed = true,
        )
        val report = report().copy(findings = listOf(finding(excerpt)))

        val bytes = InspectionJson.encode(report)
        val json = bytes.decodeToString()
        val reopened = InspectionJson.decode(bytes)
        val finding = reopened.findings.single()
        val evidence = finding.evidence.single()

        assertFalse(json.contains("user:opaque-uri-password"))
        assertFalse(json.contains("opaque-query-value"))
        assertFalse(json.contains("opaque-manifest-value"))
        assertEquals("https://[redacted]@example.test/path?api_key=[redacted]", finding.observed)
        assertEquals("""<meta-data android:name="private_key" android:value="[redacted]"/>""", evidence.snippet)
        assertEquals("android:name", evidence.highlight)
        assertEquals(excerpt.entryPath, evidence.entryPath)
        assertEquals(excerpt.position, evidence.position)
        assertEquals(excerpt.partOrdinal, evidence.partOrdinal)
        assertEquals(report.schemaVersion, reopened.schemaVersion)
        assertEquals(report.rulesetVersion, reopened.rulesetVersion)
    }

    @Test
    fun masksMetadataInEitherAttributeOrderAndClearsCredentialHighlights() {
        val snippets = listOf(
            """<meta-data android:name="private_key" android:value="opaque-manifest-value"/>""",
            """<meta-data android:value="opaque-manifest-value" android:name="private_key"/>""",
        )
        val findings = snippets.mapIndexed { index, snippet ->
            val evidence = InspectionEvidence(1, "AndroidManifest.xml", "/meta-data[${index + 1}]", snippet,
                highlight = "opaque-manifest-value")
            finding(evidence).copy(evidenceId = "evidence-$index")
        }

        val bytes = InspectionJson.encode(report().copy(findings = findings))

        assertFalse(bytes.decodeToString().contains("opaque-manifest-value"))
        InspectionJson.decode(bytes).findings.forEach {
            val evidence = it.evidence.single()
            assertTrue(evidence.snippet.contains("[redacted]"))
            assertNull(evidence.highlight)
        }
    }

    @Test
    fun comparesSemanticFactAcrossRenamedReorderedAndRepackedSplits() {
        val previous = report()
        val feature = previous.parts[1].copy(ordinal = 2, sourceName = "renamed.apk", sha256 = "new-archive-fingerprint")
        val auxiliary = previous.parts[2].copy(ordinal = 1)
        val declaration = previous.facts.single().copy(partOrdinal = feature.ordinal)
        val reordered = previous.copy(snapshotId = "updated-snapshot", parts = listOf(previous.parts[0], auxiliary, feature),
            facts = listOf(declaration))

        val withoutChange = compareInspections(previous, reordered)
        assertTrue(withoutChange.changes.isEmpty())
        assertTrue(withoutChange.notes.isEmpty())

        val withChange = compareInspections(previous, reordered.copy(facts = listOf(declaration.copy(applicability = "API 23–29"))))
        assertEquals(listOf(InspectionChange(InspectionChangeKind.CHANGED, "Requested permission",
            "android.permission.CAMERA · API 23+", "android.permission.CAMERA · API 23–29")), withChange.changes)
    }

    @Test
    fun suppressesRemovalsWhenPartCheckOrRulesetCoverageDiffers() {
        val previous = report()
        val empty = previous.copy(snapshotId = "updated-snapshot", facts = emptyList())
        assertEquals(listOf(InspectionChange(InspectionChangeKind.REMOVED, "Requested permission",
            "android.permission.CAMERA · API 23+", null)), compareInspections(previous, empty).changes)

        val limitedReports = listOf(
            empty.copy(parts = empty.parts.filter { it.ordinal != 1 }),
            empty.copy(coverage = listOf(InspectionCoverage("permission.name", InspectionArea.PERMISSIONS,
                "Permission name could not be resolved.", partOrdinal = 1))),
            empty.copy(rulesetVersion = previous.rulesetVersion + 1),
        )
        limitedReports.forEach { limited ->
            val result = compareInspections(previous, limited)
            assertTrue(result.changes.isEmpty())
            assertTrue(result.notes.isNotEmpty())
        }
    }

    private fun report() = InspectionReport(
        snapshotId = "initial-snapshot",
        displayName = "Sample app",
        packageName = "com.example.fixture",
        version = "1.0",
        minSdk = 23,
        targetSdk = 34,
        parts = listOf(
            InspectionPart(0, "base.apk", null, PartRole.BASE, PartStatus.SCANNED),
            InspectionPart(1, "feature.apk", "feature", PartRole.SPLIT, PartStatus.SCANNED),
            InspectionPart(2, "auxiliary.apk", "auxiliary", PartRole.SPLIT, PartStatus.SCANNED),
        ),
        facts = listOf(InspectionFact("camera-in-feature", InspectionArea.PERMISSIONS, "Requested permission",
            "android.permission.CAMERA", partOrdinal = 1, applicability = "API 23+", kind = FactKind.PERMISSION)),
        findings = emptyList(),
        coverage = emptyList(),
    )

    private fun finding(evidence: InspectionEvidence) = InspectionFinding(
        ruleId = "metadata.test",
        evidenceId = "evidence-1",
        state = FindingState.INFO,
        area = InspectionArea.CONFIGURATION,
        title = "Metadata value",
        observed = "https://user:opaque-uri-password@example.test/path?api_key=opaque-query-value",
        guard = null,
        applies = "API 23+",
        why = "The manifest declares this metadata value.",
        check = null,
        evidence = listOf(evidence),
        referenceUrl = null,
    )
}
