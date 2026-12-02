package com.njlabs.showjava.inspection.ui

import androidx.annotation.StringRes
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
import com.njlabs.showjava.inspection.PrivacyChange
import com.njlabs.showjava.inspection.PrivacyDeclarationKind
import com.njlabs.showjava.inspection.compareInspections
import com.njlabs.showjava.ui.AppGlyph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

internal sealed interface ComparisonLoad {
    data object Loading : ComparisonLoad
    data object Unavailable : ComparisonLoad
    data class Ready(val comparison: InspectionComparison, val selectedName: String, val selectedVersion: String?) : ComparisonLoad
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
                    selected.displayName,
                    selected.version,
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
                    ComparisonVersion(R.string.inspection_compare_before, comparison.selectedName, comparison.selectedVersion)
                    ComparisonVersion(R.string.inspection_compare_after, report.displayName, report.version)
                }
            }
            val privacy = comparison.comparison.privacy
            item("privacy-heading") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ReportHeading(stringResource(R.string.inspection_privacy_changelog))
                    ReportSecondary(stringResource(R.string.inspection_privacy_declarations))
                    if (privacy.limited) {
                        Text(stringResource(R.string.inspection_privacy_limited), style = MaterialTheme.typography.bodyMedium)
                    } else if (privacy.changes.isEmpty()) {
                        ReportSecondary(stringResource(R.string.inspection_privacy_no_changes))
                    }
                }
            }
            itemsIndexed(privacy.changes, key = { position, _ -> "privacy-$position" }) { _, change ->
                PrivacyChangeCard(change)
            }
            item("details-heading") { ReportHeading(stringResource(R.string.inspection_compare_details)) }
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
            if (changes.isEmpty()) item("empty") {
                val message = if (privacy.changes.isEmpty()) R.string.inspection_compare_no_changes else R.string.inspection_compare_no_details
                ReportSecondary(stringResource(message))
            }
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

@Composable
private fun ComparisonVersion(@StringRes label: Int, name: String, version: String?) {
    val versionLabel = version?.let { stringResource(R.string.inspection_compare_version, it) }
        ?: stringResource(R.string.inspection_compare_version_unavailable)
    ReportField(stringResource(label), stringResource(R.string.inspection_compare_scan_version, name, versionLabel))
}

@Composable
private fun PrivacyChangeCard(change: PrivacyChange) {
    val (kind, name) = change.declaration
    val permissionLabel = privacyPermissionLabels[name]?.takeIf { kind == PrivacyDeclarationKind.PERMISSION }
    val message = when (kind) {
        PrivacyDeclarationKind.PERMISSION -> if (permissionLabel != null) {
            if (change.added) R.string.inspection_privacy_permission_added else R.string.inspection_privacy_permission_removed
        } else {
            if (change.added) R.string.inspection_privacy_sensitive_added else R.string.inspection_privacy_sensitive_removed
        }
        PrivacyDeclarationKind.BOOT_RECEIVER ->
            if (change.added) R.string.inspection_privacy_boot_added else R.string.inspection_privacy_boot_removed
        PrivacyDeclarationKind.ACCESSIBILITY_SERVICE ->
            if (change.added) R.string.inspection_privacy_accessibility_added else R.string.inspection_privacy_accessibility_removed
        PrivacyDeclarationKind.NOTIFICATION_LISTENER ->
            if (change.added) R.string.inspection_privacy_listener_added else R.string.inspection_privacy_listener_removed
        PrivacyDeclarationKind.EXPOSED_RECEIVER, PrivacyDeclarationKind.EXPOSED_SERVICE, PrivacyDeclarationKind.EXPOSED_PROVIDER ->
            if (change.added) R.string.inspection_privacy_exposure_added else R.string.inspection_privacy_exposure_removed
    }
    ReportCard {
        val title = if (permissionLabel != null) stringResource(message, stringResource(permissionLabel)) else stringResource(message)
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (permissionLabel == null) {
            val declaration = when (kind) {
                PrivacyDeclarationKind.EXPOSED_RECEIVER -> stringResource(R.string.inspection_privacy_receiver, name)
                PrivacyDeclarationKind.EXPOSED_SERVICE -> stringResource(R.string.inspection_privacy_service, name)
                PrivacyDeclarationKind.EXPOSED_PROVIDER -> stringResource(R.string.inspection_privacy_provider, name)
                else -> name
            }
            ReportSecondary(declaration)
        }
    }
}

internal val privacyPermissionLabels = mapOf(
    "android.permission.CAMERA" to R.string.inspection_privacy_camera,
    "android.permission.RECORD_AUDIO" to R.string.inspection_privacy_microphone,
    "android.permission.ACCESS_COARSE_LOCATION" to R.string.inspection_privacy_approximate_location,
    "android.permission.ACCESS_FINE_LOCATION" to R.string.inspection_privacy_precise_location,
    "android.permission.ACCESS_BACKGROUND_LOCATION" to R.string.inspection_privacy_background_location,
    "android.permission.READ_CONTACTS" to R.string.inspection_privacy_read_contacts,
    "android.permission.WRITE_CONTACTS" to R.string.inspection_privacy_edit_contacts,
    "android.permission.READ_SMS" to R.string.inspection_privacy_read_texts,
    "android.permission.SEND_SMS" to R.string.inspection_privacy_send_texts,
    "android.permission.READ_MEDIA_IMAGES" to R.string.inspection_privacy_photos,
    "android.permission.READ_MEDIA_VIDEO" to R.string.inspection_privacy_videos,
    "android.permission.READ_MEDIA_AUDIO" to R.string.inspection_privacy_audio_files,
    "android.permission.SYSTEM_ALERT_WINDOW" to R.string.inspection_privacy_draw_over_apps,
    "android.permission.MANAGE_EXTERNAL_STORAGE" to R.string.inspection_privacy_manage_files,
    "android.permission.PACKAGE_USAGE_STATS" to R.string.inspection_privacy_usage_stats,
)
