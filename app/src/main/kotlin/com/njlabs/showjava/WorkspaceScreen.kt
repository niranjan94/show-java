package com.njlabs.showjava

import android.content.ActivityNotFoundException
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.njlabs.showjava.hybrid.hybridHint
import com.njlabs.showjava.hybrid.label
import com.njlabs.showjava.inspection.redactInspectionText
import com.njlabs.showjava.jobs.DecompileJob
import com.njlabs.showjava.jobs.DecompileResult
import com.njlabs.showjava.jobs.InspectionResult
import com.njlabs.showjava.jobs.JobEngine
import com.njlabs.showjava.jobs.JobFailure
import com.njlabs.showjava.jobs.JobNotificationAction
import com.njlabs.showjava.jobs.JobPhase
import com.njlabs.showjava.jobs.JobStage
import com.njlabs.showjava.jobs.PublishedArtifact
import com.njlabs.showjava.observation.observationTarget
import com.njlabs.showjava.preferences.PreferencesViewModel
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.InstalledAppPicker
import com.njlabs.showjava.storage.STAGED_INPUT_LIMIT_BYTES
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import com.njlabs.showjava.ui.AppInitialTile
import com.njlabs.showjava.ui.BrandMark
import com.njlabs.showjava.ui.ShowJavaAccent
import java.text.NumberFormat
import java.util.UUID

private val workspacePanelShape = RoundedCornerShape(24.dp)
private val workspaceCardShape = RoundedCornerShape(16.dp)
private val workspaceTileShape = RoundedCornerShape(12.dp)
private val workspaceWidth = 600.dp

