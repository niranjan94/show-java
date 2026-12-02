package com.njlabs.showjava.inspection.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import com.njlabs.showjava.inspection.FactBadge
import com.njlabs.showjava.inspection.FactKind
import com.njlabs.showjava.inspection.FindingState
import com.njlabs.showjava.inspection.InspectionArea
import com.njlabs.showjava.inspection.InspectionEvidence
import com.njlabs.showjava.inspection.InspectionFact
import com.njlabs.showjava.inspection.InspectionFinding
import com.njlabs.showjava.inspection.InspectionPart
import com.njlabs.showjava.inspection.InspectionReport
import com.njlabs.showjava.inspection.PartRole
import com.njlabs.showjava.inspection.PartStatus
import com.njlabs.showjava.inspection.SigningStatus
import com.njlabs.showjava.results.HistoryCard
import com.njlabs.showjava.results.HistoryChevron
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import com.njlabs.showjava.ui.ShowJavaAccent

internal class ReportIndex(val report: InspectionReport) {
    val partsByOrdinal = report.parts.associateBy(InspectionPart::ordinal)
    val factsByArea = report.facts.withIndex().groupBy { it.value.area }
    val findingsByState = report.findings.withIndex().groupBy { it.value.state }
    val findingsByArea = report.findings.withIndex().groupBy { it.value.area }
    val reviewCounts = findingsByState[FindingState.REVIEW].orEmpty().groupingBy { it.value.area }.eachCount()
    val areas = InspectionArea.entries.filter { it != InspectionArea.BYTECODE || report.expandedDex }
    val scannedParts = report.parts.count { it.status == PartStatus.SCANNED }
    val coverage = report.coverage + report.bundledSdks?.coverage.orEmpty()
    val unresolvedChecks = coverage.distinctBy { it.checkId to it.partOrdinal }.size
    val incomplete = unresolvedChecks != 0 || report.expectedPartCount != scannedParts || scannedParts != report.parts.size ||
        report.bundledSdks?.complete == false
    val initialFilter = FindingState.entries.firstOrNull { !findingsByState[it].isNullOrEmpty() } ?: FindingState.REVIEW

    private val observedSigningParts = report.parts.filter {
        it.status == PartStatus.SCANNED && !it.signing?.fingerprints.isNullOrEmpty()
    }
    private val signingParts = observedSigningParts.filter { it.signing?.signerSetKnown == true }
    private val signerSets = signingParts.map { part ->
        part.signing?.fingerprints.orEmpty().map { it.replace(":", "").lowercase() }.toSet()
    }
    val uniqueFingerprints = observedSigningParts.flatMap { it.signing?.fingerprints.orEmpty() }
        .distinctBy { it.replace(":", "").lowercase() }.size
    val signingMismatch = signerSets.distinct().size > 1
    val canCompareAllScannedSigners = signingParts.size == scannedParts && scannedParts >= 2
    val signersVerified = scannedParts > 0 && signingParts.size == scannedParts &&
        signingParts.all { it.signing?.status == SigningStatus.VERIFIED }

    fun findingsCount(state: FindingState) = findingsByState[state]?.size ?: 0
}

