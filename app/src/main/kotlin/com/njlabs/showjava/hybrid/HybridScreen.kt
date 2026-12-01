package com.njlabs.showjava.hybrid

import android.content.ActivityNotFoundException
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.njlabs.showjava.R
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.results.ContinuousSource
import com.njlabs.showjava.results.ResultMessage
import com.njlabs.showjava.results.SourceActions
import com.njlabs.showjava.results.SourceWrapToggle
import com.njlabs.showjava.results.sourceLabel
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import java.io.IOException

private const val INITIAL_GROUP_SIZE = 4

@Composable
internal fun HybridScreen(
    model: HybridBrowserViewModel,
    readerPreferences: ReaderPreferences,
    onWrapLinesChange: (Boolean) -> Unit,
    onViewerSettings: () -> Unit,
    onBack: () -> Unit,
    javaResultExists: Boolean,
    onDecompile: (() -> Unit)?,
    workerBusy: Boolean,
) {
    val state by model.state.collectAsStateWithLifecycle()
    val exporting by model.exportState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var pickerMessage by remember { mutableStateOf<Int?>(null) }
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        model.export(it, raw = false)
    }
    val saveRaw = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        model.export(it, raw = true)
    }
    val zipName = stringResource(R.string.hybrid_zip_name)
    val disassemblyZipName = stringResource(R.string.hybrid_hermes_zip_name)
    val rawFallbackName = stringResource(R.string.hybrid_raw_name)
    fun launchExport(rawName: String? = null, zipFileName: String = zipName) {
        pickerMessage = null
        try {
            if (rawName == null) saveZip.launch(zipFileName) else saveRaw.launch(rawName)
        } catch (_: ActivityNotFoundException) {
            model.cancelExportPicker()
            pickerMessage = R.string.result_export_picker_unavailable
        } catch (_: SecurityException) {
            model.cancelExportPicker()
            pickerMessage = R.string.result_export_picker_unavailable
        }
    }
    val save: (List<HybridArtifact>, Boolean) -> Unit = { files, raw ->
        if (model.prepareExport(files, raw)) {
            launchExport(if (raw) rawFileName(files.single().id.path, rawFallbackName) else null)
        }
    }

    val pickerError = pickerMessage?.let { stringResource(it) }
    val exportMessage = exporting.message?.let { stringResource(it) }
    LaunchedEffect(pickerError) {
        if (pickerError != null) snackbar.showSnackbar(pickerError)
    }
    LaunchedEffect(exportMessage) {
        if (exportMessage != null) snackbar.showSnackbar(exportMessage)
    }

    val input = state.input
    val scan = state.scan
    val artifacts = scan?.artifacts.orEmpty()
    var openedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var browseSources by rememberSaveable(openedKey) { mutableStateOf(false) }
    var mapKey by rememberSaveable(openedKey) { mutableStateOf<String?>(null) }
    var sourceOrdinal by rememberSaveable(openedKey) { mutableStateOf<Int?>(null) }
    var browseHermes by rememberSaveable(openedKey) { mutableStateOf(false) }
    var hermesFunctionId by rememberSaveable(openedKey) { mutableStateOf<Int?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var coverageShown by rememberSaveable { mutableStateOf(false) }
    val file = artifacts.firstOrNull { it.id.key == openedKey }
    val selectedFiles = remember(selected, artifacts) { artifacts.filter { it.id.key in selected } }
    val busy = workerBusy || state.phase == HybridBrowserPhase.BUSY || state.phase == HybridBrowserPhase.SCANNING
    val canExport = state.phase == HybridBrowserPhase.READY && !busy && !exporting.exporting && !exporting.pickerOpen
    val goBack = {
        when {
            state.phase == HybridBrowserPhase.MISSING -> onBack()
            hermesFunctionId != null -> hermesFunctionId = null
            browseHermes -> browseHermes = false
            sourceOrdinal != null -> sourceOrdinal = null
            browseSources -> browseSources = false
            selected.isNotEmpty() -> selected = emptySet()
            openedKey != null -> openedKey = null
            else -> onBack()
        }
    }
    BackHandler(onBack = goBack)

    fun toggleSelection(artifact: HybridArtifact) {
        val id = artifact.id.key
        selected = if (id in selected) selected - id else selected + id
    }

    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        val expanded = maxWidth >= 840.dp
        val listWidth = (maxWidth * 0.2475f).coerceIn(216.dp, 360.dp)
        val compactFile = file != null && !expanded
        val listScroll = rememberLazyListState()
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = goBack) {
                    AppIcon(AppGlyph.BACK, contentDescription = stringResource(R.string.result_back))
                }
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        if (compactFile) sourceLabel(checkNotNull(file).id.path.substringAfterLast('/'))
                        else stringResource(R.string.hybrid_browse),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.semantics { heading() },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (input != null) {
                        Text(
                            if (compactFile) partName(input, scan, checkNotNull(file).id.part) else sourceLabel(input.displayName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            HorizontalDivider()
            if (exporting.exporting) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.hybrid_exporting),
                        modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    TextButton(onClick = model::cancelExport) {
                        Text(stringResource(R.string.result_export_cancel))
                    }
                }
            }
            if (selectedFiles.isNotEmpty()) {
                SelectionBar(selectedFiles.size, canExport, { save(selectedFiles, false) }) { selected = emptySet() }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.phase == HybridBrowserPhase.MISSING -> MissingSnapshot(state.replaced, onBack)
                    input == null && state.phase == HybridBrowserPhase.READY ->
                        ResultMessage(R.string.hybrid_scan_failed, onRetry = model::retry)
                    input == null -> ResultMessage(R.string.hybrid_scanning, loading = true)
                    else -> Row(Modifier.fillMaxSize()) {
                        if (!compactFile) {
                            ArtifactList(
                                input, state, listScroll, selected, file?.id?.key,
                                modifier = if (expanded) Modifier.width(listWidth).fillMaxHeight() else Modifier.weight(1f),
                                onCoverage = { coverageShown = true },
                                onOpen = { if (selected.isEmpty()) openedKey = it.id.key else toggleSelection(it) },
                                onSelect = ::toggleSelection,
                                onCancel = model::cancelScan,
                                onRetry = model::retry,
                                onDecompile = onDecompile.takeIf { !busy && !exporting.exporting },
                                showJavaAction = !javaResultExists,
                            )
                        }
                        if (expanded) VerticalDivider(Modifier.fillMaxHeight())
                        if (file != null) {
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                key(file.id.key) {
                                    if (file.kind == HybridKind.HERMES) {
                                        HybridHermesBrowser(
                                            artifactTitle(file), file, model, browseHermes, hermesFunctionId, readerPreferences,
                                            onWrapLinesChange, onViewerSettings, snackbar, busy, exporting.exporting,
                                            onBrowse = { browseHermes = true },
                                            onOpenFunction = { hermesFunctionId = it },
                                            onExportRaw = { save(listOf(file), true) },
                                            onExportDisassembly = { id ->
                                                if (model.prepareHermesExport(file, id)) {
                                                    launchExport(zipFileName = disassemblyZipName)
                                                }
                                            },
                                            canExport = canExport,
                                        )
                                    } else if (browseSources) {
                                        val mapFiles = remember(artifacts) { artifacts.filter { it.kind == HybridKind.MAP } }
                                        HybridMapBrowser(
                                            file, model, mapFiles, mapKey, sourceOrdinal, input, scan, readerPreferences,
                                            onWrapLinesChange, onViewerSettings, snackbar, busy, exporting.exporting,
                                            onSelectMap = { mapKey = it?.id?.key; sourceOrdinal = null },
                                            onOpenSource = { sourceOrdinal = it },
                                            onExportSource = { sources, source ->
                                                if (canExport && model.prepareMapExport(sources, source)) launchExport()
                                            },
                                            canExport = canExport,
                                        )
                                    } else {
                                        ArtifactPreview(
                                            file, model, readerPreferences, onWrapLinesChange, onViewerSettings, snackbar,
                                            busy, exporting.exporting, { save(listOf(file), true) }.takeIf { canExport },
                                            { browseSources = true }.takeIf { file.kind == HybridKind.JAVASCRIPT || file.kind == HybridKind.MAP },
                                        )
                                    }
                                }
                            }
                        } else if (expanded) {
                            Box(Modifier.weight(1f).fillMaxHeight()) { ResultMessage(R.string.result_select_file) }
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp))
    }

    if (coverageShown && scan != null) {
        CoverageDialog(scan, input?.apkCount ?: scan.parts.size) { coverageShown = false }
    }
}

