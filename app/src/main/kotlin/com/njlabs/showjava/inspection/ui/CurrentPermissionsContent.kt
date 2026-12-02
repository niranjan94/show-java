package com.njlabs.showjava.inspection.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.njlabs.showjava.R
import com.njlabs.showjava.inspection.CurrentPermissionReader
import com.njlabs.showjava.inspection.CurrentPermissions
import com.njlabs.showjava.inspection.ForegroundLocationGrant
import com.njlabs.showjava.inspection.InspectionOrigin
import com.njlabs.showjava.inspection.InspectionReport
import com.njlabs.showjava.inspection.PermissionGrant
import kotlinx.coroutines.launch

@Composable
internal fun rememberCurrentPermissions(report: InspectionReport, origin: InspectionOrigin?): CurrentPermissions? {
    val packages = LocalContext.current.applicationContext.packageManager
    val reader = remember(packages, report, origin) { CurrentPermissionReader(packages, report, origin) }
    val scope = rememberCoroutineScope()
    var result by remember(reader) { mutableStateOf<CurrentPermissions?>(null) }
    LifecycleResumeEffect(reader) {
        val read = scope.launch { result = reader.read() }
        onPauseOrDispose {
            read.cancel()
            result = null
        }
    }
    return result
}

internal fun LazyListScope.currentPermissionsLink(open: () -> Unit) {
    item("current-permissions-link") {
        ReportRow(title = stringResource(R.string.inspection_current_permissions), onClick = open) {
            ReportSecondary(stringResource(R.string.inspection_current_permissions_link))
        }
    }
}

internal fun LazyListScope.currentPermissionsContent(result: CurrentPermissions?, showMessage: (Int) -> Unit) {
    if (result !is CurrentPermissions.Available) {
        item("current-permissions-status") {
            ReportCard {
                ReportSecondary(stringResource(when (result) {
                    null -> R.string.inspection_current_permissions_loading
                    CurrentPermissions.Unavailable.FILE -> R.string.inspection_current_permissions_file
                    CurrentPermissions.Unavailable.UNKNOWN_ORIGIN -> R.string.inspection_current_permissions_older
                    CurrentPermissions.Unavailable.INCOMPLETE -> R.string.inspection_current_permissions_incomplete
                    CurrentPermissions.Unavailable.PACKAGE_UNAVAILABLE -> R.string.inspection_current_permissions_missing
                    CurrentPermissions.Unavailable.DIFFERENT_BUILD -> R.string.inspection_current_permissions_different
                    CurrentPermissions.Unavailable.LOOKUP_FAILED -> R.string.inspection_current_permissions_unknown
                }))
            }
        }
        return
    }

    item("current-permissions-settings") {
        val context = LocalContext.current
        ReportCard {
            ReportSecondary(stringResource(R.string.inspection_current_permissions_note))
            TextButton(onClick = {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", result.packageName, null))
                try {
                    context.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    showMessage(R.string.inspection_current_permissions_settings_unavailable)
                } catch (_: SecurityException) {
                    showMessage(R.string.inspection_current_permissions_settings_unavailable)
                }
            }) { Text(stringResource(R.string.inspection_current_permissions_settings)) }
        }
    }
    result.location?.let { location ->
        item("current-permissions-location") {
            ReportCard {
                ReportField(stringResource(R.string.inspection_current_permissions_foreground), stringResource(location.foreground.label))
                ReportField(stringResource(R.string.inspection_current_permissions_background), stringResource(location.background.label))
            }
        }
    }
    if (result.requested.isEmpty()) {
        item("current-permissions-empty") {
            ReportSecondary(stringResource(R.string.inspection_current_permissions_empty))
        }
    } else {
        item("current-permissions-heading") {
            ReportHeading(stringResource(R.string.inspection_current_permissions_requested))
        }
        items(result.requested.entries.toList(), key = { "grant-${it.key}" }) { (name, grant) ->
            val label = privacyPermissionLabels[name]?.let { resource ->
                val locale = LocalConfiguration.current.locales[0]
                stringResource(resource).replaceFirstChar { it.titlecase(locale) }
            }
            ReportCard {
                ReportField(label ?: name, stringResource(grant.label))
                if (label != null) ReportSecondary(name)
            }
        }
    }
}

private val PermissionGrant.label: Int get() = when (this) {
    PermissionGrant.GRANTED -> R.string.inspection_permission_granted
    PermissionGrant.NOT_GRANTED -> R.string.inspection_permission_not_granted
    PermissionGrant.NOT_REQUESTED -> R.string.inspection_permission_no_request
    PermissionGrant.UNKNOWN -> R.string.inspection_permission_grant_unknown
}

private val ForegroundLocationGrant.label: Int get() = when (this) {
    ForegroundLocationGrant.PRECISE -> R.string.inspection_location_precise_granted
    ForegroundLocationGrant.APPROXIMATE -> R.string.inspection_location_approximate_granted
    ForegroundLocationGrant.NOT_GRANTED -> PermissionGrant.NOT_GRANTED.label
    ForegroundLocationGrant.NOT_REQUESTED -> PermissionGrant.NOT_REQUESTED.label
    ForegroundLocationGrant.UNKNOWN -> PermissionGrant.UNKNOWN.label
}
