package com.njlabs.showjava.hybrid

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.results.ResultMessage
import com.njlabs.showjava.results.sourceLabel
import com.njlabs.showjava.ui.ShowJavaAccent
import java.io.IOException

@Composable
internal fun HybridHermesBrowser(
    title: String,
    artifact: HybridArtifact,
    model: HybridBrowserViewModel,
    browsing: Boolean,
    functionId: Int?,
    preferences: ReaderPreferences,
    onWrapLinesChange: (Boolean) -> Unit,
    onViewerSettings: () -> Unit,
    snackbar: SnackbarHostState,
    busy: Boolean,
    exporting: Boolean,
    onBrowse: () -> Unit,
    onOpenFunction: (Int) -> Unit,
    onExportRaw: () -> Unit,
    onExportDisassembly: (Int) -> Unit,
    canExport: Boolean,
) {
    val version = artifact.hermesVersion
    val unavailable = when (artifact.hermesForm) {
        HermesForm.DELTA -> R.string.hybrid_hermes_delta
        HermesForm.TRUNCATED, null -> R.string.hybrid_hermes_truncated
        HermesForm.EXECUTION -> when {
            version == null -> R.string.hybrid_hermes_truncated
            !supportsHermes(version) -> R.string.hybrid_hermes_unsupported_version
            else -> null
        }
    }
    if (!browsing || unavailable != null) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            PreviewHeading(title)
            HorizontalDivider()
            HermesText(stringResource(R.string.hybrid_hermes_header))
            if (unavailable != null) HermesText(stringResource(unavailable))
            FlowRow(Modifier.padding(horizontal = 8.dp)) {
                if (unavailable == null) {
                    TextButton(enabled = !exporting, onClick = onBrowse) { Text(stringResource(R.string.hybrid_hermes_browse)) }
                }
                TextButton(enabled = canExport, onClick = onExportRaw) { Text(stringResource(R.string.hybrid_export_raw)) }
            }
        }
        return
    }

    var start by rememberSaveable { mutableIntStateOf(0) }
    val scroll = key(start) { rememberLazyListState() }
    if (functionId != null) {
        key(functionId) {
            val label = stringResource(R.string.hybrid_hermes_function, functionId)
            HybridTextPreview(
                stringResource(R.string.hybrid_hermes_disassembly), label, preferences, onWrapLinesChange,
                onViewerSettings, snackbar, busy, exporting, cancellable = true,
                fullCopyLabel = R.string.hybrid_hermes_copy, fullCopiedLabel = R.string.hybrid_hermes_copied,
                controls = { status ->
                    HermesText(label)
                    FlowRow(Modifier.padding(horizontal = 8.dp)) {
                        TextButton(
                            enabled = canExport && status == HybridPreviewStatus.AVAILABLE,
                            onClick = { onExportDisassembly(functionId) },
                        ) { Text(stringResource(R.string.hybrid_hermes_export)) }
                        TextButton(
                            enabled = canExport && status != HybridPreviewStatus.LOADING,
                            onClick = onExportRaw,
                        ) { Text(stringResource(R.string.hybrid_export_raw)) }
                    }
                },
            ) { segment -> model.previewHermesFunction(artifact, functionId, segment) }
        }
        return
    }

    var attempt by remember { mutableIntStateOf(0) }
    var cancelled by rememberSaveable(start) { mutableStateOf(false) }
    val read = key(start, attempt, busy, cancelled) {
        val result by produceState<HermesFunctionRead>(HermesFunctionRead.Loading) {
            if (!busy && !cancelled) {
                value = try {
                    HermesFunctionRead.Loaded(model.loadHermesFunctions(artifact, start))
                } catch (error: HybridHermesException) {
                    HermesFunctionRead.Failed(error.reason.previewError)
                } catch (_: HybridBusyException) {
                    HermesFunctionRead.Failed(HybridPreviewError(R.string.hybrid_busy))
                } catch (_: IOException) {
                    HermesFunctionRead.Failed(HybridPreviewError(R.string.hybrid_preview_unavailable))
                } catch (_: SecurityException) {
                    HermesFunctionRead.Failed(HybridPreviewError(R.string.hybrid_preview_unavailable))
                }
            }
        }
        result
    }
    Column(Modifier.fillMaxSize()) {
        PreviewHeading(stringResource(R.string.hybrid_hermes_functions))
        TextButton(
            enabled = canExport && (cancelled || read != HermesFunctionRead.Loading),
            onClick = onExportRaw, modifier = Modifier.padding(horizontal = 8.dp),
        ) { Text(stringResource(R.string.hybrid_export_raw)) }
        HorizontalDivider()
        when {
            cancelled -> ResultMessage(R.string.hybrid_hermes_interrupted, onRetry = { cancelled = false })
            read == HermesFunctionRead.Loading -> {
                HermesLoading(if (busy) R.string.hybrid_waiting else R.string.hybrid_hermes_decoding) { cancelled = true }
            }
            read is HermesFunctionRead.Failed -> {
                val retry: (() -> Unit)? = if (read.error.retry) ({ attempt++ }) else null
                ResultMessage(read.error.message, onRetry = retry)
            }
            read is HermesFunctionRead.Loaded -> {
                val page = read.page
                if (page.functions.isEmpty()) {
                    ResultMessage(R.string.hybrid_hermes_no_functions)
                } else {
                    if (start > 0 || page.nextStart != null) {
                        HermesText(stringResource(R.string.hybrid_hermes_range, start + 1, start + page.functions.size, page.total))
                        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                            TextButton(
                                enabled = start > 0 && !exporting,
                                onClick = { start = (start - HYBRID_HERMES_PAGE_SIZE).coerceAtLeast(0) },
                            ) { Text(stringResource(R.string.hybrid_hermes_previous)) }
                            TextButton(
                                enabled = page.nextStart != null && !exporting,
                                onClick = { page.nextStart?.let { start = it } },
                            ) {
                                Text(stringResource(R.string.hybrid_hermes_next))
                            }
                        }
                        HorizontalDivider()
                    }
                    LazyColumn(Modifier.weight(1f), state = scroll, contentPadding = PaddingValues(vertical = 4.dp)) {
                        items(page.functions, key = HybridHermesFunction::id) { function ->
                            HermesFunctionRow(function, enabled = !exporting) { onOpenFunction(function.id) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HermesLoading(@StringRes message: Int, onCancel: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        CircularProgressIndicator(Modifier.size(32.dp), color = ShowJavaAccent)
        Text(stringResource(message))
        TextButton(onClick = onCancel) { Text(stringResource(R.string.hybrid_hermes_cancel)) }
    }
}

@Composable
private fun HermesFunctionRow(function: HybridHermesFunction, enabled: Boolean, onOpen: () -> Unit) {
    val label = stringResource(R.string.hybrid_hermes_function, function.id)
    val location = pluralStringResource(
        R.plurals.hybrid_hermes_function_location, function.size, function.offset.toString(16), function.size,
    )
    Column(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onOpen).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            sourceLabel(function.name).ifBlank { stringResource(R.string.hybrid_hermes_unnamed) },
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        Text(
            stringResource(R.string.hybrid_hermes_function_detail, label, location),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HermesText(text: String) {
    Text(
        text, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

internal val HybridHermesFailure.previewError: HybridPreviewError get() = when (this) {
    HybridHermesFailure.UNSUPPORTED_FORM -> HybridPreviewError(R.string.hybrid_hermes_unsupported_form, retry = false)
    HybridHermesFailure.UNSUPPORTED_VERSION -> HybridPreviewError(R.string.hybrid_hermes_unsupported_version, retry = false)
    HybridHermesFailure.UNAVAILABLE -> HybridPreviewError(R.string.hybrid_hermes_unavailable)
    HybridHermesFailure.MALFORMED -> HybridPreviewError(R.string.hybrid_hermes_malformed, retry = false)
    HybridHermesFailure.LIMIT -> HybridPreviewError(R.string.hybrid_hermes_limit, retry = false)
    HybridHermesFailure.INTERRUPTED -> HybridPreviewError(R.string.hybrid_hermes_interrupted)
}

private sealed interface HermesFunctionRead {
    data object Loading : HermesFunctionRead
    data class Loaded(val page: HybridHermesPage) : HermesFunctionRead
    data class Failed(val error: HybridPreviewError) : HermesFunctionRead
}