@Composable
private fun ArtifactList(
    input: StagedInput,
    state: HybridBrowserState,
    scroll: LazyListState,
    selected: Set<String>,
    openedKey: String?,
    modifier: Modifier,
    onCoverage: () -> Unit,
    onOpen: (HybridArtifact) -> Unit,
    onSelect: (HybridArtifact) -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDecompile: (() -> Unit)?,
    showJavaAction: Boolean,
) {
    val scan = state.scan
    val artifacts = scan?.artifacts.orEmpty()
    val groups = remember(artifacts) { artifacts.groupBy(HybridArtifact::kind) }
    val evidence = remember(scan?.evidence) { scan?.evidence.orEmpty().groupBy(HybridEvidence::framework) }
    var expandedGroups by rememberSaveable { mutableIntStateOf(0) }
    val scanning = state.phase == HybridBrowserPhase.SCANNING
    val empty = artifacts.isEmpty() && scan?.outcome in setOf(HybridOutcome.COMPLETE, HybridOutcome.PARTIAL)
    LazyColumn(modifier.fillMaxWidth(), state = scroll, contentPadding = PaddingValues(vertical = 8.dp)) {
        if (scanning || state.phase == HybridBrowserPhase.BUSY || state.phase == HybridBrowserPhase.LOADING) {
            item("progress") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(
                        stringResource(if (state.phase == HybridBrowserPhase.BUSY) R.string.hybrid_waiting else R.string.hybrid_scanning),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    if (scanning || state.phase == HybridBrowserPhase.BUSY) {
                        TextButton(onClick = onCancel) { Text(stringResource(R.string.hybrid_scan_cancel)) }
                    }
                }
            }
        }
        if (empty) {
            item("empty") {
                ListHeading(if (scan?.outcome == HybridOutcome.COMPLETE) R.string.hybrid_empty else R.string.hybrid_partial_empty)
            }
        }
        if (scan != null) {
            item("coverage") { CoverageRow(scan, input.apkCount, onCoverage) }
        }
        if (empty) item("runtime") { SupportingText(stringResource(R.string.hybrid_runtime_code)) }
        if (scan?.outcome in setOf(HybridOutcome.FAILED, HybridOutcome.CANCELLED, HybridOutcome.PARTIAL)) {
            item("retry") { TextButton(onClick = onRetry, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(stringResource(R.string.result_retry))
            } }
        }
        if (!scanning && scan != null && !empty && scan.outcome != HybridOutcome.CANCELLED && scan.outcome != HybridOutcome.FAILED) {
            item("frameworks") {
                if (evidence.isEmpty()) SupportingText(stringResource(R.string.hybrid_framework_unknown))
                else TextButton(onClick = onCoverage, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(evidence.keys.map { frameworkName(it) }.joinToString(" · "))
                }
            }
        }
        if (scanning && artifacts.isNotEmpty()) item("found") { ListHeading(R.string.hybrid_found_so_far) }
        for (kind in HybridKind.entries) {
            val files = groups[kind].orEmpty()
            if (files.isEmpty()) continue
            val groupFlag = 1 shl kind.ordinal
            val open = expandedGroups and groupFlag != 0
            item("kind-$kind") { ListHeading(kind.title) }
            val visible = if (open) files else files.take(INITIAL_GROUP_SIZE)
            items(visible, key = { "file-${it.id.key}" }) { artifact ->
                ArtifactRow(
                    artifact, partName(input, scan, artifact.id.part), artifact.id.key in selected, artifact.id.key == openedKey,
                    { onOpen(artifact) }, { onSelect(artifact) },
                )
            }
            if (files.size > INITIAL_GROUP_SIZE) item("expand-$kind") {
                TextButton(
                    onClick = { expandedGroups = expandedGroups xor groupFlag },
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) {
                    Text(if (open) stringResource(R.string.hybrid_show_fewer) else stringResource(R.string.hybrid_show_all, files.size))
                }
            }
        }
        if (showJavaAction || empty) {
            item("java") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    if (!empty) Text(stringResource(R.string.hybrid_java_not_decompiled))
                    val label = if (empty) R.string.inspection_decompile_to_java else R.string.hybrid_decompile
                    TextButton(onClick = { onDecompile?.invoke() }, enabled = onDecompile != null) { Text(stringResource(label)) }
                }
            }
        }
    }
}