internal fun LazyListScope.overviewContent(
    index: ReportIndex,
    openFindings: () -> Unit,
    openCoverage: () -> Unit,
    openComparison: (() -> Unit)?,
    openArea: (InspectionArea) -> Unit,
) {
    item("summary") {
        val review = index.findingsCount(FindingState.REVIEW)
        val info = index.findingsCount(FindingState.INFO)
        val notChecked = index.findingsCount(FindingState.NOT_CHECKED)
        val facts = pluralStringResource(R.plurals.inspection_facts_count, info, info)
        val unresolved = pluralStringResource(R.plurals.inspection_unresolved_count, notChecked, notChecked)
        ReportRow(
            title = pluralStringResource(R.plurals.inspection_findings_to_review, review, review),
            onClick = openFindings,
            glyph = if (review > 0) AppGlyph.WARNING else AppGlyph.CHECK,
            emphasized = review > 0,
        ) {
            Text("$facts · $unresolved", style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (openComparison != null) {
        item("compare-reports") {
            ReportRow(
                title = stringResource(R.string.inspection_compare), onClick = openComparison, glyph = AppGlyph.HISTORY,
            ) { ReportSecondary(stringResource(R.string.inspection_compare_overview_detail)) }
        }
    }
    item("package") { PackageCard(index) }
    item("coverage") {
        ReportRow(
            title = stringResource(index.coverageLabel), onClick = openCoverage,
            glyph = if (index.incomplete) AppGlyph.WARNING else AppGlyph.CHECK, emphasized = index.incomplete,
        ) { CoverageSummary(index) }
    }
    item("bundled-sdks") { BundledSdkInventoryCard(index.report.bundledSdks, index.partsByOrdinal) }
    items(index.areas, key = { it.name }) { area ->
        ReportRow(title = stringResource(area.label), onClick = { openArea(area) }, glyph = area.glyph) {
            val description = areaDescription(index, area)
            if (description != null) ReportSecondary(description)
            ReportSecondary(stringResource(R.string.inspection_area_review_count, index.reviewCounts[area] ?: 0))
        }
    }
}

internal fun LazyListScope.findingsContent(
    index: ReportIndex,
    filter: FindingState,
    onFilter: (FindingState) -> Unit,
    openFinding: (Int) -> Unit,
) {
    val findings = index.findingsByState[filter].orEmpty()
    item("filters") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FindingState.entries.forEach { state ->
                FilterChip(
                    selected = filter == state,
                    onClick = { onFilter(state) },
                    label = { Text(stringResource(R.string.inspection_state_count, stringResource(state.label), index.findingsCount(state))) },
                )
            }
        }
    }
    if (findings.isEmpty()) item("empty") { ReportSecondary(stringResource(R.string.inspection_no_findings)) }
    items(findings, key = { it.index }) { (position, finding) ->
        FindingRow(index, finding) { openFinding(position) }
    }
    item("findings-legend") {
        Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ReportSecondary(stringResource(R.string.inspection_review_description))
            ReportSecondary(stringResource(R.string.inspection_info_description))
            ReportSecondary(stringResource(R.string.inspection_not_checked_description))
        }
    }
}

internal fun LazyListScope.coverageContent(index: ReportIndex, openPart: (Int) -> Unit) {
    item("coverage-header") {
        ReportCard {
            if (index.incomplete) Badge(stringResource(index.coverageLabel), emphasized = true)
            else ReportHeading(stringResource(index.coverageLabel))
            CoverageSummary(index)
            if (!index.incomplete) ReportSecondary(stringResource(R.string.inspection_no_coverage_gaps))
        }
    }
    partsContent(index.report.parts, openPart)
    if (index.coverage.isNotEmpty()) {
        item("checks-heading") { ReportHeading(stringResource(R.string.inspection_coverage_checks)) }
        itemsIndexed(index.coverage, key = { position, _ -> "check-$position" }) { _, coverage ->
            ReportCard {
                Text(coverage.message, style = MaterialTheme.typography.bodyLarge)
                val part = coverage.partOrdinal?.let(index.partsByOrdinal::get)
                ReportSecondary(listOfNotNull(stringResource(coverage.area.label), part?.sourceName).joinToString(" · "))
                ReportCode(coverage.checkId)
            }
        }
    }
}

internal fun LazyListScope.packageContent(
    index: ReportIndex,
    openFact: (Int) -> Unit,
    openPart: (Int) -> Unit,
    showMessage: (Int) -> Unit,
) {
    item("package") { PackageCard(index) }
    item("signing-heading") { ReportHeading(stringResource(R.string.inspection_signing)) }
    if (index.signingMismatch || index.canCompareAllScannedSigners) {
        item("signing-comparison") {
            ReportCard {
                if (index.signingMismatch) Badge(stringResource(R.string.inspection_signing_mismatch), emphasized = true)
                else Text(countLabel(R.plurals.inspection_signing_same, index.scannedParts))
            }
        }
    }
    val signed = index.report.parts.filter { it.signing != null }
    if (signed.isEmpty()) item("signing-unavailable") { ReportSecondary(stringResource(R.string.inspection_not_available)) }
    items(signed, key = { "signing-${it.ordinal}" }) { part -> SigningCard(part, showMessage) }
    partsContent(index.report.parts, openPart)
    val inventory = index.factsByArea[InspectionArea.PACKAGE].orEmpty().filter { it.value.kind != FactKind.SIGNER }
    items(inventory, key = { "package-fact-${it.index}" }) { (position, fact) ->
        FactRow(index, fact, onClick = { openFact(position) })
    }
}

