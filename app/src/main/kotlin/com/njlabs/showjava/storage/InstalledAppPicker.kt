package com.njlabs.showjava.storage

import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import com.njlabs.showjava.ui.AppInitialTile
import com.njlabs.showjava.ui.appInitialTileSize
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InstalledAppPicker(
    showSystemApps: Boolean,
    onShowSystemApps: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSelect: (InstalledApp) -> Unit,
) {
    val packages = LocalContext.current.packageManager
    val iconSizePx = with(LocalDensity.current) { appInitialTileSize.roundToPx().coerceAtLeast(1) }
    val icons = remember(packages, LocalConfiguration.current, iconSizePx) {
        InstalledAppIcons(packages, iconSizePx)
    }
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    val listHeight = (windowHeight * 0.8f - 100.dp).coerceAtLeast(120.dp)
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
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
    val matching = remember(installed, search) {
        val term = search.trim()
        installed.orEmpty().filter {
            it.label.contains(term, ignoreCase = true) || it.packageName.contains(term, ignoreCase = true)
        }
    }
    val status = when {
        failed -> R.string.installed_unavailable
        installed == null -> R.string.installed_loading
        installed.isEmpty() -> R.string.installed_empty
        matching.isEmpty() -> R.string.installed_no_matches
        else -> null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        containerColor = colors.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.installed_choose),
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal),
            )
            IconButton(onClick = onDismiss) {
                AppIcon(AppGlyph.CLOSE, Modifier.size(24.dp), contentDescription = stringResource(R.string.installed_close_picker))
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().heightIn(max = listHeight),
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            item("search") {
                TextField(
                    value = search,
                    onValueChange = { search = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    placeholder = { Text(stringResource(R.string.installed_search)) },
                    shape = CircleShape,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainer,
                        unfocusedContainerColor = colors.surfaceContainer,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                    leadingIcon = { AppIcon(AppGlyph.SEARCH, Modifier.size(24.dp)) },
                    trailingIcon = if (search.isNotEmpty()) {
                        {
                            IconButton(onClick = { search = "" }) {
                                AppIcon(AppGlyph.CLOSE, contentDescription = stringResource(R.string.installed_clear_search))
                            }
                        }
                    } else null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                )
            }
            item("system") {
                Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
                            value = showSystemApps, role = Role.Switch, onValueChange = onShowSystemApps,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.installed_show_system), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Switch(showSystemApps, onCheckedChange = null)
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                }
            }
            if (status != null) {
                item("status") {
                    Text(
                        stringResource(status),
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            items(matching, key = { "app:${it.packageName}" }) { app ->
                InstalledAppRow(app, icons) { onSelect(app) }
            }
        }
    }
}

@Composable
private fun InstalledAppRow(app: InstalledApp, icons: InstalledAppIcons, onClick: () -> Unit) {
    val title = app.label.ifBlank { app.packageName }
    var icon by remember(icons, app.packageName) { mutableStateOf(icons.cached(app.packageName)) }
    LaunchedEffect(icons, app.packageName) {
        if (icon == null) icon = icons.load(app.packageName)
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(Modifier.size(appInitialTileSize).clearAndSetSemantics {}) {
            val bitmap = icon
            if (bitmap == null) {
                AppInitialTile(title, app.packageName)
            } else {
                Image(
                    bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                    contentDescription = null,
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (title != app.packageName) {
                Text(
                    app.packageName, style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        app.apkSizeBytes?.let { bytes ->
            Text(
                Formatter.formatShortFileSize(LocalContext.current, bytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