@Composable
private fun ArtifactRow(
    artifact: HybridArtifact,
    part: String,
    selected: Boolean,
    opened: Boolean,
    onOpen: () -> Unit,
    onSelect: () -> Unit,
) {
    val context = LocalContext.current
    val size = Formatter.formatShortFileSize(context, artifact.size)
    Surface(color = if (selected || opened) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .combinedClickable(
                    role = Role.Button, onClick = onOpen, onLongClick = onSelect,
                    onLongClickLabel = stringResource(R.string.hybrid_select_file),
                )
                .semantics { this.selected = selected }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val glyph = if (selected) AppGlyph.CHECK else if (artifact.kind == HybridKind.HERMES) AppGlyph.CHIP else AppGlyph.FILE
            AppIcon(glyph)
            Column(Modifier.weight(1f)) {
                Text(
                    sourceLabel(artifact.id.path), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(R.string.hybrid_file_origin, part, size),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SelectionBar(count: Int, enabled: Boolean, onExport: () -> Unit, onClear: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onExport, enabled = enabled, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.hybrid_export_selected, count))
                }
                IconButton(onClick = onClear) {
                    AppIcon(AppGlyph.CLOSE, contentDescription = stringResource(R.string.hybrid_clear_selection))
                }
            }
            Text(stringResource(R.string.hybrid_export_description), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CoverageRow(scan: HybridScan, partCount: Int, onOpen: () -> Unit) {
    val unresolved = scan.parts.sumOf {
        it.gaps.size + if (scan.outcome != HybridOutcome.SCANNING && !it.scanned && it.gaps.isEmpty()) 1 else 0
    }
    val label = stringResource(
        R.string.hybrid_coverage_counts, stringResource(scan.outcome.label), scan.parts.count { it.scanned }, partCount,
    )
    val colors = MaterialTheme.colorScheme
    val incomplete = scan.outcome != HybridOutcome.COMPLETE && scan.outcome != HybridOutcome.SCANNING || unresolved > 0
    val accent = if (!incomplete) colors.onSurfaceVariant
        else if (colors.background.luminance() < 0.5f) Color(0xFFFFCC80) else Color(0xFF805100)
    TextButton(onClick = onOpen, modifier = Modifier.padding(horizontal = 8.dp)) {
        AppIcon(if (incomplete) AppGlyph.WARNING else AppGlyph.INFO, tint = accent)
        Text(
            if (unresolved == 0) label else pluralStringResource(R.plurals.hybrid_coverage_unresolved, unresolved, label, unresolved),
            Modifier.padding(start = 8.dp), color = accent,
        )
    }
}

@Composable
private fun CoverageDialog(scan: HybridScan, partCount: Int, onClose: () -> Unit) {
    val framework = stringResource(R.string.hybrid_frameworks)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.hybrid_coverage)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text(stringResource(R.string.hybrid_coverage_counts, stringResource(scan.outcome.label),
                        scan.parts.count { it.scanned }, partCount))
                }
                item { Text(stringResource(R.string.hybrid_scan_scope)) }
                if (scan.evidence.isEmpty()) item { Text(stringResource(R.string.hybrid_framework_unknown)) }
                else {
                    item { Text(framework, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall) }
                    items(scan.evidence) { evidence ->
                        val origin = scan.parts.firstOrNull { it.ordinal == evidence.part }?.name
                        val description = stringResource(R.string.hybrid_framework_evidence,
                            frameworkName(evidence.framework), listOfNotNull(origin, evidence.path).joinToString(" · ").let(::sourceLabel))
                        Text(stringResource(R.string.hybrid_coverage_detail, stringResource(R.string.hybrid_coverage_info), description))
                    }
                }
                items(scan.parts, key = { it.ordinal }) { part ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val status = if (part.scanned) R.string.hybrid_part_scanned else R.string.hybrid_part_unscanned
                        Text(
                            stringResource(R.string.hybrid_coverage_part, sourceLabel(part.name), stringResource(status)),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        for ((gap, count) in part.gaps) {
                            val type = if (gap == HybridGap.UNSAFE_PATH || gap == HybridGap.DUPLICATE) {
                                R.string.hybrid_coverage_review
                            } else {
                                R.string.hybrid_coverage_unchecked
                            }
                            Text(stringResource(R.string.hybrid_coverage_detail, stringResource(type), stringResource(gap.label, count)))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(android.R.string.ok)) } },
    )
}

