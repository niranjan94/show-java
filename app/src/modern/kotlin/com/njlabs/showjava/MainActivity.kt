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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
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
import com.njlabs.showjava.jobs.DecompileJobStore
import com.njlabs.showjava.jobs.DecompileResult
import com.njlabs.showjava.jobs.DecompileService
import com.njlabs.showjava.jobs.DeleteResultOutcome
import com.njlabs.showjava.jobs.JobEngine
import com.njlabs.showjava.jobs.JobPhase
import com.njlabs.showjava.jobs.JobSnapshot
import com.njlabs.showjava.jobs.OpenResult
import com.njlabs.showjava.jobs.WorkerMemory
import com.njlabs.showjava.jobs.readWorkerMemory
import com.njlabs.showjava.preferences.AppTheme
import com.njlabs.showjava.preferences.PreferencesViewModel
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.preferences.SettingsScreen
import com.njlabs.showjava.results.LegacyHistoryScreen
import com.njlabs.showjava.results.LegacyHistoryViewModel
import com.njlabs.showjava.results.ResultHistoryScreen
import com.njlabs.showjava.results.ResultScreen
import com.njlabs.showjava.results.ResultMessage
import com.njlabs.showjava.storage.InputImportException
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.InstalledApp
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedInputStore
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
private data object ViewerSettings : NavKey

@Serializable
private data class OpenedResult(val id: String, val startExport: Boolean = false) : NavKey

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
                    onHistory = { push(Home, ModernHistory) },
                    onLegacyHistory = { push(Home, LegacyHistory) },
                    onSettings = { push(Home, Settings) },
                )
            }
            entry<ModernHistory> {
                val jobs by viewModel.jobs.collectAsStateWithLifecycle()
                val scroll = if (jobs.loaded) historyScroll else rememberLazyListState()
                ResultHistoryScreen(
                    jobs, scroll,
                    onOpen = { push(ModernHistory, OpenedResult(it.toString())) },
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
                    onViewerSettings = { push(route, ViewerSettings) },
                )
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
) {
    when (selection) {
        is ResultSelection.Opened -> ResultScreen(
            selection.value, onBack, readerPreferences, onWrapLinesChange, startExport, onViewerSettings,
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

internal class InputViewModel(application: Application) : AndroidViewModel(application) {
    private val store = StagedInputStore({ application.noBackupFilesDir.resolve("staged-input") })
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
    private var pendingImport: (suspend () -> StagedInput)? = null

    fun acquireResult(id: UUID): OpenResult? = jobStore.openResult(id)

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

    fun selectEngine(engine: JobEngine) {
        val current = state.value
        val input = current.input ?: return
        if (!current.busy && !jobs.value.busy && engine.supports(input.format)) {
            mutableState.value = current.copy(engineOverride = engine)
        }
    }

    fun startDecompilation(preferences: PreferencesViewModel, selectedEngine: JobEngine? = null) {
        val current = state.value
        val input = current.input ?: return
        if (current.busy || copyJob?.isActive == true || jobs.value.snapshot.job?.phase?.isActive == true) return
        updateJob(preparing = true) {
            val settings = preferences.readPreferences()
            val engine = selectedEngine?.takeIf { it.supports(input.format) }
                ?: current.engine(settings.defaultJarEngine) ?: return@updateJob
            val id = jobStore.enqueue(input, engine) ?: return@updateJob
            try {
                DecompileService.start(getApplication(), id, settings.showWorkerMemory)
            } catch (_: RuntimeException) {
                withContext(Dispatchers.IO) { jobStore.failToStart(id) }
            }
        }
    }

    fun cancelDecompilation() {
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
        @StringRes errorMessage: Int = R.string.job_action_failed,
        operation: suspend () -> Unit,
    ) {
        if (!jobs.value.available || jobs.value.busy) return
        mutableJobs.update { it.copy(busy = true, preparing = preparing, actionMessage = null) }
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
                mutableJobs.update { it.copy(busy = false, preparing = false) }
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
            InputUiState(input = operation())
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