@Composable
internal fun WorkspaceScreen(
    viewModel: InputViewModel,
    preferencesViewModel: PreferencesViewModel,
    scroll: ScrollState,
    onViewSources: (UUID) -> Unit,
    onExportResult: (UUID) -> Unit,
    onViewInspection: (UUID) -> Unit,
    onBrowseHybrid: (UUID) -> Unit,
    onHistory: () -> Unit,
    onLegacyHistory: () -> Unit,
    onSettings: () -> Unit,
    onNetworkObservation: (String?) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val jobs by viewModel.jobs.collectAsStateWithLifecycle()
    val preferences by preferencesViewModel.preferences.collectAsStateWithLifecycle()
    val preferenceFailed by preferencesViewModel.writeFailed.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { viewModel.select(it) }
    var mappingPickerInputId by rememberSaveable { mutableStateOf<String?>(null) }
    val mappingPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val inputId = mappingPickerInputId
        mappingPickerInputId = null
        if (inputId != null) viewModel.selectMapping(uri, UUID.fromString(inputId))
    }
    var chooseInstalledApp by rememberSaveable { mutableStateOf(false) }
    var chooseEngine by rememberSaveable { mutableStateOf(false) }
    var reviewedResult by rememberSaveable { mutableStateOf<String?>(null) }
    val input = state.input
    val packages = LocalContext.current.packageManager
    val installedPackage = input?.takeIf { it.isInstalled }?.packageName
    val observationPackage = remember(packages, installedPackage) {
        installedPackage?.takeIf { packages.observationTarget(it) != null }
    }
    val openNetworkObservation = { onNetworkObservation(observationPackage) }
    val job = jobs.snapshot.job?.takeIf { jobs.available }
    val recent = jobs.snapshot.result
    val engines = input?.let { staged -> JobEngine.entries.filter { it.supports(staged.format) } }.orEmpty()
    val active = jobs.preparing || job?.phase?.isActive == true
    val activeInspection = if (jobs.preparing) jobs.preparingInspection else job?.isInspection == true
    val canImport = !state.busy && !jobs.preparing
    val canStart = canImport && jobs.available && !jobs.busy && !active
    val jobUsesInput = job != null && input != null && (job.inputId?.let { it == input.id } ?: (job.inputName == input.displayName))
    val completed = recent?.takeIf {
        job?.phase == JobPhase.SUCCEEDED && it.id == job.id && jobUsesInput && it.id.toString() != reviewedResult
    }
    val lastArtifact = jobs.snapshot.artifacts.firstOrNull()
    val inspectionJob = job?.takeIf { it.isInspection && it.phase == JobPhase.SUCCEEDED && jobUsesInput }
    val finishedInspection = inspectionJob?.let { finished ->
        jobs.snapshot.artifacts.firstOrNull { it.id == finished.id } as? InspectionResult
    }
    val stoppedInspection = job?.takeIf { it.isInspection && !active && it.phase != JobPhase.SUCCEEDED }
    val stopped = job?.takeIf { !it.isInspection && !active && it.phase != JobPhase.SUCCEEDED }
    val retryJob = stopped?.takeIf { jobUsesInput && it.phase != JobPhase.CANCELLED }
    val engine = state.engine(preferences.defaultJarEngine, retryJob?.engine)
    val deobfuscationEnabled = state.deobfuscationOverride ?: preferences.defaultDeobfuscation
    val start = { viewModel.startDecompilation(preferencesViewModel, engine, deobfuscationEnabled) }
    val cfrRetry = retryJob?.phase == JobPhase.OUT_OF_MEMORY && retryJob.engine == JobEngine.VINEFLOWER &&
        engine == JobEngine.VINEFLOWER
    val openFile = {
        try {
            picker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            viewModel.pickerUnavailable()
        }
    }
    val openApps = { chooseInstalledApp = true }
    fun openMapping(inputId: UUID) {
        mappingPickerInputId = inputId.toString()
        try {
            mappingPicker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            mappingPickerInputId = null
            viewModel.mappingPickerUnavailable()
        } catch (_: SecurityException) {
            mappingPickerInputId = null
            viewModel.mappingPickerUnavailable()
        }
    }

    if (chooseInstalledApp) {
        InstalledAppPicker(
            showSystemApps = preferences.showSystemApps,
            onShowSystemApps = preferencesViewModel::setShowSystemApps,
            onDismiss = { chooseInstalledApp = false },
        ) { app ->
            chooseInstalledApp = false
            viewModel.selectInstalledApp(app)
        }
    }
    if (chooseEngine && input != null && engine != null && engines.size > 1 && canStart) {
        EnginePicker(input.format, engines, engine, onSelect = viewModel::selectEngine, onClose = { chooseEngine = false })
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        WorkspaceBar(
            onSettings, onLegacyHistory, openFile, openApps, canImport && active,
            onNetworkObservation = { onNetworkObservation(null) },
            onHistory = onHistory.takeIf { active || retryJob != null },
            onReviewInput = completed?.let { result -> { reviewedResult = result.id.toString() } },
            modifier = Modifier.widthIn(max = workspaceWidth).fillMaxWidth(),
        )
        Column(
            Modifier.weight(1f).widthIn(max = workspaceWidth).fillMaxWidth()
                .verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (retryJob == null) 12.dp else 8.dp),
        ) {
            when {
                active -> {
                    val activeJob = job?.takeUnless { jobs.preparing }
                    val activeInput = input?.takeIf { jobs.preparing || jobUsesInput }
                    if (activeInspection) {
                        InspectionRunningPanel(activeJob, activeInput, jobs.preparing)
                    } else {
                        RunningPanel(activeJob, activeInput, engine, jobs.preparing)
                        JobSteps(activeJob, jobs.preparing)
                    }
                    if (preferences.showWorkerMemory && activeJob?.phase == JobPhase.RUNNING) {
                        jobs.workerMemory?.let { sample ->
                            val context = LocalContext.current
                            WorkerMemory(
                                Formatter.formatShortFileSize(context, sample.usedBytes),
                                Formatter.formatShortFileSize(context, sample.heapLimitBytes),
                            )
                        }
                    }
                }
                completed != null -> {
                    CompletedPanel(completed, input?.title() ?: completed.inputName)
                    CompletedResult(completed, input, { onViewSources(completed.id) }, { onExportResult(completed.id) })
                    WorkspacePanel {
                        SummaryRow(
                            AppGlyph.HISTORY, stringResource(R.string.workspace_view_history),
                            pluralStringResource(R.plurals.workspace_saved_results, jobs.snapshot.artifacts.size, jobs.snapshot.artifacts.size),
                            onClick = onHistory, trailingIcon = AppGlyph.RIGHT,
                        )
                    }
                }
                else -> {
                    if (input == null) {
                        ChooseInputPanel(canImport, openFile, openApps)
                    } else {
                        ReadyPanel(
                            input, stopped != null && jobUsesInput, canImport,
                            onFile = openFile, onInstalledApp = openApps,
                        )
                    }
                    if (stopped != null) {
                        StoppedPanel(
                            stopped, showInputName = !jobUsesInput,
                            canChange = canImport && stopped.phase != JobPhase.CANCELLED,
                            onFile = openFile, onInstalledApp = openApps,
                            retryEnabled = canStart,
                            retryLabel = if (cfrRetry) R.string.workspace_use_cfr_retry else R.string.workspace_title,
                            onRetry = when {
                                cfrRetry -> ({
                                    viewModel.selectEngine(JobEngine.CFR)
                                    viewModel.startDecompilation(preferencesViewModel, JobEngine.CFR, deobfuscationEnabled)
                                })
                                retryJob != null -> start
                                else -> null
                            },
                        )
                    }
                }
            }
            if (input?.format == InputFormat.APK) {
                stoppedInspection?.takeIf { jobUsesInput }?.let {
                    WorkspaceNotice(stringResource(inspectionOutcome(it)), error = it.phase != JobPhase.CANCELLED)
                }
                InspectionActions(
                    enabled = canStart,
                    input = input,
                    inspection = finishedInspection,
                    onOpenReport = onViewInspection,
                    browse = { onBrowseHybrid(input.id) }.takeIf { !state.busy },
                    observe = openNetworkObservation.takeIf { observationPackage != null && !state.busy },
                    start = { expandedDex -> viewModel.startInspection(preferencesViewModel, expandedDex) },
                )
            }
            if (!active && completed == null) {
                WorkspacePanel {
                    EngineSummary(input, engine, engines.size > 1 && canStart) { chooseEngine = true }
                    if (input != null && engine != null) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        DeobfuscationSettings(deobfuscationEnabled, canStart, viewModel::setDeobfuscation)
                        if (engine == JobEngine.JADX) {
                            MappingFileControls(state.mapping?.displayName, canStart, onRemove = viewModel::removeMapping) {
                                openMapping(input.id)
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (finishedInspection != null && lastArtifact?.id == finishedInspection.id) {
                        SummaryRow(
                            AppGlyph.FOLDER, stringResource(R.string.workspace_view_history),
                            trailingIcon = AppGlyph.RIGHT, onClick = onHistory, minHeight = 52,
                        )
                    } else {
                        RecentSummary(lastArtifact, onViewSources, onViewInspection, onHistory, showHistoryLink = retryJob == null)
                    }
                }
                if (stopped != null && stopped.phase != JobPhase.CANCELLED) JobRecoveryTips()
            }
            state.message?.let { message ->
                val label = if (message == R.string.input_too_large) {
                    val limit = Formatter.formatShortFileSize(LocalContext.current, STAGED_INPUT_LIMIT_BYTES)
                    stringResource(message, limit)
                } else {
                    stringResource(message)
                }
                WorkspaceNotice(label, error = !state.busy)
            }
            if (preferenceFailed) WorkspaceNotice(stringResource(R.string.preferences_save_failed))
            if (jobs.loaded && !jobs.available) WorkspaceNotice(stringResource(R.string.job_state_unavailable))
            jobs.actionMessage?.takeIf { it == R.string.job_action_failed || it == R.string.job_low_storage }?.let {
                WorkspaceNotice(stringResource(it))
            }
        }
        Column(
            Modifier.widthIn(max = workspaceWidth).fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                active -> {
                    if (!jobs.preparing && job?.phase != JobPhase.CANCELLING) {
                        JobNotificationAction()
                        WorkspaceOutlinedButton(stringResource(R.string.workspace_job_cancel), null, viewModel::cancelJob, enabled = !jobs.busy)
                    }
                }
                completed != null -> {
                    var chooseInput by rememberSaveable { mutableStateOf(false) }
                    Box {
                        WorkspaceOutlinedButton(
                            stringResource(R.string.workspace_another_input), AppGlyph.FILE, { chooseInput = true }, enabled = canImport,
                        )
                        InputChoices(chooseInput, { chooseInput = false }, openFile, openApps)
                    }
                }
                input != null && retryJob == null -> {
                    Button(
                        onClick = start,
                        enabled = engine != null && canStart,
                        modifier = Modifier.defaultMinSize(minHeight = 56.dp),
                        shape = workspaceCardShape,
                    ) {
                        AppIcon(AppGlyph.PLAY, Modifier.size(22.dp))
                        Spacer(Modifier.size(12.dp))
                        Text(
                            stringResource(if (input.format == InputFormat.APK) R.string.inspection_decompile_to_java else R.string.workspace_title),
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceBar(
    onSettings: () -> Unit,
    onLegacyHistory: () -> Unit,
    onFile: () -> Unit,
    onInstalledApp: () -> Unit,
    canChooseWhileRunning: Boolean,
    onNetworkObservation: () -> Unit,
    onHistory: (() -> Unit)?,
    onReviewInput: (() -> Unit)?,
    modifier: Modifier,
) {
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier.defaultMinSize(minHeight = 64.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BrandMark(Modifier.size(32.dp))
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        Box {
            IconButton(onClick = { menuOpen = true }) {
                AppIcon(AppGlyph.MORE, Modifier.size(24.dp), contentDescription = stringResource(R.string.workspace_options))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (canChooseWhileRunning) {
                    InputChoiceItems({ menuOpen = false }, onFile, onInstalledApp)
                    HorizontalDivider()
                }
                if (onHistory != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.workspace_view_history)) },
                        leadingIcon = { AppIcon(AppGlyph.HISTORY) },
                        onClick = { menuOpen = false; onHistory() },
                    )
                }
                if (onReviewInput != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.workspace_review_input)) },
                        leadingIcon = { AppIcon(AppGlyph.FILE) },
                        onClick = { menuOpen = false; onReviewInput() },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.observation_title)) },
                    leadingIcon = { AppIcon(AppGlyph.NETWORK) },
                    onClick = { menuOpen = false; onNetworkObservation() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.workspace_settings)) },
                    leadingIcon = { AppIcon(AppGlyph.SETTINGS) },
                    onClick = { menuOpen = false; onSettings() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.legacy_history)) },
                    leadingIcon = { AppIcon(AppGlyph.HISTORY) },
                    onClick = { menuOpen = false; onLegacyHistory() },
                )
            }
        }
    }
}