@Composable
private fun ArtifactPreview(
    file: HybridArtifact,
    model: HybridBrowserViewModel,
    preferences: ReaderPreferences,
    onWrapLinesChange: (Boolean) -> Unit,
    onViewerSettings: () -> Unit,
    snackbar: SnackbarHostState,
    busy: Boolean,
    exporting: Boolean,
    onExport: (() -> Unit)?,
    onBrowseSources: (() -> Unit)?,
) {
    val title = artifactTitle(file)
    if (!file.textPreview) {
        Column(Modifier.fillMaxSize()) {
            PreviewHeading(title)
            PreviewAction(R.string.hybrid_map_sources, onBrowseSources)
            PreviewAction(R.string.hybrid_export_raw, onExport)
            HorizontalDivider()
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.hybrid_raw_only))
            }
        }
        return
    }
    var format by rememberSaveable { mutableStateOf(false) }
    HybridTextPreview(
        if (format) stringResource(R.string.hybrid_formatted_javascript) else title,
        file.id.path, preferences, onWrapLinesChange, onViewerSettings, snackbar, busy, exporting,
        formatted = format,
        controls = {
            FlowRow(Modifier.fillMaxWidth()) {
                PreviewAction(R.string.hybrid_map_sources, onBrowseSources)
                PreviewAction(R.string.hybrid_export_raw, onExport)
                if (file.kind == HybridKind.JAVASCRIPT) {
                    FilterChip(
                        selected = format, enabled = !busy,
                        onClick = { format = !format },
                        label = { Text(stringResource(R.string.hybrid_format_javascript)) },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
        },
    ) { segment -> model.preview(file, segment, formatted = format) }
}

@Composable
internal fun HybridTextPreview(
    title: String,
    fileName: String,
    preferences: ReaderPreferences,
    onWrapLinesChange: (Boolean) -> Unit,
    onViewerSettings: () -> Unit,
    snackbar: SnackbarHostState,
    busy: Boolean,
    exporting: Boolean,
    formatted: Boolean = false,
    cancellable: Boolean = false,
    @StringRes fullCopyLabel: Int = R.string.reader_copy_file,
    @StringRes fullCopiedLabel: Int = R.string.reader_copied,
    controls: @Composable (HybridPreviewStatus) -> Unit = {},
    load: suspend (Int) -> HybridPreview,
) {
    var segment by rememberSaveable(formatted) { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var cancelled by rememberSaveable(segment, formatted) { mutableStateOf(false) }
    var error by remember(segment, attempt, busy, formatted, cancelled) { mutableStateOf<HybridPreviewError?>(null) }
    val current = key(segment, attempt, busy, formatted, cancelled) {
        val preview by produceState<HybridPreview?>(null) {
            if (!busy && !cancelled) {
                try {
                    value = load(segment)
                } catch (_: HybridFormatUnavailable) {
                    error = HybridPreviewError(R.string.hybrid_format_unavailable, retry = false)
                } catch (failure: HybridHermesException) {
                    error = failure.reason.previewError
                } catch (_: HybridBusyException) {
                    error = HybridPreviewError(R.string.hybrid_busy)
                } catch (_: IOException) {
                    error = HybridPreviewError(R.string.hybrid_preview_unavailable)
                } catch (_: SecurityException) {
                    error = HybridPreviewError(R.string.hybrid_preview_unavailable)
                }
            }
        }
        preview
    }
    Column(Modifier.fillMaxSize()) {
        key(segment, attempt, formatted) {
            val scroll = rememberLazyListState()
            PreviewHeading(title) {
                val excerpt = (current?.segmentCount ?: 1) > 1 || current?.limited == true
                SourceWrapToggle(preferences.wrapLines, onWrapLinesChange)
                SourceActions(
                    fileName, current?.document, scroll, snackbar, onViewerSettings, exporting,
                    copyLabel = if (excerpt) R.string.hybrid_copy_segment else fullCopyLabel,
                    copiedLabel = if (excerpt) R.string.hybrid_segment_copied else fullCopiedLabel,
                )
            }
            controls(
                when {
                    current != null -> HybridPreviewStatus.AVAILABLE
                    error != null || cancelled -> HybridPreviewStatus.UNAVAILABLE
                    else -> HybridPreviewStatus.LOADING
                },
            )
            HorizontalDivider()
            val failure = error
            when {
                cancelled -> ResultMessage(R.string.hybrid_hermes_interrupted, onRetry = { cancelled = false })
                current == null && failure == null && cancellable -> {
                    HermesLoading(if (busy) R.string.hybrid_waiting else R.string.hybrid_hermes_decoding) { cancelled = true }
                }
                busy -> ResultMessage(R.string.hybrid_waiting, loading = true)
                failure != null -> {
                    val retry: (() -> Unit)? = if (failure.retry) ({ attempt++ }) else null
                    ResultMessage(failure.message, onRetry = retry)
                }
                current == null -> ResultMessage(R.string.hybrid_preview_loading, loading = true)
                else -> {
                    if (current.segmentCount > 1 || current.limited) {
                        SegmentControls(current, segment, !cancellable || !exporting, { segment-- }, { segment++ })
                    }
                    if (current.limited) SupportingText(stringResource(R.string.hybrid_preview_limited))
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ContinuousSource(
                            current.document, fileName, preferences.copy(syntaxHighlighting = false), scroll, showPosition = true,
                        ) { attempt++ }
                    }
                }
            }
        }
    }
}

internal enum class HybridPreviewStatus { LOADING, AVAILABLE, UNAVAILABLE }

internal data class HybridPreviewError(@StringRes val message: Int, val retry: Boolean = true)

@Composable
internal fun PreviewHeading(title: String, controls: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title, modifier = Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
        )
        controls()
    }
}

