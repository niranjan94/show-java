package com.njlabs.showjava

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.OperationCanceledException
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.njlabs.showjava.hybrid.HybridBrowserViewModel
import com.njlabs.showjava.hybrid.HybridExportRecovery
import com.njlabs.showjava.hybrid.HybridScreen
import com.njlabs.showjava.hybrid.hermes.HermesWorkerClient
import com.njlabs.showjava.inspection.InspectionComparisonCandidate
import com.njlabs.showjava.inspection.InspectionEvidence
import com.njlabs.showjava.inspection.InspectionOrigin
import com.njlabs.showjava.inspection.InspectionReport
import com.njlabs.showjava.inspection.ui.InspectionReportScreen
import com.njlabs.showjava.jobs.DecompileJobStore
import com.njlabs.showjava.jobs.DecompileResult
import com.njlabs.showjava.jobs.DecompileService
import com.njlabs.showjava.jobs.DeleteResultOutcome
import com.njlabs.showjava.jobs.JobEngine
import com.njlabs.showjava.jobs.JobPhase
import com.njlabs.showjava.jobs.JobSnapshot
import com.njlabs.showjava.jobs.InspectionResult
import com.njlabs.showjava.jobs.OpenInspection
import com.njlabs.showjava.jobs.OpenResult
import com.njlabs.showjava.jobs.WorkerMemory
import com.njlabs.showjava.jobs.readWorkerMemory
import com.njlabs.showjava.observation.ObservationScreen
import com.njlabs.showjava.preferences.AppTheme
import com.njlabs.showjava.preferences.PreferencesViewModel
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.preferences.SettingsScreen
import com.njlabs.showjava.results.LegacyHistoryScreen
import com.njlabs.showjava.results.LegacyHistoryViewModel
import com.njlabs.showjava.results.PublishedSources
import com.njlabs.showjava.results.ResultHistoryScreen
import com.njlabs.showjava.results.ResultScreen
import com.njlabs.showjava.results.ResultMessage
import com.njlabs.showjava.storage.InputImportException
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.InstalledApp
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedInputStore
import com.njlabs.showjava.storage.StagedMapping
import com.njlabs.showjava.storage.decompilerDocumentUri
import com.njlabs.showjava.storage.inputDocument
import com.njlabs.showjava.storage.installedApkSet
import com.njlabs.showjava.storage.isInsufficientStorage
import com.njlabs.showjava.ui.ShowJavaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.UUID

class MainActivity : ComponentActivity() {
    private val inputViewModel by viewModels<InputViewModel>()
    private val historyViewModel by viewModels<LegacyHistoryViewModel>()
    private val preferencesViewModel by viewModels<PreferencesViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                inputViewModel.observeJobs { preferencesViewModel.preferences.value.showWorkerMemory }
            }
        }
        if (savedInstanceState == null) importDocument(intent)

        setContent {
            val preferences by preferencesViewModel.preferences.collectAsStateWithLifecycle()
            val dark = when (preferences.theme) {
                AppTheme.SYSTEM -> isSystemInDarkTheme()
                AppTheme.LIGHT -> false
                AppTheme.DARK -> true
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            ShowJavaTheme(dark) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    ShowJavaScreen(inputViewModel, preferencesViewModel) { historyViewModel }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        importDocument(intent)
    }

    private fun importDocument(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW && intent.action != Intent.ACTION_SEND) return
        val uri = intent.decompilerDocumentUri()
        val readGrant = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (uri == null || intent.flags and readGrant == 0 ||
            checkUriPermission(uri, Process.myPid(), Process.myUid(), readGrant) != PackageManager.PERMISSION_GRANTED
        ) {
            inputViewModel.documentUnavailable()
            return
        }
        inputViewModel.select(uri, intent.type)
    }
}

@Serializable
private data object Home : NavKey

@Serializable
private data object ModernHistory : NavKey

@Serializable
private data object LegacyHistory : NavKey

@Serializable
private data object Settings : NavKey

@Serializable
private data class NetworkObservation(val packageName: String? = null) : NavKey