internal fun LazyListScope.areaContent(
    index: ReportIndex,
    area: InspectionArea,
    openFact: (Int) -> Unit,
    openFinding: (Int) -> Unit,
    openReference: (String) -> Unit,
) {
    val facts = index.factsByArea[area].orEmpty()
    if (area == InspectionArea.PERMISSIONS) backgroundCapabilitiesContent(index, openFinding)
    val sections = when (area) {
        InspectionArea.PERMISSIONS -> listOf(
            FactKind.PERMISSION to R.string.inspection_permissions,
            FactKind.COMPONENT to R.string.inspection_components,
            FactKind.DEEP_LINK to R.string.inspection_deep_links,
        )
        InspectionArea.CONFIGURATION -> listOf(
            FactKind.APP_SETTING to R.string.inspection_app_settings,
            FactKind.NETWORK to R.string.inspection_network,
        )
        else -> emptyList()
    }
    fun addFacts(rows: List<IndexedValue<InspectionFact>>) {
        items(rows, key = { it.index }) { (position, fact) -> FactRow(index, fact, onClick = { openFact(position) }) }
    }
    for ((kind, title) in sections) {
        val rows = facts.filter { it.value.kind == kind }
        if (rows.isNotEmpty()) {
            item("section-${kind.name}") {
                ReportHeading(stringResource(R.string.inspection_section_count, stringResource(title), rows.size))
            }
            if (kind == FactKind.PERMISSION) permissionContent(index, rows, openFact) else addFacts(rows)
        }
    }
    val sectionKinds = sections.mapTo(mutableSetOf()) { it.first }
    addFacts(facts.filter { it.value.kind !in sectionKinds })
    val codeFindings = if (area == InspectionArea.BYTECODE) index.findingsByArea[area].orEmpty() else emptyList()
    items(codeFindings, key = { "code-${it.index}" }) { (position, finding) ->
        FindingRow(index, finding) { openFinding(position) }
    }
    if (facts.isEmpty() && codeFindings.isEmpty()) item("empty") {
        ReportSecondary(stringResource(if (area == InspectionArea.BYTECODE) R.string.inspection_no_findings else R.string.inspection_no_facts))
    }
    val reference = when (area) {
        InspectionArea.PERMISSIONS -> "https://developer.android.com/privacy-and-security/risks/android-exported"
        InspectionArea.CONFIGURATION -> "https://developer.android.com/privacy-and-security/security-config"
        else -> null
    }
    reference?.let { url -> item("reference") { ReferenceButton { openReference(url) } } }
}

private val InspectionFinding.isBackgroundCapability: Boolean get() = ruleId.startsWith("background.")

private fun LazyListScope.backgroundCapabilitiesContent(index: ReportIndex, openFinding: (Int) -> Unit) {
    val findings = index.findingsByArea[InspectionArea.PERMISSIONS].orEmpty().filter { it.value.isBackgroundCapability }
    if (findings.isEmpty()) return
    item("background-capabilities") {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ReportHeading(stringResource(R.string.inspection_background_capabilities))
            ReportSecondary(stringResource(R.string.inspection_background_capabilities_description))
        }
    }
    items(findings, key = { "background-${it.index}" }) { (position, finding) ->
        FindingRow(index, finding) { openFinding(position) }
    }
}