@Composable
internal fun PreviewAction(@StringRes label: Int, onClick: (() -> Unit)?) {
    if (onClick != null) {
        TextButton(onClick = onClick, modifier = Modifier.padding(horizontal = 8.dp)) { Text(stringResource(label)) }
    }
}

@Composable
private fun artifactTitle(file: HybridArtifact): String =
    file.hermesVersion?.let { stringResource(R.string.hybrid_hermes_version, it) } ?: stringResource(
        when (file.kind) {
            HybridKind.MAP -> R.string.hybrid_source_map
            HybridKind.WEB -> R.string.hybrid_web_asset
            else -> file.kind.title
        },
    )

@Composable
private fun SegmentControls(
    preview: HybridPreview,
    segment: Int,
    enabled: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Text(
            stringResource(R.string.hybrid_segment, segment + 1, preview.segmentCount, preview.start, preview.endExclusive),
            Modifier.padding(horizontal = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = enabled && segment > 0, onClick = onPrevious) {
                Text(stringResource(R.string.hybrid_previous_segment))
            }
            TextButton(enabled = enabled && segment < preview.segmentCount - 1, onClick = onNext) {
                Text(stringResource(R.string.hybrid_next_segment))
            }
        }
    }
}

@Composable
private fun MissingSnapshot(replaced: Boolean, onBack: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text(
            stringResource(if (replaced) R.string.hybrid_snapshot_replaced else R.string.hybrid_snapshot_gone),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Text(stringResource(R.string.hybrid_snapshot_export_hint), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onBack) { Text(stringResource(R.string.hybrid_back_to_workspace)) }
    }
}

