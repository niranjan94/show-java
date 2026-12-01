package com.njlabs.showjava.inspection.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import com.njlabs.showjava.inspection.BundledSdkInventory
import com.njlabs.showjava.inspection.BundledSdkMatch
import com.njlabs.showjava.inspection.BundledSdkPurpose
import com.njlabs.showjava.inspection.InspectionPart

@Composable
internal fun BundledSdkInventoryCard(inventory: BundledSdkInventory?, parts: Map<Int, InspectionPart>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    ReportCard {
        ReportHeading(stringResource(R.string.bundled_sdk_title))
        if (inventory == null) {
            ReportSecondary(stringResource(R.string.bundled_sdk_older_report))
        } else {
            val count = inventory.matches.size
            if (count == 0) {
                ReportSecondary(stringResource(R.string.bundled_sdk_no_matches))
            } else {
                ReportSecondary(pluralStringResource(R.plurals.bundled_sdk_match_count, count, count))
            }
            ReportSecondary(stringResource(R.string.bundled_sdk_scope))
            if (!inventory.complete) ReportSecondary(stringResource(R.string.bundled_sdk_partial))
            if (count > 0) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(if (expanded) R.string.bundled_sdk_hide_matches else R.string.bundled_sdk_show_matches))
                }
                if (expanded) inventory.matches.forEach { match -> BundledSdkMatchContent(match, parts) }
            }
        }
    }
}

@Composable
private fun BundledSdkMatchContent(match: BundledSdkMatch, parts: Map<Int, InspectionPart>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(match.name, style = MaterialTheme.typography.titleMedium)
        ReportSecondary(stringResource(R.string.bundled_sdk_vendor, match.vendor))
        ReportSecondary(stringResource(R.string.bundled_sdk_purpose, stringResource(match.purpose.label)))
        for (evidence in match.evidence) {
            val part = parts[evidence.partOrdinal]
            val location = if (part == null) evidence.dexEntry else {
                stringResource(R.string.inspection_origin, part.sourceName, evidence.dexEntry)
            }
            ReportSecondary(location)
            SelectionContainer {
                Text(evidence.descriptor, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

private val BundledSdkPurpose.label: Int
    get() = when (this) {
        BundledSdkPurpose.ADVERTISING -> R.string.bundled_sdk_advertising
        BundledSdkPurpose.ATTRIBUTION -> R.string.bundled_sdk_attribution
        BundledSdkPurpose.ANALYTICS -> R.string.bundled_sdk_analytics
        BundledSdkPurpose.CRASH_REPORTING -> R.string.bundled_sdk_crash_reporting
        BundledSdkPurpose.ERROR_MONITORING -> R.string.bundled_sdk_error_monitoring
    }