@Serializable
private data object ViewerSettings : NavKey

@Serializable
private data class OpenedResult(val id: String, val startExport: Boolean = false, val source: String? = null) : NavKey

@Serializable
private data class OpenedInspection(val id: String) : NavKey

@Serializable
private data class OpenedHybrid(val snapshot: String) : NavKey

@Composable
private fun ShowJavaScreen(
    viewModel: InputViewModel,
    preferencesViewModel: PreferencesViewModel,
    historyViewModel: () -> LegacyHistoryViewModel,
) {
    val backStack = rememberNavBackStack(Home)
    val inputScroll = rememberScrollState()
    val historyScroll = rememberLazyListState()
    val preferences by preferencesViewModel.preferences.collectAsStateWithLifecycle()

    fun push(from: NavKey, destination: NavKey) {
        if (backStack.last() == from) backStack.add(destination)
    }

    fun pop(from: NavKey) {
        if (backStack.size > 1 && backStack.last() == from) backStack.removeLastOrNull()
    }

    val current = backStack.last()
    NavDisplay(
        backStack = backStack,
        onBack = { pop(current) },
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            entry<Home> {
                WorkspaceScreen(
                    viewModel, preferencesViewModel, inputScroll,
                    onViewSources = { push(Home, OpenedResult(it.toString())) },
                    onExportResult = { push(Home, OpenedResult(it.toString(), startExport = true)) },
                    onViewInspection = { push(Home, OpenedInspection(it.toString())) },
                    onBrowseHybrid = { push(Home, OpenedHybrid(it.toString())) },
                    onHistory = { push(Home, ModernHistory) },
                    onLegacyHistory = { push(Home, LegacyHistory) },
                    onSettings = { push(Home, Settings) },
                    onNetworkObservation = { push(Home, NetworkObservation(it)) },
                )
            }
            entry<NetworkObservation> { destination ->
                ObservationScreen(destination.packageName, onBack = { pop(destination) })
            }
            entry<ModernHistory> {
                val jobs by viewModel.jobs.collectAsStateWithLifecycle()
                val scroll = if (jobs.loaded) historyScroll else rememberLazyListState()
                ResultHistoryScreen(
                    jobs, scroll,
                    onOpen = { result ->
                        push(ModernHistory, if (result is InspectionResult) OpenedInspection(result.id.toString())
                        else OpenedResult(result.id.toString()))
                    },
                    onDelete = viewModel::deleteResult,
                    onBack = { pop(ModernHistory) },
                    onLegacyHistory = { push(ModernHistory, LegacyHistory) },
                )
            }
            entry<LegacyHistory> {
                LegacyHistoryScreen(
                    historyViewModel(),
                    onBack = { pop(LegacyHistory) },
                    readerPreferences = preferences.reader,
                    onWrapLinesChange = preferencesViewModel::setWrapLines,
                    onViewerSettings = { push(LegacyHistory, ViewerSettings) },
                )
            }
            entry<Settings> {
                val jobs by viewModel.jobs.collectAsStateWithLifecycle()
                SettingsScreen(
                    preferencesViewModel,
                    jobs = jobs,
                    onBack = { pop(Settings) },
                    onHistory = { push(Settings, ModernHistory) },
                    onLegacyHistory = { push(Settings, LegacyHistory) },
                )
            }
            entry<ViewerSettings> {
                SettingsScreen(
                    preferencesViewModel,
                    jobs = JobUiState(),
                    onBack = { pop(ViewerSettings) },
                    onHistory = {},
                    onLegacyHistory = {},
                    startInReader = true,
                )
            }
            entry<OpenedResult> { route ->
                val resultViewModel = viewModel { ResultViewModel(UUID.fromString(route.id), viewModel::acquireResult) }
                val result by resultViewModel.selection.collectAsStateWithLifecycle()
                OpenedResultScreen(
                    result, preferences.reader, preferencesViewModel::setWrapLines,
                    onBack = { pop(route) }, startExport = route.startExport,
                    initialSource = route.source,
                    onViewerSettings = { push(route, ViewerSettings) },
                )
            }
            entry<OpenedHybrid> { route ->
                val id = UUID.fromString(route.snapshot)
                val browser = viewModel { viewModel.hybridBrowser(id) }
                val input by viewModel.state.collectAsStateWithLifecycle()
                val jobs by viewModel.jobs.collectAsStateWithLifecycle()
                val workerBusy = jobs.preparing || jobs.snapshot.job?.phase?.isActive == true
                val canStart = input.input?.id == id && !input.busy && jobs.available && !jobs.busy && !workerBusy
                HybridScreen(
                    browser, preferences.reader, preferencesViewModel::setWrapLines,
                    onViewerSettings = { push(route, ViewerSettings) },
                    onBack = { pop(route) },
                    javaResultExists = jobs.snapshot.results.any { it.inputId == id },
                    onDecompile = if (canStart) {
                        {
                            viewModel.startDecompilation(preferencesViewModel, expectedInputId = id)
                            pop(route)
                        }
                    } else null,
                    workerBusy = workerBusy,
                )
            }
            entry<OpenedInspection> { route ->
                val id = UUID.fromString(route.id)
                val reportViewModel = viewModel { InspectionResultViewModel(id, viewModel::acquireInspection) }
                val selection by reportViewModel.selection.collectAsStateWithLifecycle()
                val jobs by viewModel.jobs.collectAsStateWithLifecycle()
                when (val current = selection) {
                    is InspectionSelection.Opened -> {
                        val packageName = current.report.packageName
                        val comparisons = jobs.snapshot.artifacts.filterIsInstance<InspectionResult>()
                            .filter { packageName != null && it.id != id && it.packageName == packageName }
                            .map {
                                val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                                    .format(Date(it.completedAt))
                                InspectionComparisonCandidate(it.id, listOfNotNull(it.inputName, it.version, date).joinToString(" · "))
                            }
                        val javaResults = jobs.snapshot.results.filter { it.inputId?.toString() == current.report.snapshotId }
                        var javaLinks by remember(current.report) { mutableStateOf(emptyMap<InspectionEvidence, JavaEvidenceLink>()) }
                        LaunchedEffect(current.report, javaResults) {
                            javaLinks = viewModel.loadJavaLinks(current.report, javaResults)
                        }
                        InspectionReportScreen(current.report, current.origin, { pop(route) }, comparisons, viewModel::loadInspection) { evidence ->
                            javaLinks[evidence]?.let { link ->
                                { push(route, OpenedResult(link.resultId.toString(), source = link.path)) }
                            }
                        }
                    }
                    InspectionSelection.Loading, InspectionSelection.Unavailable -> Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        TextButton(onClick = { pop(route) }) { Text(stringResource(R.string.result_back)) }
                        val loading = selection == InspectionSelection.Loading
                        ResultMessage(if (loading) R.string.inspection_loading_report else R.string.inspection_report_unavailable, loading = loading)
                    }
                }
            }
        },
    )
}