@Composable
private fun ListHeading(@StringRes title: Int) {
    Text(
        stringResource(title), Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun SupportingText(text: String) {
    Text(
        text, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
internal fun partName(input: StagedInput, scan: HybridScan?, ordinal: Int): String =
    sourceLabel(scan?.parts?.firstOrNull { it.ordinal == ordinal }?.name
        ?: input.apkPartNames.getOrNull(ordinal)
        ?: if (input.apkCount == 1) input.displayName else stringResource(R.string.hybrid_part_fallback, ordinal + 1))

@Composable
private fun frameworkName(framework: HybridFramework): String = stringResource(framework.label)

@get:StringRes
internal val HybridFramework.label: Int get() = when (this) {
    HybridFramework.REACT_NATIVE -> R.string.hybrid_framework_react_native
    HybridFramework.EXPO -> R.string.hybrid_framework_expo
    HybridFramework.CORDOVA -> R.string.hybrid_framework_cordova
    HybridFramework.IONIC -> R.string.hybrid_framework_ionic
    HybridFramework.CAPACITOR -> R.string.hybrid_framework_capacitor
    HybridFramework.NATIVESCRIPT -> R.string.hybrid_framework_nativescript
}

@get:StringRes
private val HybridKind.title: Int get() = when (this) {
    HybridKind.JAVASCRIPT -> R.string.hybrid_javascript
    HybridKind.WEB -> R.string.hybrid_web_assets
    HybridKind.MAP -> R.string.hybrid_source_maps
    HybridKind.HERMES -> R.string.hybrid_hermes
}

@get:StringRes
private val HybridOutcome.label: Int get() = when (this) {
    HybridOutcome.SCANNING -> R.string.hybrid_scanning
    HybridOutcome.COMPLETE -> R.string.hybrid_scan_complete
    HybridOutcome.PARTIAL -> R.string.hybrid_scan_partial
    HybridOutcome.FAILED -> R.string.hybrid_scan_failed
    HybridOutcome.CANCELLED -> R.string.hybrid_scan_cancelled
}

@get:StringRes
private val HybridGap.label: Int get() = when (this) {
    HybridGap.ARCHIVE_LIMIT -> R.string.hybrid_gap_archive_limit
    HybridGap.UNREADABLE -> R.string.hybrid_gap_unreadable
    HybridGap.UNSAFE_PATH -> R.string.hybrid_gap_unsafe_path
    HybridGap.DUPLICATE -> R.string.hybrid_gap_duplicate
    HybridGap.PROBE_LIMIT -> R.string.hybrid_gap_probe_limit
    HybridGap.ENTRY_UNREADABLE -> R.string.hybrid_gap_entry_unreadable
    HybridGap.ARTIFACT_LIMIT -> R.string.hybrid_gap_artifact_limit
    HybridGap.TIME_LIMIT -> R.string.hybrid_gap_time_limit
}

private fun rawFileName(path: String, fallback: String): String = sourceLabel(path.substringAfterLast('/'))
    .map { if (it in "\\/:*?\"<>|") '_' else it }.joinToString("")
    .take(100).trimEnd { it.isHighSurrogate() }.trim().ifEmpty { fallback }
