package com.njlabs.showjava.inspection.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import com.njlabs.showjava.inspection.InspectionChangeKind
import com.njlabs.showjava.inspection.InspectionComparison
import com.njlabs.showjava.inspection.InspectionComparisonCandidate
import com.njlabs.showjava.inspection.InspectionReport
import com.njlabs.showjava.inspection.compareInspections
import com.njlabs.showjava.ui.AppGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

internal sealed interface ComparisonLoad {
    data object Loading : ComparisonLoad
    data object Unavailable : ComparisonLoad
    data class Ready(val comparison: InspectionComparison, val selectedLabel: String) : ComparisonLoad
}

@Composable
internal fun rememberComparison(
    report: InspectionReport,
    comparisonId: String,
    loadComparison: suspend (UUID) -> InspectionReport?,
): ComparisonLoad {
    val state by produceState<ComparisonLoad>(ComparisonLoad.Loading, report, comparisonId) {
        value = try {
            val selected = withContext(Dispatchers.IO) { loadComparison(UUID.fromString(comparisonId)) }
            if (selected == null || report.packageName == null || selected.packageName != report.packageName) {
                ComparisonLoad.Unavailable
            } else {
                ComparisonLoad.Ready(
                    withContext(Dispatchers.Default) { compareInspections(selected, report) },
                    selected.version ?: selected.displayName,
                )
            }
        } catch (_: IOException) {
            ComparisonLoad.Unavailable
        } catch (_: SecurityException) {
            ComparisonLoad.Unavailable
        } catch (_: IllegalArgumentException) {
            ComparisonLoad.Unavailable
        }
    }
    return state
}

internal fun LazyListScope.comparisonContent(
    report: InspectionReport,
    candidates: List<InspectionComparisonCandidate>,
    comparison: ComparisonLoad?,
    select: (UUID) -> Unit,
) {
    when (comparison) {
        null -> {
            item("choose") { ReportSecondary(stringResource(R.string.inspection_compare_choose)) }
            items(candidates, key = { it.id.toString() }) { candidate ->
                ReportRow(candidate.label, onClick = { select(candidate.id) }, glyph = AppGlyph.HISTORY)
            }
        }
        ComparisonLoad.Loading -> item("loading") {
            Text(stringResource(R.string.inspection_compare_loading), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        ComparisonLoad.Unavailable -> item("unavailable") {
            Text(stringResource(R.string.inspection_compare_unavailable), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        is ComparisonLoad.Ready -> {
            item("versions") {
                ReportCard {
                    ReportField(stringResource(R.string.inspection_compare_before), comparison.selectedLabel)
                    ReportField(stringResource(R.string.inspection_compare_after), report.version ?: report.displayName)
                }
            }
            if (comparison.comparison.notes.isNotEmpty()) {
                item("notes") {
                    ReportCard {
                        ReportHeading(stringResource(R.string.inspection_coverage))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            comparison.comparison.notes.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                }
            }
            val changes = comparison.comparison.changes.groupBy { it.kind }
            if (changes.isEmpty()) item("empty") { ReportSecondary(stringResource(R.string.inspection_compare_no_changes)) }
            for (kind in InspectionChangeKind.entries) {
                val group = changes[kind].orEmpty()
                if (group.isEmpty()) continue
                val label = when (kind) {
                    InspectionChangeKind.ADDED -> R.string.inspection_compare_added
                    InspectionChangeKind.REMOVED -> R.string.inspection_compare_removed
                    InspectionChangeKind.CHANGED -> R.string.inspection_compare_changed
                }
                item("header-${kind.name}") { ReportHeading(stringResource(label)) }
                itemsIndexed(group, key = { position, _ -> "${kind.name}-$position" }) { _, change ->
                    ReportCard {
                        Text(change.title, style = MaterialTheme.typography.titleMedium)
                        change.before?.let { ReportField(stringResource(R.string.inspection_compare_before), it, monospace = true) }
                        change.after?.let { ReportField(stringResource(R.string.inspection_compare_after), it, monospace = true) }
                    }
                }
            }
        }
    }
}