@Composable
private fun OpenedResultScreen(
    selection: ResultSelection,
    readerPreferences: ReaderPreferences,
    onWrapLinesChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    startExport: Boolean,
    onViewerSettings: () -> Unit,
    initialSource: String?,
) {
    when (selection) {
        is ResultSelection.Opened -> ResultScreen(
            selection.value, onBack, readerPreferences, onWrapLinesChange, startExport, onViewerSettings, initialSource,
        )
        ResultSelection.Loading, ResultSelection.Unavailable -> Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.result_back)) }
            val loading = selection == ResultSelection.Loading
            ResultMessage(if (loading) R.string.result_loading else R.string.result_unavailable, loading = loading)
        }
    }
}

internal data class InputUiState(
    val input: StagedInput? = null,
    val engineOverride: JobEngine? = null,
    val busy: Boolean = false,
    @StringRes val message: Int? = null,
    val deobfuscationOverride: Boolean? = null,
    val mapping: StagedMapping? = null,
) {
    fun engine(defaultJarEngine: JobEngine, retryEngine: JobEngine? = null): JobEngine? {
        val format = input?.format ?: return null
        return engineOverride?.takeIf { it.supports(format) }
            ?: retryEngine?.takeIf { it.supports(format) }
            ?: (if (format == InputFormat.JAR) defaultJarEngine else JobEngine.JADX).takeIf { it.supports(format) }
    }
}