private fun LazyListScope.permissionContent(
    index: ReportIndex,
    rows: List<IndexedValue<InspectionFact>>,
    openFact: (Int) -> Unit,
) {
    itemsIndexed(rows.chunked(16), key = { position, _ -> "permissions-$position" }) { _, batch ->
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((position, fact) in batch) {
                val scheme = MaterialTheme.colorScheme
                val runtime = fact.badge == FactBadge.RUNTIME
                val part = fact.partOrdinal?.let(index.partsByOrdinal::get)
                val classification = fact.badge?.let { stringResource(it.label) }
                val accessibilityLabel = listOfNotNull(fact.value, fact.title, part?.sourceName).joinToString(" · ")
                AssistChip(
                    onClick = { openFact(position) },
                    label = { Text(fact.value.removePrefix("android.permission.")) },
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription = accessibilityLabel
                        if (classification != null) stateDescription = classification
                    },
                    colors = if (runtime) AssistChipDefaults.assistChipColors(
                        containerColor = scheme.secondaryContainer, labelColor = scheme.onSecondaryContainer,
                    ) else AssistChipDefaults.assistChipColors(),
                )
            }
        }
    }
    item("permissions-note") { ReportSecondary(stringResource(R.string.inspection_permissions_note)) }
}

internal fun LazyListScope.evidenceContent(
    index: ReportIndex,
    finding: InspectionFinding,
    openReference: (String) -> Unit,
    javaAction: ((InspectionEvidence) -> (() -> Unit)?)?,
) {
    item("observation") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            StateBadge(finding.state)
            Text(finding.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            ReportCard {
                val unavailable = stringResource(R.string.inspection_not_available)
                val observationLabel = if (finding.isBackgroundCapability) R.string.inspection_declared_component else R.string.inspection_observed
                val guardLabel = if (finding.isBackgroundCapability) R.string.inspection_caller_permission else R.string.inspection_guard
                ReportField(stringResource(observationLabel), finding.observed ?: unavailable, monospace = finding.observed != null)
                ReportField(stringResource(guardLabel), finding.guard ?: unavailable)
                ReportField(stringResource(R.string.inspection_applies), finding.applies ?: unavailable)
            }
        }
    }
    item("guidance") {
        ReportCard {
            ReportField(stringResource(R.string.inspection_why), finding.why)
            finding.check?.let { ReportField(stringResource(R.string.inspection_what_to_check), it) }
        }
    }
    if (finding.evidence.isEmpty()) item("no-evidence") { ReportSecondary(stringResource(R.string.inspection_no_evidence)) }
    items(finding.evidence) { evidence ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            EvidenceExcerpt(index, evidence)
            javaAction?.invoke(evidence)?.let { openJava ->
                TextButton(onClick = openJava) { Text(stringResource(R.string.inspection_open_in_java)) }
            }
        }
    }
    item("ids") {
        Text(stringResource(R.string.inspection_rule_evidence_ids, finding.ruleId, finding.evidenceId),
            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    }
    finding.referenceUrl?.let { url -> item("reference") { ReferenceButton { openReference(url) } } }
}

