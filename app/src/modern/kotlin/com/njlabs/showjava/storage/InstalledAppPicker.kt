package com.njlabs.showjava.storage

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import kotlinx.coroutines.CancellationException

@Composable
internal fun InstalledAppPicker(
    showSystemApps: Boolean,
    onShowSystemApps: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSelect: (InstalledApp) -> Unit,
) {
    val packages = LocalContext.current.packageManager
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(packages) {
        try {
            apps = packages.launchableApps()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            failed = true
        }
    }
    val installed = remember(apps, showSystemApps) {
        apps?.filter { showSystemApps || !it.isSystem }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.installed_choose)) },
        text = {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = showSystemApps,
                        role = Role.Switch,
                        onValueChange = onShowSystemApps,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.installed_show_system), modifier = Modifier.weight(1f))
                    Switch(showSystemApps, onCheckedChange = null)
                }
                when {
                    failed -> Text(stringResource(R.string.installed_unavailable))
                    installed == null -> Text(stringResource(R.string.installed_loading))
                    installed.isEmpty() -> Text(stringResource(R.string.installed_empty))
                    else -> {
                        Text(stringResource(R.string.installed_base_apk), modifier = Modifier.padding(bottom = 8.dp))
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                            items(installed, key = { it.packageName }) { app ->
                                ListItem(
                                    modifier = Modifier.clickable { onSelect(app) },
                                    supportingContent = {
                                        Text(app.packageName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    },
                                ) {
                                    Text(app.label.ifBlank { app.packageName }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
