package com.njlabs.showjava.inspection

internal enum class InspectionChangeKind { ADDED, REMOVED, CHANGED }

internal data class InspectionChange(
    val kind: InspectionChangeKind,
    val title: String,
    val before: String?,
    val after: String?,
)

internal data class InspectionComparison(
    val changes: List<InspectionChange>,
    val notes: List<String>,
    val privacy: PrivacyChangelog,
)

internal fun compareInspections(previous: InspectionReport, current: InspectionReport): InspectionComparison {
    if (previous.packageName == null || previous.packageName != current.packageName) {
        return InspectionComparison(emptyList(), listOf("Choose two reports for the same package."), PrivacyChangelog(emptyList(), limited = true))
    }
    val previousFacts = previous.comparisonFacts()
    val currentFacts = current.comparisonFacts()
    val compatible = previous.schemaVersion == current.schemaVersion && previous.rulesetVersion == current.rulesetVersion
    val completeParts = previous.hasCompleteParts() && current.hasCompleteParts()
    val incompleteAreas = (previous.coverage + current.coverage).mapTo(mutableSetOf()) { it.area }
    val notes = buildList {
        if (!compatible) add("These reports use different schema or ruleset versions. Comparison shows shared facts only.")
        if (!completeParts) add("APK part coverage is incomplete. Comparison shows shared facts only.")
        if (incompleteAreas.isNotEmpty()) add("Areas with unresolved checks show shared facts only.")
    }
    val changes = (previousFacts.keys + currentFacts.keys).sorted().mapNotNull { id ->
        val before = previousFacts[id]
        val after = currentFacts[id]
        val fact = after ?: checkNotNull(before)
        val allowAbsent = compatible && completeParts && fact.area !in incompleteAreas
        when {
            before == null && allowAbsent -> InspectionChange(InspectionChangeKind.ADDED, fact.title, null, fact.value)
            after == null && allowAbsent -> InspectionChange(InspectionChangeKind.REMOVED, fact.title, fact.value, null)
            before != null && after != null && before.value != after.value ->
                InspectionChange(InspectionChangeKind.CHANGED, fact.title, before.value, after.value)
            else -> null
        }
    }
    return InspectionComparison(changes, notes, privacyChangelog(previous, current, compatible && completeParts))
}

private data class ComparedFact(val area: InspectionArea, val title: String, val value: String)

private fun InspectionReport.hasCompleteParts(): Boolean =
    expectedPartCount != null && expectedPartCount == parts.size && parts.all { it.status == PartStatus.SCANNED }

private fun InspectionReport.comparisonFacts(): Map<String, ComparedFact> {
    val comparableKinds = setOf(FactKind.PERMISSION, FactKind.COMPONENT, FactKind.APP_SETTING, FactKind.NETWORK)
    val declarations = facts.filter { it.kind in comparableKinds }.groupBy { "${it.kind}:${it.id}" }.mapValues { (_, values) ->
        val first = values.first()
        val details = values.map { listOfNotNull(it.value, it.applicability, it.detail).joinToString(" · ") }.distinct().sorted()
        ComparedFact(first.area, first.title, details.joinToString("\n"))
    }
    val signers = parts.mapNotNull { part ->
        val signing = part.signing?.takeIf { it.signerSetKnown && it.fingerprints.isNotEmpty() } ?: return@mapNotNull null
        val split = when (part.role) {
            PartRole.BASE -> "Base APK"
            PartRole.SPLIT -> part.splitName ?: return@mapNotNull null
            PartRole.UNKNOWN -> return@mapNotNull null
        }
        "signers:${part.role}:$split" to ComparedFact(InspectionArea.PACKAGE, "Signer fingerprints · $split", signing.fingerprints.sorted().joinToString("\n"))
    }
    return declarations + signers
}
