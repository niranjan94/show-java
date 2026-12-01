package com.njlabs.showjava.hybrid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.results.ResultMessage
import com.njlabs.showjava.results.sourceLabel
import com.njlabs.showjava.storage.StagedInput
import java.io.IOException

@Composable
internal fun HybridMapBrowser(
    file: HybridArtifact,
    model: HybridBrowserViewModel,
    maps: List<HybridArtifact>,
    mapKey: String?,
    sourceOrdinal: Int?,
    input: StagedInput,
    scan: HybridScan?,
    preferences: ReaderPreferences,
    onWrapLinesChange: (Boolean) -> Unit,
    onViewerSettings: () -> Unit,
    snackbar: SnackbarHostState,
    busy: Boolean,
    exporting: Boolean,
    onSelectMap: (HybridArtifact?) -> Unit,
    onOpenSource: (Int) -> Unit,
    onExportSource: (HybridSources, HybridMapSource) -> Unit,
    canExport: Boolean,
) {
    var chooseMap by rememberSaveable { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val associated = maps.firstOrNull { it.id.key == mapKey }
    val result = key(mapKey, associated?.id, busy, reload) {
        val loaded by produceState<SourceMapRead>(SourceMapRead.Loading) {
            if (!busy) {
                value = try {
                    if (mapKey != null && associated == null) SourceMapRead.Message(R.string.hybrid_map_missing)
                    else model.loadSources(file, associated)?.let { SourceMapRead.Loaded(it) }
                        ?: SourceMapRead.Message(R.string.hybrid_map_missing)
                } catch (error: HybridMapException) {
                    SourceMapRead.Message(
                        when (error.reason) {
                            HybridMapFailure.MALFORMED -> R.string.hybrid_map_malformed
                            HybridMapFailure.LIMIT -> R.string.hybrid_map_limit
                            HybridMapFailure.UNSUPPORTED -> R.string.hybrid_map_unsupported
                        },
                    )
                } catch (_: HybridBusyException) {
                    SourceMapRead.Message(R.string.hybrid_busy, retry = true)
                } catch (_: IOException) {
                    SourceMapRead.Message(R.string.hybrid_preview_unavailable, retry = true)
                } catch (_: SecurityException) {
                    SourceMapRead.Message(R.string.hybrid_preview_unavailable, retry = true)
                }
            }
        }
        loaded
    }
    val sources = (result as? SourceMapRead.Loaded)?.sources
    val selected = sources?.sources?.firstOrNull { it.ordinal == sourceOrdinal && it.text != null }
    if (sources != null && selected != null) {
        val name = sourceName(selected)
        key(sources.origin, sources.map?.id, selected.ordinal) {
            HybridTextPreview(
                stringResource(R.string.hybrid_source_from_map), name, preferences, onWrapLinesChange,
                onViewerSettings, snackbar, busy, exporting,
                controls = {
                    MapProvenance(sources, input, scan)
                    MapText(name)
                    PreviewAction(
                        R.string.hybrid_source_export,
                        { onExportSource(sources, selected) }.takeIf { canExport },
                    )
                },
            ) { segment -> model.previewMapSource(selected, segment) }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            PreviewHeading(stringResource(R.string.hybrid_source_maps))
            if (file.kind == HybridKind.JAVASCRIPT && maps.isNotEmpty()) {
                PreviewAction(R.string.hybrid_map_choose) { chooseMap = true }
            }
            HorizontalDivider()
            when (result) {
                SourceMapRead.Loading -> ResultMessage(
                    if (busy) R.string.hybrid_waiting else R.string.hybrid_preview_loading,
                    loading = true,
                )
                is SourceMapRead.Message -> {
                    val retry: (() -> Unit)? = if (result.retry) ({ reload++ }) else null
                    ResultMessage(result.message, onRetry = retry)
                }
                is SourceMapRead.Loaded -> {
                    MapProvenance(result.sources, input, scan)
                    val entries = result.sources.sources
                    if (entries.isEmpty()) {
                        ResultMessage(R.string.hybrid_map_empty)
                    } else {
                        val repeated = remember(entries) {
                            entries.groupingBy { it.name?.let(::sourceLabel) }.eachCount()
                                .filterValues { it > 1 }.keys
                        }
                        LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
                            items(entries, key = HybridMapSource::ordinal) { source ->
                                SourceRow(source, source.name?.let(::sourceLabel) in repeated, onOpenSource)
                            }
                        }
                    }
                }
            }
        }
    }
    if (chooseMap) {
        val close = { chooseMap = false }
        AlertDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.hybrid_map_choose)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 440.dp)) {
                    if (mapKey != null) {
                        item("detected") {
                            TextButton(onClick = { onSelectMap(null); close() }) {
                                Text(stringResource(R.string.hybrid_map_use_detected))
                            }
                        }
                    }
                    items(maps, key = { it.id.key }) { map ->
                        Column(
                            Modifier.fillMaxWidth()
                                .clickable(role = Role.Button, onClick = { onSelectMap(map); close() })
                                .padding(vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(sourceLabel(map.id.path), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                            Text(partName(input, scan, map.id.part), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@Composable
private fun SourceRow(source: HybridMapSource, showOrdinal: Boolean, onOpenSource: (Int) -> Unit) {
    val available = source.text != null
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .clickable(enabled = available, role = Role.Button, onClick = { onOpenSource(source.ordinal) })
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val name = sourceName(source)
            Text(
                if (showOrdinal && !source.name.isNullOrBlank()) stringResource(R.string.hybrid_source_with_ordinal, name, source.ordinal + 1) else name,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
            if (!available) {
                Text(
                    stringResource(R.string.hybrid_source_no_text),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MapProvenance(sources: HybridSources, input: StagedInput, scan: HybridScan?) {
    val origin = when (sources.origin) {
        HybridMapOrigin.PACKAGED -> R.string.hybrid_map_from_packaged
        HybridMapOrigin.REFERENCED -> R.string.hybrid_map_from_reference
        HybridMapOrigin.ADJACENT -> R.string.hybrid_map_from_adjacent
        HybridMapOrigin.INLINE -> R.string.hybrid_map_from_inline
        HybridMapOrigin.USER_ASSOCIATED -> R.string.hybrid_map_from_user
    }
    val name = stringResource(origin)
    val map = sources.map
    if (map == null) {
        MapText(name)
    } else {
        val part = partName(input, scan, map.id.part)
        MapText(stringResource(R.string.hybrid_coverage_detail, name, part))
        MapText(sourceLabel(map.id.path))
    }
}

@Composable
private fun MapText(text: String) {
    Text(
        text, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun sourceName(source: HybridMapSource): String = source.name?.takeIf(String::isNotBlank)?.let(::sourceLabel)
    ?: stringResource(R.string.hybrid_source_unnamed, source.ordinal + 1)

private sealed interface SourceMapRead {
    data object Loading : SourceMapRead
    data class Loaded(val sources: HybridSources) : SourceMapRead
    data class Message(val message: Int, val retry: Boolean = false) : SourceMapRead
}