@Composable
private fun ChooseInputPanel(enabled: Boolean, onFile: () -> Unit, onInstalledApp: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), workspacePanelShape, colors.surfaceContainer) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.workspace_choose_title), style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    stringResource(R.string.workspace_supported_formats),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                )
            }
            Button(onClick = onInstalledApp, enabled = enabled, modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp)) {
                AppIcon(AppGlyph.APPS, Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.installed_choose))
            }
            WorkspaceOutlinedButton(stringResource(R.string.input_choose), AppGlyph.FILE, onFile, enabled = enabled, minHeight = 52)
        }
    }
}

@Composable
private fun ReadyPanel(
    input: StagedInput,
    stopped: Boolean,
    canImport: Boolean,
    onFile: () -> Unit,
    onInstalledApp: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val size = Formatter.formatShortFileSize(LocalContext.current, input.sizeBytes)
    val format = inputDetails(input.format, input.apkCount)
    var changeInput by rememberSaveable { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth(), workspacePanelShape, colors.surfaceContainer) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                stringResource(if (stopped || input.format == InputFormat.APK || input.format == InputFormat.ODEX) R.string.workspace_selected else R.string.workspace_ready),
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp), color = colors.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                InputTile(input.title(), input.isInstalled, input.packageName ?: input.displayName)
                Column(Modifier.weight(1f)) {
                    Text(input.title(), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val subtitle = input.packageName ?: stringResource(
                        if (input.isInstalled) R.string.workspace_installed_input else R.string.workspace_file_input,
                    )
                    Text(
                        subtitle, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace.takeIf { input.packageName != null }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    OutlinedButton(enabled = canImport, onClick = { changeInput = true }) {
                        Text(stringResource(R.string.workspace_change_input))
                    }
                    InputChoices(changeInput, { changeInput = false }, onFile, onInstalledApp)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InputField(stringResource(R.string.workspace_size), size, Modifier.weight(1f))
                InputField(stringResource(R.string.workspace_format), format, Modifier.weight(1f))
            }
            if (input.isInstalled) ApkPartChips(input)
        }
    }
}