internal fun LazyListScope.factContent(index: ReportIndex, fact: InspectionFact) {
    item("fact") {
        ReportCard {
            ReportHeading(fact.title)
            fact.badge?.let { FactTypeBadge(it) }
            ReportField(stringResource(R.string.inspection_observed), fact.value, monospace = true)
            fact.partOrdinal?.let(index.partsByOrdinal::get)?.let { part ->
                ReportField(stringResource(R.string.inspection_source), part.sourceName)
            }
            fact.applicability?.let { ReportField(stringResource(R.string.inspection_applies), it) }
            fact.detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
    items(fact.evidence) { EvidenceExcerpt(index, it) }
}

internal fun LazyListScope.partContent(part: InspectionPart) {
    item("part") {
        ReportCard {
            ReportHeading(part.sourceName)
            PartStatusBadge(part.status)
            ReportSecondary(stringResource(part.role.label))
            part.splitName?.let { ReportField(stringResource(R.string.inspection_split_name), it, monospace = true) }
        }
    }
    if (part.dex.isNotEmpty()) {
        item("dex-heading") { ReportHeading(stringResource(R.string.inspection_dex_files)) }
        items(part.dex) { path -> ReportCard { ReportCode(path) } }
    }
    if (part.nativeLibraries.isNotEmpty()) {
        item("native-heading") { ReportHeading(stringResource(R.string.inspection_native_libraries)) }
        for ((abi, libraries) in part.nativeLibraries) {
            item { ReportHeading(abi) }
            items(libraries) { path -> ReportCard { ReportCode(path) } }
        }
    }
    if (part.status == PartStatus.SCANNED && part.dex.isEmpty() && part.nativeLibraries.isEmpty()) {
        item("empty") { ReportSecondary(stringResource(R.string.inspection_no_inventory)) }
    }
}

private fun LazyListScope.partsContent(parts: List<InspectionPart>, openPart: (Int) -> Unit) {
    if (parts.isEmpty()) return
    item("parts-heading") { ReportHeading(stringResource(R.string.inspection_parts)) }
    items(parts, key = { "part-${it.ordinal}" }) { part ->
        ReportRow(title = part.sourceName, onClick = { openPart(part.ordinal) }, glyph = AppGlyph.FILE) {
            PartStatusBadge(part.status)
            if (part.status == PartStatus.SCANNED) {
                ReportSecondary(inventorySummary(part.dex.size, part.libraryCount))
            }
        }
    }
}

private val InspectionPart.libraryCount: Int get() = nativeLibraries.values.sumOf(List<String>::size)

@Composable
private fun inventorySummary(dex: Int, libraries: Int, parts: Int? = null): String = listOfNotNull(
    parts?.let { countLabel(R.plurals.inspection_parts_count, it) },
    countLabel(R.plurals.inspection_dex_files_count, dex),
    countLabel(R.plurals.inspection_native_libraries_count, libraries),
).joinToString(" · ")

@Composable
private fun areaDescription(index: ReportIndex, area: InspectionArea): String? = when (area) {
    InspectionArea.PACKAGE -> inventorySummary(
        index.report.parts.sumOf { it.dex.size }, index.report.parts.sumOf { it.libraryCount }, index.report.parts.size,
    )
    InspectionArea.PERMISSIONS -> {
        val counts = index.factsByArea[area].orEmpty().groupingBy { it.value.kind }.eachCount()
        listOf(
            countLabel(R.plurals.inspection_permissions_count, counts[FactKind.PERMISSION] ?: 0),
            countLabel(R.plurals.inspection_components_count, counts[FactKind.COMPONENT] ?: 0),
            countLabel(R.plurals.inspection_deep_links_count, counts[FactKind.DEEP_LINK] ?: 0),
        ).joinToString(" · ")
    }
    InspectionArea.CONFIGURATION -> stringResource(R.string.inspection_configuration_summary)
    InspectionArea.BYTECODE -> null
}

private val ReportIndex.coverageLabel: Int
    get() = if (incomplete) R.string.inspection_coverage_incomplete else R.string.inspection_coverage_complete

@Composable
private fun CoverageSummary(index: ReportIndex) {
    val total = index.report.expectedPartCount
    val scanned = if (total == null) {
        countLabel(R.plurals.inspection_scanned_unknown_count, index.scannedParts)
    } else {
        pluralStringResource(R.plurals.inspection_scanned_known_count, total, index.scannedParts, total)
    }
    val gaps = index.unresolvedChecks
    val gapLabel = if (gaps > 0) pluralStringResource(R.plurals.inspection_unresolved_count, gaps, gaps) else null
    Text(listOfNotNull(scanned, gapLabel).joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun PackageCard(index: ReportIndex) {
    val report = index.report
    val unavailable = stringResource(R.string.inspection_not_available)
    ReportCard {
        ReportHeading(report.displayName)
        ReportField(stringResource(R.string.inspection_package), report.packageName ?: unavailable, monospace = true)
        ReportField(stringResource(R.string.inspection_version), report.version ?: unavailable)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ReportField(stringResource(R.string.inspection_min_sdk), report.minSdk?.toString() ?: unavailable, Modifier.weight(1f))
            ReportField(stringResource(R.string.inspection_target_sdk), report.targetSdk?.toString() ?: unavailable, Modifier.weight(1f))
        }
        val signing = when {
            index.signingMismatch -> stringResource(R.string.inspection_signing_mismatch)
            index.signersVerified -> stringResource(R.string.inspection_signing_verified)
            index.uniqueFingerprints > 0 -> stringResource(R.string.inspection_signing_observed)
            else -> unavailable
        }
        val fingerprints = index.uniqueFingerprints
        val certificates = if (fingerprints == 0) signing else {
            pluralStringResource(R.plurals.inspection_certificates_count, fingerprints, fingerprints, signing)
        }
        ReportField(stringResource(R.string.inspection_signing), certificates)
    }
}

@Composable
private fun SigningCard(part: InspectionPart, showMessage: (Int) -> Unit) {
    val signing = part.signing ?: return
    val context = LocalContext.current
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    val fingerprintLabel = stringResource(R.string.inspection_fingerprint)
    ReportCard {
        ReportHeading(part.sourceName)
        Badge(stringResource(signing.status.label))
        ReportSecondary(signing.provenance)
        for (fingerprint in signing.fingerprints) {
            ReportField(fingerprintLabel, fingerprint, monospace = true)
            val copyLabel = stringResource(R.string.inspection_copy_fingerprint_description, part.sourceName, fingerprint.takeLast(5))
            TextButton(
                modifier = Modifier.semantics { contentDescription = copyLabel },
                enabled = clipboard != null,
                onClick = {
                    clipboard?.setPrimaryClip(ClipData.newPlainText(fingerprintLabel, fingerprint))
                    if (Build.VERSION.SDK_INT < 33) showMessage(R.string.inspection_fingerprint_copied)
                },
            ) { Text(stringResource(R.string.inspection_copy_fingerprint)) }
        }
    }
}

@Composable
private fun FindingRow(index: ReportIndex, finding: InspectionFinding, onClick: () -> Unit) {
    ReportRow(title = finding.title, onClick = onClick) {
        StateBadge(finding.state)
        finding.observed?.let { ReportCode(it) }
        val ordinal = finding.partOrdinal ?: finding.evidence.firstOrNull()?.partOrdinal
        val part = ordinal?.let(index.partsByOrdinal::get)
        ReportSecondary(listOfNotNull(stringResource(finding.area.label), part?.sourceName).joinToString(" · "))
    }
}

@Composable
private fun FactRow(index: ReportIndex, fact: InspectionFact, onClick: () -> Unit) {
    ReportRow(title = fact.title, onClick = onClick) {
        if (fact.badge != null) FactTypeBadge(fact.badge)
        else if (fact.kind == FactKind.COMPONENT || fact.kind == FactKind.NETWORK || fact.kind == FactKind.APP_SETTING) StateBadge(fact.state)
        if (fact.value != fact.title) ReportCode(fact.value)
        fact.detail?.let { ReportSecondary(it) }
        val part = fact.partOrdinal?.let(index.partsByOrdinal::get)
        if (fact.kind != FactKind.PERMISSION) fact.applicability?.let { ReportSecondary(it) }
        part?.let { ReportSecondary(it.sourceName) }
    }
}

@Composable
private fun EvidenceExcerpt(index: ReportIndex, evidence: InspectionEvidence) {
    val part = index.partsByOrdinal[evidence.partOrdinal]
    val origin = if (part == null) evidence.entryPath else {
        stringResource(R.string.inspection_origin, part.sourceName, evidence.entryPath)
    }
    ReportCard {
        ReportHeading(stringResource(R.string.inspection_evidence))
        ReportSecondary(origin)
        if (evidence.position.isNotBlank()) ReportCode(evidence.position)
        if (evidence.reconstructed) {
            val label = if (evidence.entryPath.endsWith(".dex")) R.string.inspection_reconstructed_dex
            else R.string.inspection_reconstructed_xml
            ReportSecondary(stringResource(label))
        }
        val code = remember(evidence.snippet, evidence.highlight) {
            buildAnnotatedString {
                append(evidence.snippet)
                val highlight = evidence.highlight?.takeIf(String::isNotEmpty)
                val matchingStart = highlight?.let { evidence.snippet.indexOf(it) } ?: -1
                val style = SpanStyle(color = ShowJavaAccent, background = ShowJavaAccent.copy(alpha = 0.16f))
                if (highlight != null && matchingStart >= 0) {
                    addStyle(style, matchingStart, matchingStart + highlight.length)
                } else if (evidence.snippet.isNotEmpty()) {
                    addStyle(style, 0, evidence.snippet.length)
                }
            }
        }
        Surface(color = Color(0xFF1D2226), contentColor = Color(0xFFE3E5E6), shape = MaterialTheme.shapes.medium) {
            SelectionContainer(Modifier.fillMaxWidth().padding(12.dp)) {
                Text(code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ReferenceButton(onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            AppIcon(AppGlyph.EXTERNAL)
            Text(stringResource(R.string.inspection_learn_more))
        }
    }
}

@Composable
private fun FactTypeBadge(badge: FactBadge) {
    Badge(stringResource(badge.label), emphasized = badge == FactBadge.RUNTIME)
}

@Composable
private fun PartStatusBadge(status: PartStatus) {
    Badge(stringResource(status.label), emphasized = status != PartStatus.SCANNED)
}

@Composable
private fun StateBadge(state: FindingState) {
    Badge(stringResource(state.label), emphasized = state == FindingState.REVIEW)
}

@Composable
private fun Badge(label: String, emphasized: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = if (emphasized) scheme.secondaryContainer else scheme.surfaceVariant,
        contentColor = if (emphasized) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun ReportCard(content: @Composable () -> Unit) {
    HistoryCard {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
internal fun ReportRow(
    title: String,
    onClick: () -> Unit,
    glyph: AppGlyph? = null,
    emphasized: Boolean = false,
    content: @Composable () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = if (emphasized) scheme.secondaryContainer else scheme.surface,
        contentColor = if (emphasized) scheme.onSecondaryContainer else scheme.onSurface,
        border = BorderStroke(1.dp, scheme.outlineVariant),
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (glyph != null) AppIcon(glyph)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                content()
            }
            HistoryChevron()
        }
    }
}

@Composable
internal fun ReportHeading(title: String) {
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun ReportField(label: String, value: String, modifier: Modifier = Modifier, monospace: Boolean = false) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ReportSecondary(label)
        if (monospace) ReportCode(value)
        else Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun ReportSecondary(value: String, maxLines: Int = Int.MAX_VALUE) {
    Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun ReportCode(value: String) {
    Text(value, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun countLabel(@PluralsRes resource: Int, count: Int) = pluralStringResource(resource, count, count)

@get:StringRes
private val FactBadge.label: Int get() = when (this) {
    FactBadge.RUNTIME -> R.string.inspection_permission_runtime
    FactBadge.INSTALL_TIME -> R.string.inspection_permission_install_time
    FactBadge.APP_LINK_CONFIGURED -> R.string.inspection_app_link_configured
    FactBadge.APP_LINK_VERIFIED -> R.string.inspection_app_link_verified
}

@get:StringRes
private val FindingState.label: Int get() = when (this) {
    FindingState.REVIEW -> R.string.inspection_review
    FindingState.INFO -> R.string.inspection_info
    FindingState.NOT_CHECKED -> R.string.inspection_not_checked
}

@get:StringRes
private val SigningStatus.label: Int get() = when (this) {
    SigningStatus.VERIFIED -> R.string.inspection_signing_verified
    SigningStatus.OBSERVED_ONLY -> R.string.inspection_signing_observed
    SigningStatus.UNAVAILABLE -> R.string.inspection_not_available
}

@get:StringRes
private val PartRole.label: Int get() = when (this) {
    PartRole.BASE -> R.string.inspection_part_base
    PartRole.SPLIT -> R.string.inspection_part_split
    PartRole.UNKNOWN -> R.string.inspection_part_unknown
}

@get:StringRes
private val PartStatus.label: Int get() = when (this) {
    PartStatus.SCANNED -> R.string.inspection_part_scanned
    PartStatus.MISSING -> R.string.inspection_part_missing
    PartStatus.UNREADABLE -> R.string.inspection_part_unreadable
}

@get:StringRes
private val InspectionArea.label: Int get() = when (this) {
    InspectionArea.PACKAGE -> R.string.inspection_package_and_splits
    InspectionArea.PERMISSIONS -> R.string.inspection_permissions_and_entry_points
    InspectionArea.CONFIGURATION -> R.string.inspection_configuration_and_network
    InspectionArea.BYTECODE -> R.string.inspection_bytecode
}

private val InspectionArea.glyph: AppGlyph get() = when (this) {
    InspectionArea.PACKAGE -> AppGlyph.LAYERS
    InspectionArea.PERMISSIONS -> AppGlyph.LOCK
    InspectionArea.CONFIGURATION -> AppGlyph.SHIELD
    InspectionArea.BYTECODE -> AppGlyph.CODE
}