internal data class JobUiState(
    val snapshot: JobSnapshot = JobSnapshot(),
    val loaded: Boolean = false,
    val available: Boolean = false,
    val busy: Boolean = false,
    val preparing: Boolean = false,
    val preparingInspection: Boolean = false,
    val workerMemory: WorkerMemory? = null,
    @StringRes val actionMessage: Int? = null,
)

private sealed interface ResultSelection {
    data object Loading : ResultSelection
    data object Unavailable : ResultSelection
    data class Opened(val value: DecompileResult) : ResultSelection
}

private class ResultViewModel(id: UUID, acquireResult: (UUID) -> OpenResult?) : ViewModel() {
    private val mutableSelection = MutableStateFlow<ResultSelection>(ResultSelection.Loading)
    val selection = mutableSelection.asStateFlow()

    init {
        viewModelScope.launch {
            var lease: OpenResult? = null
            try {
                withContext(Dispatchers.IO) { lease = acquireResult(id) }
                val result = lease?.result
                mutableSelection.value = if (result == null) ResultSelection.Unavailable else ResultSelection.Opened(result)
                if (result != null) awaitCancellation()
            } catch (_: IOException) {
                if (isActive) mutableSelection.value = ResultSelection.Unavailable
            } catch (_: SecurityException) {
                if (isActive) mutableSelection.value = ResultSelection.Unavailable
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { lease?.close() }
            }
        }
    }
}

private sealed interface InspectionSelection {
    data object Loading : InspectionSelection
    data object Unavailable : InspectionSelection
    data class Opened(val report: InspectionReport, val origin: InspectionOrigin?) : InspectionSelection
}

internal data class JavaEvidenceLink(val resultId: UUID, val path: String)

private val dexClassPath = Regex("""[\p{L}\p{N}_$]+(/[\p{L}\p{N}_$]+)*""")
private val dexEntryPath = Regex("""classes(?:\d+)?\.dex""")

private class InspectionResultViewModel(id: UUID, acquire: (UUID) -> OpenInspection?) : ViewModel() {
    private val mutableSelection = MutableStateFlow<InspectionSelection>(InspectionSelection.Loading)
    val selection = mutableSelection.asStateFlow()

    init {
        viewModelScope.launch {
            var lease: OpenInspection? = null
            try {
                withContext(Dispatchers.IO) { lease = acquire(id) }
                mutableSelection.value = lease?.let { InspectionSelection.Opened(it.report, it.origin) }
                    ?: InspectionSelection.Unavailable
                if (lease != null) awaitCancellation()
            } catch (_: IOException) {
                if (isActive) mutableSelection.value = InspectionSelection.Unavailable
            } catch (_: SecurityException) {
                if (isActive) mutableSelection.value = InspectionSelection.Unavailable
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { lease?.close() }
            }
        }
    }
}

internal class InputViewModel(application: Application) : AndroidViewModel(application) {
    private val store = StagedInputStore({ application.noBackupFilesDir.resolve("staged-input") })
    private val hybridExportRecovery = HybridExportRecovery(application.noBackupFilesDir, application.contentResolver)
    private val hermesWorker = HermesWorkerClient(application)
    private val jobDirectory by lazy { application.noBackupFilesDir.resolve(DecompileService.JOBS_DIRECTORY) }
    private val jobStore by lazy { DecompileJobStore(jobDirectory) }
    private val jobReads = Mutex()
    private val mutableState = MutableStateFlow(InputUiState())
    private val mutableJobs = MutableStateFlow(JobUiState())
    val state = mutableState.asStateFlow()
    val jobs = mutableJobs.asStateFlow()
    private val restoreJob = viewModelScope.launch {
        updateInput(R.string.input_loading) { store.load() }
    }
    private var copyJob: Job? = null
    private var mappingJob: Job? = null
    private var pendingImport: (suspend () -> StagedInput)? = null