@Composable
private fun InputField(label: String, value: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.background(colors.background, workspaceTileShape).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp))
    }
}

@Composable
private fun ApkPartChips(input: StagedInput) {
    val colors = MaterialTheme.colorScheme
    val parts = input.apkPartNames.ifEmpty { listOf("base.apk") }
    val visible = parts.take(7)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        visible.forEachIndexed { index, part ->
            val first = index == 0
            val shape = RoundedCornerShape(8.dp)
            Row(
                Modifier.widthIn(max = 235.dp).defaultMinSize(minHeight = 32.dp)
                    .then(if (first) Modifier.background(colors.secondaryContainer, shape) else Modifier.border(1.dp, colors.outline, shape))
                    .padding(horizontal = if (first) 8.dp else 12.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val content = if (first) colors.onSecondaryContainer else colors.onSurfaceVariant
                if (first) AppIcon(AppGlyph.CHECK, Modifier.size(16.dp), tint = content)
                Text(part, style = MaterialTheme.typography.labelMedium, color = content, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (input.apkCount > visible.size) {
            val count = input.apkCount - visible.size
            Box(
                Modifier.defaultMinSize(minHeight = 32.dp).border(1.dp, colors.outline, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    pluralStringResource(R.plurals.workspace_more_splits, count, count),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun InputChoices(
    expanded: Boolean,
    onClose: () -> Unit,
    onFile: () -> Unit,
    onInstalledApp: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onClose) {
        InputChoiceItems(onClose, onFile, onInstalledApp)
    }
}

@Composable
private fun InputChoiceItems(onClose: () -> Unit, onFile: () -> Unit, onInstalledApp: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.installed_choose)) },
        leadingIcon = { AppIcon(AppGlyph.APPS) },
        onClick = { onClose(); onInstalledApp() },
    )
    DropdownMenuItem(
        text = { Text(stringResource(R.string.input_choose)) },
        leadingIcon = { AppIcon(AppGlyph.FILE) },
        onClick = { onClose(); onFile() },
    )
}

@Composable
private fun EngineSummary(input: StagedInput?, engine: JobEngine?, canChange: Boolean, onChoose: () -> Unit) {
    val details = when {
        input == null -> stringResource(R.string.workspace_engine_default)
        engine == null -> stringResource(R.string.job_odex_unsupported)
        input.format == InputFormat.DEX -> stringResource(R.string.workspace_engine_dex, stringResource(engine.label))
        else -> stringResource(R.string.workspace_engine_change, stringResource(engine.label))
    }
    SummaryRow(
        AppGlyph.BRACES, stringResource(R.string.engine_selection), details,
        onClick = if (canChange) onChoose else null, trailingIcon = AppGlyph.RIGHT.takeIf { canChange },
    )
}

@Composable
private fun DeobfuscationSettings(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 64.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.workspace_deobfuscate), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.workspace_deobfuscate_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun MappingFileControls(name: String?, enabled: Boolean, onRemove: () -> Unit, onPick: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        Text(stringResource(R.string.workspace_mapping), style = MaterialTheme.typography.bodyLarge)
        Text(
            name ?: stringResource(R.string.workspace_mapping_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onPick, enabled = enabled) {
                Text(stringResource(if (name == null) R.string.workspace_mapping_attach else R.string.workspace_mapping_replace))
            }
            if (name != null) {
                TextButton(onClick = onRemove, enabled = enabled) { Text(stringResource(R.string.workspace_mapping_remove)) }
            }
        }
    }
}

@Composable
private fun RecentSummary(
    recent: PublishedArtifact?,
    onViewSources: (UUID) -> Unit,
    onViewInspection: (UUID) -> Unit,
    onHistory: () -> Unit,
    showHistoryLink: Boolean,
) {
    val summary = when (recent) {
        null -> stringResource(R.string.workspace_no_results)
        is DecompileResult -> {
            val count = pluralStringResource(R.plurals.job_source_count, recent.fileCount, recent.fileCount)
            stringResource(R.string.workspace_job_input, recent.inputName, count)
        }
        is InspectionResult -> {
            val count = pluralStringResource(R.plurals.inspection_history_review_count, recent.reviewCount, recent.reviewCount)
            stringResource(R.string.workspace_job_input, recent.inputName, count)
        }
    }
    val label = when (recent) {
        null -> R.string.workspace_view_history
        is DecompileResult -> R.string.workspace_open_result
        is InspectionResult -> null
    }
    val open = when (recent) {
        null -> onHistory
        is DecompileResult -> ({ onViewSources(recent.id) })
        is InspectionResult -> ({ onViewInspection(recent.id) })
    }
    SummaryRow(
        AppGlyph.CLOCK, stringResource(if (recent is InspectionResult) R.string.inspection_open_report else R.string.workspace_recent_result), summary,
        trailingLabel = label?.let { stringResource(it) },
        trailingIcon = AppGlyph.RIGHT.takeIf { recent is InspectionResult },
        onClick = open, minHeight = 72,
    )
    if (recent != null && showHistoryLink) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SummaryRow(
            AppGlyph.FOLDER, stringResource(R.string.workspace_view_history), onClick = onHistory,
            trailingIcon = AppGlyph.RIGHT, minHeight = 52,
        )
    }
}

@Composable
private fun SummaryRow(
    icon: AppGlyph,
    title: String,
    summary: String? = null,
    trailingIcon: AppGlyph? = null,
    trailingLabel: String? = null,
    onClick: (() -> Unit)? = null,
    minHeight: Int = 64,
) {
    val colors = MaterialTheme.colorScheme
    val content: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = minHeight.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(icon, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                summary?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            trailingLabel?.let {
                Text(it, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            }
            trailingIcon?.let { AppIcon(it, Modifier.size(24.dp), tint = colors.onSurfaceVariant) }
        }
    }
    if (onClick == null) content() else Surface(onClick = onClick, color = Color.Transparent, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EnginePicker(
    format: InputFormat,
    engines: List<JobEngine>,
    selected: JobEngine,
    onSelect: (JobEngine) -> Unit,
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        containerColor = colors.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 20.dp).selectableGroup(),
        ) {
            Text(
                stringResource(R.string.workspace_engine_picker), style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal),
                modifier = Modifier.padding(bottom = 8.dp).semantics { heading() },
            )
            Text(
                stringResource(
                    if (format == InputFormat.JAR) R.string.workspace_engine_picker_jar_detail else R.string.workspace_engine_picker_apk_detail,
                ), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 8.dp),
            )
            for (engine in engines) {
                val hint = when (engine) {
                    JobEngine.CFR -> R.string.workspace_engine_cfr_hint
                    JobEngine.JADX -> R.string.workspace_engine_jadx_hint
                    JobEngine.VINEFLOWER -> R.string.workspace_engine_vineflower_hint
                }
                val isSelected = engine == selected
                Row(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = 64.dp)
                        .selectable(isSelected, role = Role.RadioButton, onClick = { onSelect(engine) }).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    RadioButton(selected = isSelected, onClick = null)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(engine.label), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                }
            }
            Button(onClick = onClose, modifier = Modifier.fillMaxWidth().padding(top = 16.dp).defaultMinSize(minHeight = 52.dp)) {
                Text(stringResource(R.string.workspace_done))
            }
        }
    }
}