    init {
        viewModelScope.launch(Dispatchers.IO) { hermesWorker.sweepScratch() }
        viewModelScope.launch {
            if (!hybridExportRecovery.recover()) {
                restoreJob.join()
                mutableState.update { current ->
                    if (current.message == null) current.copy(message = R.string.hybrid_export_recovery_failed) else current
                }
            }
        }
    }

    fun acquireResult(id: UUID): OpenResult? = jobStore.openResult(id)

    fun acquireInspection(id: UUID): OpenInspection? = jobStore.openInspection(id)

    fun hybridBrowser(id: UUID): HybridBrowserViewModel =
        HybridBrowserViewModel(id, store, jobStore, hybridExportRecovery, hermesWorker, state)

    suspend fun loadInspection(id: UUID): InspectionReport? = withContext(Dispatchers.IO) {
        try {
            acquireInspection(id)?.use { it.report }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    suspend fun loadJavaLinks(report: InspectionReport, results: List<DecompileResult>): Map<InspectionEvidence, JavaEvidenceLink> =
        withContext(Dispatchers.IO) {
            if (results.isEmpty() || !report.expandedDex) return@withContext emptyMap()
            val readers = results.filter { !it.deobfuscationEnabled && !it.deobfuscationMappingUsed }
                .map { it.id to PublishedSources({ getApplication<Application>().noBackupFilesDir }, it.id) }
            if (readers.isEmpty()) return@withContext emptyMap()
            val cache = mutableMapOf<String, JavaEvidenceLink?>()
            val dexEvidence = report.findings.flatMap { finding -> finding.evidence.filter { dexEntryPath.matches(it.entryPath) } }
            buildMap {
                for (evidence in dexEvidence) {
                    val type = evidence.position.substringBefore(";->").removePrefix("L").takeIf(dexClassPath::matches) ?: continue
                    val link = if (cache.containsKey(type)) cache[type] else {
                        readers.firstNotNullOfOrNull { (id, sources) ->
                            val directory = type.substringBeforeLast('/', "")
                            val binaryName = type.substringAfterLast('/')
                            val names = listOf(binaryName, binaryName.substringBefore('$')).distinct()
                            val name = names.firstOrNull { sources.containsSource(directory, "$it.java") } ?: return@firstNotNullOfOrNull null
                            JavaEvidenceLink(id, listOf(directory, "$name.java").filter(String::isNotEmpty).joinToString("/"))
                        }.also { cache[type] = it }
                    }
                    if (link != null) put(evidence, link)
                }
            }
        }

    fun deleteResult(id: UUID) = updateJob(errorMessage = R.string.history_delete_failed) {
        val outcome = withContext(Dispatchers.IO) { jobStore.deleteResult(id) }
        if (outcome == DeleteResultOutcome.IN_USE) {
            mutableJobs.update { it.copy(actionMessage = R.string.history_result_in_use) }
        }
    }

    fun select(uri: Uri?, offeredType: String? = null) {
        if (uri != null) {
            selectInput { store.stage { getApplication<Application>().contentResolver.inputDocument(uri, offeredType) } }
        }
    }

    fun selectInstalledApp(app: InstalledApp) {
        selectInput { store.stageInstalledApp { getApplication<Application>().packageManager.installedApkSet(app) } }
    }

    private fun selectInput(operation: suspend () -> StagedInput) {
        pendingImport = operation
        if (copyJob?.isActive == true) return
        copyJob = viewModelScope.launch {
            restoreJob.join()
            mappingJob?.join()
            while (true) {
                jobs.first { !it.preparing }
                val next = pendingImport ?: break
                pendingImport = null
                updateInput(R.string.input_copying, next)
            }
        }
    }

    fun documentUnavailable() {
        viewModelScope.launch {
            restoreJob.join()
            mutableState.update { it.copy(message = R.string.input_unreadable) }
        }
    }

    fun pickerUnavailable() {
        mutableState.value = state.value.copy(message = R.string.input_picker_unavailable)
    }

    fun mappingPickerUnavailable() {
        mutableState.update { it.copy(message = R.string.workspace_mapping_picker_unavailable) }
    }

    fun setDeobfuscation(enabled: Boolean) {
        val current = state.value
        if (canChangeDecompilationOptions(current)) {
            mutableState.value = current.copy(deobfuscationOverride = enabled)
        }
    }

    fun selectMapping(uri: Uri?, inputId: UUID) {
        if (uri == null || mappingJob?.isActive == true) return
        mappingJob = viewModelScope.launch {
            restoreJob.join()
            val previous = state.value
            if (inputId != previous.input?.id || !canChangeDecompilationOptions(previous)) return@launch
            mutableState.value = previous.copy(busy = true, message = R.string.workspace_mapping_copying)
            val next = try {
                val mapping = store.stageMapping { getApplication<Application>().contentResolver.inputDocument(uri) }
                discardMapping(previous.mapping)
                previous.copy(mapping = mapping, message = null)
            } catch (_: OperationCanceledException) {
                previous
            } catch (error: InputImportException) {
                val message = when (error.reason) {
                    InputImportException.Reason.UNSUPPORTED -> R.string.workspace_mapping_unsupported
                    InputImportException.Reason.MALFORMED -> R.string.workspace_mapping_invalid
                    InputImportException.Reason.TOO_LARGE -> R.string.workspace_mapping_too_large
                    InputImportException.Reason.LOW_STORAGE -> R.string.workspace_mapping_low_storage
                    else -> R.string.workspace_mapping_unreadable
                }
                previous.copy(message = message)
            } catch (_: IOException) {
                previous.copy(message = R.string.workspace_mapping_unreadable)
            } catch (_: SecurityException) {
                previous.copy(message = R.string.workspace_mapping_unreadable)
            }
            mutableState.value = next
        }
    }

    fun removeMapping() {
        val current = state.value
        if (canChangeDecompilationOptions(current)) {
            mutableState.value = current.copy(mapping = null, message = null)
            discardMapping(current.mapping)
        }
    }

    private fun canChangeDecompilationOptions(current: InputUiState): Boolean =
        current.input != null && !current.busy && copyJob?.isActive != true && !jobs.value.busy &&
            jobs.value.snapshot.job?.phase?.isActive != true

    private fun discardMapping(mapping: StagedMapping?) {
        if (mapping != null) viewModelScope.launch(Dispatchers.IO) { store.discardMapping(mapping) }
    }

    fun selectEngine(engine: JobEngine) {
        val current = state.value
        val input = current.input ?: return
        if (!current.busy && !jobs.value.busy && engine.supports(input.format)) {
            mutableState.value = current.copy(engineOverride = engine)
        }
    }

    fun startDecompilation(
        preferences: PreferencesViewModel,
        selectedEngine: JobEngine? = null,
        deobfuscationEnabled: Boolean? = null,
        expectedInputId: UUID? = null,
    ) {
        val current = state.value
        val input = current.input ?: return
        if (expectedInputId != null && input.id != expectedInputId) return
        if (current.busy || copyJob?.isActive == true || jobs.value.snapshot.job?.phase?.isActive == true) return
        updateJob(preparing = true) {
            val settings = preferences.readPreferences()
            val engine = selectedEngine?.takeIf { it.supports(input.format) }
                ?: current.engine(settings.defaultJarEngine) ?: return@updateJob
            val enabled = deobfuscationEnabled ?: current.deobfuscationOverride ?: settings.defaultDeobfuscation
            val mapping = current.mapping.takeIf { engine == JobEngine.JADX }
            val id = jobStore.enqueue(input, engine, deobfuscationEnabled = enabled, mapping = mapping) ?: return@updateJob
            try {
                DecompileService.start(getApplication(), id, settings.showWorkerMemory)
            } catch (_: RuntimeException) {
                withContext(Dispatchers.IO) { jobStore.failToStart(id) }
            }
        }
    }

    fun startInspection(preferences: PreferencesViewModel, expandedDex: Boolean = false) {
        val current = state.value
        val input = current.input?.takeIf { it.format == InputFormat.APK } ?: return
        if (current.busy || copyJob?.isActive == true || jobs.value.snapshot.job?.phase?.isActive == true) return
        updateJob(preparing = true, inspecting = true) {
            val id = jobStore.enqueue(input, engine = null, expandedDex = expandedDex) ?: return@updateJob
            try {
                DecompileService.start(getApplication(), id, preferences.readPreferences().showWorkerMemory, inspection = true)
            } catch (_: RuntimeException) {
                withContext(Dispatchers.IO) { jobStore.failToStart(id) }
            }
        }
    }

    fun cancelJob() {
        val job = jobs.value.snapshot.job ?: return
        updateJob { withContext(Dispatchers.IO) { jobStore.cancel(job.id) } }
    }

    suspend fun observeJobs(showWorkerMemory: () -> Boolean) {
        while (true) {
            refreshJobs(showWorkerMemory())
            delay(if (jobs.value.snapshot.job?.phase?.isActive == true) 500L else 2_000L)
        }
    }

    private fun updateJob(
        preparing: Boolean = false,
        inspecting: Boolean = false,
        @StringRes errorMessage: Int = R.string.job_action_failed,
        operation: suspend () -> Unit,
    ) {
        if (!jobs.value.available || jobs.value.busy) return
        mutableJobs.update { it.copy(busy = true, preparing = preparing, preparingInspection = inspecting, actionMessage = null) }
        viewModelScope.launch {
            try {
                operation()
                refreshJobs()
            } catch (error: IOException) {
                val message = if (preparing && error.isInsufficientStorage()) R.string.job_low_storage else errorMessage
                mutableJobs.update { it.copy(actionMessage = message) }
            } catch (_: SecurityException) {
                mutableJobs.update { it.copy(actionMessage = errorMessage) }
            } finally {
                mutableJobs.update { it.copy(busy = false, preparing = false, preparingInspection = false) }
            }
        }
    }

    private suspend fun refreshJobs(showWorkerMemory: Boolean = false) = jobReads.withLock {
        try {
            val (snapshot, memory) = withContext(Dispatchers.IO) {
                val snapshot = jobStore.snapshot()
                val memory = snapshot.job?.takeIf { showWorkerMemory && it.phase == JobPhase.RUNNING }
                    ?.let { readWorkerMemory(jobDirectory, it.id) }
                snapshot to memory
            }
            mutableJobs.update { it.copy(snapshot = snapshot, loaded = true, available = true, workerMemory = memory) }
        } catch (_: IOException) {
            mutableJobs.update { it.copy(loaded = true, available = false) }
        } catch (_: SecurityException) {
            mutableJobs.update { it.copy(loaded = true, available = false) }
        }
    }

    private suspend fun updateInput(@StringRes progress: Int, operation: suspend () -> StagedInput?) {
        val previous = state.value.copy(message = null)
        mutableState.value = previous.copy(busy = true, message = progress)
        mutableState.value = try {
            val input = operation()
            discardMapping(previous.mapping)
            InputUiState(input = input)
        } catch (_: OperationCanceledException) {
            previous
        } catch (error: InputImportException) {
            val message = when (error.reason) {
                InputImportException.Reason.UNSUPPORTED -> R.string.input_unsupported
                InputImportException.Reason.MALFORMED -> R.string.input_malformed
                InputImportException.Reason.TOO_LARGE -> R.string.input_too_large
                InputImportException.Reason.UNREADABLE -> R.string.input_unreadable
                InputImportException.Reason.LOW_STORAGE -> R.string.input_low_storage
                InputImportException.Reason.PACKAGE_CHANGED -> R.string.input_package_changed
            }
            previous.copy(message = message)
        } catch (_: IOException) {
            previous.copy(message = R.string.input_io_error)
        } catch (_: SecurityException) {
            previous.copy(message = R.string.input_unreadable)
        }
    }
}