@Composable
private fun InspectionActions(
    enabled: Boolean,
    input: StagedInput,
    inspection: InspectionResult?,
    onOpenReport: (UUID) -> Unit,
    browse: (() -> Unit)?,
    observe: (() -> Unit)?,
    start: (Boolean) -> Unit,
) {
    WorkspacePanel {
        Text(
            stringResource(R.string.inspection_apk_tools),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (inspection != null) {
            val reviewCount = pluralStringResource(
                R.plurals.inspection_history_review_count, inspection.reviewCount, inspection.reviewCount,
            )
            SummaryRow(
                AppGlyph.CHECK, stringResource(R.string.inspection_open_report), reviewCount,
                trailingIcon = AppGlyph.RIGHT, onClick = { onOpenReport(inspection.id) },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        SummaryRow(
            AppGlyph.SHIELD, stringResource(R.string.inspection_action), stringResource(R.string.inspection_action_detail),
            trailingIcon = AppGlyph.RIGHT.takeIf { enabled }, onClick = { start(false) }.takeIf { enabled },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        val hint = input.hybridHint()?.let { stringResource(R.string.hybrid_framework_hint, stringResource(it.label)) }
        SummaryRow(
            AppGlyph.CODE, stringResource(R.string.hybrid_browse), hint ?: stringResource(R.string.hybrid_browse_detail),
            trailingIcon = AppGlyph.RIGHT.takeIf { browse != null }, onClick = browse,
        )
        if (observe != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SummaryRow(
                AppGlyph.NETWORK, stringResource(R.string.observation_title), stringResource(R.string.observation_workspace_detail),
                trailingIcon = AppGlyph.RIGHT, onClick = observe,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SummaryRow(
            AppGlyph.CHIP, stringResource(R.string.inspection_bytecode_action), stringResource(R.string.inspection_bytecode_detail),
            trailingIcon = AppGlyph.RIGHT.takeIf { enabled }, onClick = { start(true) }.takeIf { enabled },
        )
    }
}

@Composable
private fun InspectionRunningPanel(job: DecompileJob?, input: StagedInput?, preparing: Boolean) {
    val total = job?.totalClasses ?: job?.apkCount ?: input?.apkCount ?: 1
    val done = job?.processedClasses ?: 0
    val stage = when {
        preparing -> R.string.job_preparing
        job?.phase == JobPhase.CANCELLING -> R.string.workspace_job_cancelling
        job?.phase == JobPhase.QUEUED || job?.stage == JobStage.STARTING -> R.string.inspection_starting
        job?.stage == JobStage.SAVING -> R.string.inspection_publishing
        else -> R.string.inspection_running
    }
    val name = job?.inputName ?: input?.displayName?.let(::redactInspectionText)
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), workspacePanelShape, colors.primaryContainer, colors.onPrimaryContainer) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (name != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    InputTile(name, input?.isInstalled == true, input?.packageName ?: name)
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.titleMedium)
                        Text(pluralStringResource(R.plurals.inspection_running_parts, total, total), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text(
                if (stage == R.string.inspection_running && done < total) {
                    pluralStringResource(R.plurals.inspection_running_progress, total, done, total)
                } else stringResource(stage),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
            )
            if (stage == R.string.inspection_running && done in 1 until total) {
                LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(
                stringResource(if (job?.expandedDex == true) R.string.inspection_bytecode_running else R.string.inspection_no_java),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    if (stage == R.string.inspection_running || stage == R.string.inspection_publishing) {
        WorkspacePanel {
            SummaryRow(
                if (stage == R.string.inspection_publishing) AppGlyph.CHECK else AppGlyph.FILE,
                stringResource(R.string.inspection_scan_step),
            )
            SummaryRow(
                AppGlyph.EXPORT, stringResource(R.string.inspection_publishing),
            )
        }
    }
}

private fun inspectionOutcome(job: DecompileJob): Int = when (job.phase) {
    JobPhase.CANCELLED -> R.string.inspection_cancelled
    JobPhase.INTERRUPTED -> R.string.inspection_interrupted
    JobPhase.OUT_OF_MEMORY -> R.string.inspection_memory
    JobPhase.START_FAILED -> R.string.inspection_start_failed
    else -> when (job.failure) {
        JobFailure.SCAN_LIMIT -> R.string.inspection_limit
        JobFailure.LOW_STORAGE -> R.string.workspace_job_storage_error
        else -> R.string.inspection_failed
    }
}

@Composable
private fun RunningPanel(job: DecompileJob?, input: StagedInput?, engine: JobEngine?, preparing: Boolean) {
    val colors = MaterialTheme.colorScheme
    val container = if (colors.background.luminance() < 0.5f) Color(0xFF2A2E32) else Color(0xFF1D2226)
    val secondary = Color(0xFFC6C8CA)
    val rawName = job?.inputName ?: input?.displayName
    val isInstalled = input?.isInstalled == true || (job?.apkCount ?: 1) > 1
    val name = rawName?.let { if (isInstalled) it.removeSuffix(".apk") else it }
    val engineLabel = (job?.engine ?: engine)?.let { stringResource(it.label) }
    val format = (job?.inputFormat ?: input?.format)?.let { inputDetails(it, job?.apkCount ?: input?.apkCount ?: 1) }
    val classProgress = job?.classProgress()
    val title = when {
        preparing -> R.string.job_preparing
        job?.phase == JobPhase.CANCELLING -> R.string.workspace_job_cancelling
        job?.phase == JobPhase.QUEUED || job?.stage == JobStage.STARTING -> R.string.workspace_job_starting
        job?.stage == JobStage.SAVING -> R.string.workspace_job_saving
        else -> R.string.workspace_job_running
    }
    val percent = classProgress?.let { NumberFormat.getPercentInstance().format(it) }
    val hasClassStats = classProgress != null && title == R.string.workspace_job_running
    Surface(Modifier.fillMaxWidth(), workspacePanelShape, container, Color(0xFFF2F3F1)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (name != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    InputTile(name, isInstalled, input?.packageName ?: rawName.orEmpty())
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (format != null && engineLabel != null) {
                            Text(stringResource(R.string.workspace_job_input, format, engineLabel), style = MaterialTheme.typography.bodySmall, color = secondary)
                        }
                    }
                }
            }
            Text(
                if (hasClassStats) stringResource(R.string.workspace_running_percent, stringResource(title), percent.orEmpty()) else stringResource(title),
                style = MaterialTheme.typography.headlineLarge.copy(fontSize = 34.sp, lineHeight = 40.sp),
                modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
            )
            val track = Color(0xFF3A3F44)
            val progressModifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape)
            if (classProgress == null) {
                LinearProgressIndicator(modifier = progressModifier, color = ShowJavaAccent, trackColor = track, strokeCap = StrokeCap.Round, gapSize = 0.dp)
            } else {
                LinearProgressIndicator(progress = { classProgress }, modifier = progressModifier, color = ShowJavaAccent, trackColor = track, strokeCap = StrokeCap.Round, gapSize = 0.dp, drawStopIndicator = {})
            }
            if (hasClassStats) {
                val formatNumber = NumberFormat.getIntegerInstance()
                val processed = formatNumber.format(job.processedClasses ?: 0)
                val total = formatNumber.format(job.totalClasses ?: 0)
                val remaining = job.estimatedSecondsRemaining
                Text(
                    if (remaining == null) {
                        stringResource(R.string.workspace_class_progress, processed, total)
                    } else {
                        stringResource(R.string.workspace_class_progress_estimate, processed, total, durationDescription(remaining))
                    },
                    style = MaterialTheme.typography.bodyMedium, color = secondary,
                )
            } else if (job?.phase == JobPhase.RUNNING) {
                Text(stringResource(R.string.workspace_job_background), style = MaterialTheme.typography.bodyMedium, color = secondary)
            }
        }
    }
}

@Composable
private fun JobSteps(job: DecompileJob?, preparing: Boolean) {
    val colors = MaterialTheme.colorScheme
    val current = when {
        preparing -> 0
        job?.phase == JobPhase.QUEUED || job?.stage == JobStage.STARTING -> 1
        job?.stage == JobStage.SAVING -> 3
        else -> 2
    }
    val steps = listOf(
        R.string.workspace_step_prepare, R.string.workspace_step_start,
        R.string.workspace_job_step_decompiling, R.string.workspace_job_step_saving,
    )
    WorkspacePanel {
        steps.forEachIndexed { index, label ->
            if (index > 0) HorizontalDivider(color = colors.outlineVariant)
            val status = stringResource(
                when {
                    index < current -> R.string.workspace_step_complete
                    index == current -> R.string.workspace_step_in_progress
                    else -> R.string.workspace_step_pending
                },
            )
            Row(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp).padding(horizontal = 16.dp, vertical = 6.dp)
                    .semantics(mergeDescendants = true) { stateDescription = status },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                    when {
                        index < current -> Box(Modifier.fillMaxSize().background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
                            AppIcon(AppGlyph.CHECK, Modifier.size(14.dp), tint = colors.onPrimary)
                        }
                        index == current -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = ShowJavaAccent)
                        else -> Spacer(Modifier.size(20.dp).border(2.dp, colors.outline, CircleShape))
                    }
                }
                Text(
                    stringResource(label), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                    color = if (index == current) colors.onSurface else colors.onSurfaceVariant,
                    fontWeight = if (index == current) FontWeight.Medium else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun WorkerMemory(used: String, limit: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(stringResource(R.string.workspace_worker_memory), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Text(
            stringResource(R.string.workspace_worker_memory_value, used, limit),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun StoppedPanel(
    job: DecompileJob,
    showInputName: Boolean,
    canChange: Boolean,
    onFile: () -> Unit,
    onInstalledApp: () -> Unit,
    retryEnabled: Boolean,
    retryLabel: Int,
    onRetry: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val cancelled = job.phase == JobPhase.CANCELLED
    val (title, detail) = when (job.phase) {
        JobPhase.OUT_OF_MEMORY -> if (job.engine == JobEngine.VINEFLOWER) {
            stringResource(R.string.workspace_vineflower_memory) to stringResource(R.string.workspace_job_try_cfr)
        } else {
            stringResource(R.string.workspace_job_memory_error) to stringResource(R.string.workspace_job_memory_detail)
        }
        JobPhase.CANCELLED -> stringResource(R.string.workspace_job_cancelled) to null
        JobPhase.INTERRUPTED -> stringResource(R.string.workspace_job_interrupted) to stringResource(R.string.workspace_job_retry)
        JobPhase.START_FAILED -> stringResource(R.string.workspace_job_failed) to stringResource(R.string.job_start_failed, job.inputName)
        else -> jobFailureText(job)
    }
    val stage = job.stage?.let {
        when (it) {
            JobStage.STARTING -> R.string.workspace_job_step_starting
            JobStage.DECOMPILING, JobStage.INSPECTING -> R.string.workspace_job_step_decompiling
            JobStage.SAVING -> R.string.workspace_job_step_saving
        }
    }
    Surface(
        Modifier.fillMaxWidth(), workspacePanelShape,
        if (cancelled) colors.surfaceContainerLow else colors.errorContainer,
        if (cancelled) colors.onSurface else colors.onErrorContainer,
    ) {
        Column(
            Modifier.padding(18.dp).semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppIcon(if (cancelled) AppGlyph.INFO else AppGlyph.WARNING, Modifier.size(24.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp))
                    if (showInputName) Text(job.inputName, style = MaterialTheme.typography.labelLarge)
                    if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium)
                    if (!cancelled && stage != null && job.phase != JobPhase.START_FAILED) {
                        val step = stringResource(R.string.workspace_job_last_step, stringResource(stage))
                        val progress = job.classProgress()?.let { NumberFormat.getPercentInstance().format(it) }
                        val lastStep = if (progress == null) step else stringResource(R.string.workspace_job_input, step, progress)
                        Text(lastStep, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
            if (canChange || onRetry != null) {
                FlowRow(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (canChange) {
                        var chooseInput by rememberSaveable { mutableStateOf(false) }
                        Box {
                            TextButton(
                                onClick = { chooseInput = true },
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.onErrorContainer),
                            ) {
                                Text(stringResource(R.string.workspace_change_failed_input))
                            }
                            InputChoices(chooseInput, { chooseInput = false }, onFile, onInstalledApp)
                        }
                    }
                    if (onRetry != null) {
                        Button(
                            onClick = onRetry, enabled = retryEnabled, colors = ButtonDefaults.buttonColors(
                                containerColor = colors.onErrorContainer, contentColor = colors.errorContainer,
                            ),
                        ) {
                            Text(stringResource(retryLabel))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun jobFailureText(job: DecompileJob): Pair<String, String> = when (job.failure) {
    JobFailure.LOW_STORAGE -> stringResource(R.string.workspace_job_storage_error) to stringResource(R.string.workspace_job_storage_detail)
    JobFailure.INPUT_UNREADABLE -> stringResource(R.string.workspace_job_input_error) to stringResource(R.string.workspace_job_input_detail)
    JobFailure.MAPPING -> stringResource(R.string.workspace_job_mapping_error) to stringResource(R.string.workspace_job_mapping_detail)
    JobFailure.OUTPUT -> stringResource(R.string.workspace_job_output_error) to stringResource(R.string.workspace_job_output_detail)
    JobFailure.ENGINE -> {
        val advice = when (job.inputFormat) {
            InputFormat.APK, InputFormat.JAR -> R.string.workspace_job_engine_choice_detail
            else -> R.string.workspace_job_engine_detail
        }
        stringResource(R.string.workspace_job_failed) to stringResource(advice)
    }
    JobFailure.INSPECTION, JobFailure.SCAN_LIMIT -> stringResource(inspectionOutcome(job)) to ""
    null -> stringResource(R.string.workspace_job_failed) to stringResource(R.string.job_failed, job.inputName, stringResource(checkNotNull(job.engine).label))
}

@Composable
private fun JobRecoveryTips() {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), workspaceCardShape, colors.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.workspace_recovery_tips), style = MaterialTheme.typography.labelLarge)
            val tips = listOf(
                R.string.workspace_tip_storage, R.string.workspace_tip_app_changed, R.string.workspace_tip_interrupted,
            )
            tips.forEach { tip ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("•", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(tip), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun CompletedPanel(result: DecompileResult, title: String) {
    val colors = MaterialTheme.colorScheme
    val count = pluralStringResource(R.plurals.job_source_count, result.fileCount, result.fileCount)
    val summary = listOfNotNull(title, count, result.elapsedMillis?.let { durationDescription(it / 1_000) }).joinToString(" · ")
    Surface(Modifier.fillMaxWidth(), workspacePanelShape, colors.surfaceContainer) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(40.dp).background(ShowJavaAccent, CircleShape), contentAlignment = Alignment.Center) {
                AppIcon(AppGlyph.CHECK, Modifier.size(22.dp), tint = Color(0xFF1D2226))
            }
            Column {
                Text(
                    stringResource(R.string.workspace_decompiled),
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, fontWeight = FontWeight.Normal),
                    modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                )
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun durationDescription(seconds: Long): String {
    val minutes = seconds / 60
    return when {
        minutes >= 60 -> stringResource(R.string.workspace_duration_hours, minutes / 60, minutes % 60)
        minutes > 0 -> stringResource(R.string.workspace_duration_minutes, minutes, seconds % 60)
        else -> stringResource(R.string.workspace_duration_seconds, seconds)
    }
}

@Composable
private fun CompletedResult(result: DecompileResult, input: StagedInput?, onOpen: () -> Unit, onExport: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val title = input?.title() ?: result.inputName
    val stat = listOfNotNull(
        result.engine?.let { stringResource(it.label) },
        result.sourceBytes?.let { Formatter.formatShortFileSize(context, it) },
        result.completedAt?.let { DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH) },
    ).joinToString(" · ")
    WorkspacePanel(shape = workspacePanelShape) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(R.string.workspace_recent_result), style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp), color = colors.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                InputTile(title, input?.isInstalled == true, input?.packageName ?: result.inputName)
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (stat.isNotEmpty()) Text(stat, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }
            BoxWithConstraints {
                val compact = maxWidth < 300.dp
                val open: @Composable (Modifier) -> Unit = { modifier ->
                    Button(onClick = onOpen, modifier = modifier.defaultMinSize(minHeight = 48.dp)) {
                        AppIcon(AppGlyph.FOLDER, Modifier.size(18.dp))
                        Spacer(Modifier.size(8.dp))
                        Text(stringResource(R.string.workspace_open_files), textAlign = TextAlign.Center)
                    }
                }
                val export: @Composable (Modifier) -> Unit = { modifier ->
                    WorkspaceOutlinedButton(stringResource(R.string.reader_export_zip), AppGlyph.EXPORT, onExport, modifier = modifier)
                }
                if (compact) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        open(Modifier.fillMaxWidth())
                        export(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        open(Modifier.weight(1f))
                        export(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun InputTile(title: String, installed: Boolean, key: String) {
    if (installed) {
        AppInitialTile(title, key)
    } else {
        val colors = MaterialTheme.colorScheme
        Box(
            Modifier.size(40.dp).background(colors.secondaryContainer, workspaceTileShape),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(AppGlyph.FILE, Modifier.size(22.dp), tint = colors.onSecondaryContainer)
        }
    }
}

private val StagedInput.isInstalled: Boolean get() = packageName != null || apkCount > 1

private fun StagedInput.title(): String = if (isInstalled) displayName.removeSuffix(".apk") else displayName

private fun DecompileJob.classProgress(): Float? {
    val processed = processedClasses ?: return null
    val total = totalClasses?.takeIf { it > 0 } ?: return null
    return processed.toFloat().div(total).coerceIn(0f, 1f)
}

@Composable
private fun inputDetails(format: InputFormat, apkCount: Int): String =
    if (apkCount > 1) pluralStringResource(R.plurals.workspace_input_apk_parts, apkCount, apkCount) else format.name

@Composable
private fun WorkspaceOutlinedButton(
    label: String,
    icon: AppGlyph?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    minHeight: Int = 48,
) {
    OutlinedButton(onClick = onClick, modifier = modifier.fillMaxWidth().defaultMinSize(minHeight = minHeight.dp), enabled = enabled,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
        if (icon != null) {
            AppIcon(icon, Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
        }
        Text(label, textAlign = TextAlign.Center)
    }
}

@Composable
private fun WorkspacePanel(
    shape: RoundedCornerShape = workspaceCardShape,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape, colors.surface, border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column { content() }
    }
}

@Composable
private fun WorkspaceNotice(message: String, error: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Text(
        message,
        style = MaterialTheme.typography.bodyMedium,
        color = if (error) colors.error else colors.onSurfaceVariant,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
