package com.njlabs.showjava

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.OperationCanceledException
import android.os.Process
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.njlabs.showjava.commerce.ProAction
import com.njlabs.showjava.commerce.ReconcileProPurchases
import com.njlabs.showjava.jobs.DecompileJobStore
import com.njlabs.showjava.jobs.DecompileResult
import com.njlabs.showjava.jobs.DecompileService
import com.njlabs.showjava.jobs.DeleteResultOutcome
import com.njlabs.showjava.jobs.JobEngine
import com.njlabs.showjava.jobs.JobNotificationAction
import com.njlabs.showjava.jobs.JobPhase
import com.njlabs.showjava.jobs.JobSnapshot
import com.njlabs.showjava.jobs.OpenResult
import com.njlabs.showjava.preferences.AppTheme
import com.njlabs.showjava.preferences.AppearanceAction
import com.njlabs.showjava.preferences.PreferencesViewModel
import com.njlabs.showjava.results.LegacyHistoryScreen
import com.njlabs.showjava.results.LegacyHistoryViewModel
import com.njlabs.showjava.results.ResultHistoryScreen
import com.njlabs.showjava.results.ResultScreen
import com.njlabs.showjava.storage.InputDocument
import com.njlabs.showjava.storage.InputImportException
import com.njlabs.showjava.storage.InstalledApp
import com.njlabs.showjava.storage.InstalledAppPicker
import com.njlabs.showjava.storage.STAGED_INPUT_LIMIT_BYTES
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedInputStore
import com.njlabs.showjava.storage.decompilerDocumentUri
import com.njlabs.showjava.storage.inputDocument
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
            repeatOnLifecycle(Lifecycle.State.STARTED) { inputViewModel.observeJobs() }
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
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme() else lightColorScheme(),
            ) {
                ReconcileProPurchases()
                Surface(modifier = Modifier.fillMaxSize()) {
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
private data class OpenedResult(val id: String) : NavKey

@Composable
private fun ShowJavaScreen(
    viewModel: InputViewModel,
    preferencesViewModel: PreferencesViewModel,
    historyViewModel: () -> LegacyHistoryViewModel,
) {
    val activityViewModelStoreOwner = checkNotNull(LocalViewModelStoreOwner.current)
    val backStack = rememberNavBackStack(Home)
    val inputScroll = rememberScrollState()
    val historyScroll = rememberLazyListState()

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
                CompositionLocalProvider(LocalViewModelStoreOwner provides activityViewModelStoreOwner) {
                    InputScreen(
                        viewModel, preferencesViewModel, inputScroll,
                        onViewSources = { push(Home, OpenedResult(it.toString())) },
                        onHistory = { push(Home, ModernHistory) },
                        onLegacyHistory = { push(Home, LegacyHistory) },
                    )
                }
            }
            entry<ModernHistory> {
                val jobs by viewModel.jobs.collectAsStateWithLifecycle()
                val scroll = if (jobs.loaded) historyScroll else rememberLazyListState()
                ResultHistoryScreen(
                    jobs, scroll,
                    onOpen = { push(ModernHistory, OpenedResult(it.toString())) },
                    onDelete = viewModel::deleteResult,
                    onBack = { pop(ModernHistory) },
                )
            }
            entry<LegacyHistory> {
                LegacyHistoryScreen(historyViewModel(), onBack = { pop(LegacyHistory) })
            }
            entry<OpenedResult> { route ->
                val resultViewModel = viewModel { ResultViewModel(UUID.fromString(route.id), viewModel::acquireResult) }
                val result by resultViewModel.selection.collectAsStateWithLifecycle()
                OpenedResultScreen(result, onBack = { pop(route) })
            }
        },
    )
}

@Composable
private fun OpenedResultScreen(selection: ResultSelection, onBack: () -> Unit) {
    when (selection) {
        is ResultSelection.Opened -> ResultScreen(selection.value, onBack)
        ResultSelection.Loading, ResultSelection.Unavailable -> Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.result_back)) }
            Text(
                stringResource(
                    if (selection == ResultSelection.Loading) R.string.result_loading else R.string.result_unavailable,
                ),
                modifier = Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun InputScreen(
    viewModel: InputViewModel,
    preferencesViewModel: PreferencesViewModel,
    scroll: ScrollState,
    onViewSources: (UUID) -> Unit,
    onHistory: () -> Unit,
    onLegacyHistory: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val jobs by viewModel.jobs.collectAsStateWithLifecycle()
    val preferences by preferencesViewModel.preferences.collectAsStateWithLifecycle()
    val preferenceFailed by preferencesViewModel.writeFailed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { viewModel.select(it) }
    var chooseInstalledApp by rememberSaveable { mutableStateOf(false) }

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

    Box(modifier = Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.verticalScroll(scroll).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            Button(
                enabled = !state.busy && !jobs.preparing,
                onClick = {
                    try {
                        picker.launch(arrayOf("*/*"))
                    } catch (_: ActivityNotFoundException) {
                        viewModel.pickerUnavailable()
                    }
                },
            ) {
                Text(stringResource(R.string.input_choose))
            }
            Text(stringResource(R.string.input_formats), textAlign = TextAlign.Center)
            TextButton(
                enabled = !state.busy && !jobs.preparing,
                onClick = { chooseInstalledApp = true },
            ) {
                Text(stringResource(R.string.installed_choose))
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                state.input?.let { input ->
                    Text(input.displayName, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.input_staged, Formatter.formatShortFileSize(context, input.sizeBytes)),
                        textAlign = TextAlign.Center,
                    )
                }
                state.message?.let { message ->
                    val text = if (message == R.string.input_too_large) {
                        stringResource(message, Formatter.formatShortFileSize(context, STAGED_INPUT_LIMIT_BYTES))
                    } else {
                        stringResource(message)
                    }
                    Text(text, textAlign = TextAlign.Center)
                }
            }
            state.input?.let { input ->
                val engine = state.engine
                if (engine != null) {
                    val enabled = !state.busy && jobs.available && !jobs.busy && jobs.snapshot.job?.phase?.isActive != true
                    val engines = JobEngine.entries.filter { it.supports(input.format) }
                    if (engines.size > 1) {
                        EngineSelection(engines, engine, enabled, viewModel::selectEngine)
                    }
                    Button(
                        enabled = enabled,
                        onClick = viewModel::startDecompilation,
                    ) {
                        Text(stringResource(R.string.job_start, stringResource(engine.label)))
                    }
                } else {
                    Text(stringResource(R.string.job_odex_unsupported), textAlign = TextAlign.Center)
                }
            }
            JobStatus(jobs, viewModel::cancelDecompilation, onViewSources)
            TextButton(onClick = onHistory) { Text(stringResource(R.string.result_history)) }
            TextButton(onClick = onLegacyHistory) { Text(stringResource(R.string.legacy_history)) }
            AppearanceAction(preferences.theme, preferencesViewModel::setTheme)
            ProAction()
            if (preferenceFailed) Text(stringResource(R.string.preferences_save_failed))
        }
    }
}

@Composable
private fun EngineSelection(
    engines: List<JobEngine>,
    selected: JobEngine,
    enabled: Boolean,
    select: (JobEngine) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        Text(stringResource(R.string.engine_selection), style = MaterialTheme.typography.titleSmall)
        for (engine in engines) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                    selected = engine == selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = { select(engine) },
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = engine == selected, onClick = null, enabled = enabled)
                Text(stringResource(engine.label))
            }
        }
    }
}

@Composable
private fun JobStatus(jobs: JobUiState, cancel: () -> Unit, onViewSources: (UUID) -> Unit) {
    val job = jobs.snapshot.job
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        if (jobs.preparing) Text(stringResource(R.string.job_preparing))
        if (jobs.loaded && !jobs.available) Text(stringResource(R.string.job_state_unavailable))
        if (jobs.actionMessage == R.string.job_action_failed) Text(stringResource(R.string.job_action_failed))
        if (job != null && jobs.available && !jobs.preparing) {
            val inputName = job.inputName
            val engine = stringResource(job.engine.label)
            val message = when (job.phase) {
                JobPhase.QUEUED -> stringResource(R.string.job_queued, inputName)
                JobPhase.RUNNING -> stringResource(R.string.job_running, inputName, engine)
                JobPhase.CANCELLING -> stringResource(R.string.job_cancelling, inputName)
                JobPhase.SUCCEEDED -> stringResource(R.string.job_succeeded, inputName)
                JobPhase.FAILED -> stringResource(R.string.job_failed, inputName, engine)
                JobPhase.OUT_OF_MEMORY -> stringResource(R.string.job_out_of_memory, inputName, engine)
                JobPhase.START_FAILED -> stringResource(R.string.job_start_failed, inputName)
                JobPhase.CANCELLED -> stringResource(R.string.job_cancelled, inputName)
                JobPhase.INTERRUPTED -> stringResource(R.string.job_interrupted, inputName)
            }
            Text(message, textAlign = TextAlign.Center)
        }
    }
    if (job != null && jobs.available && (job.phase == JobPhase.QUEUED || job.phase == JobPhase.RUNNING)) {
        Button(enabled = !jobs.busy, onClick = cancel) { Text(stringResource(R.string.job_cancel)) }
        JobNotificationAction()
    }
    jobs.snapshot.result?.let { result ->
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.job_last_result, result.inputName),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(pluralStringResource(R.plurals.job_source_count, result.fileCount, result.fileCount))
            Button(onClick = { onViewSources(result.id) }) { Text(stringResource(R.string.result_view_sources)) }
        }
    }
}

internal data class InputUiState(
    val input: StagedInput? = null,
    val engine: JobEngine? = null,
    val busy: Boolean = false,
    @StringRes val message: Int? = null,
)

internal data class JobUiState(
    val snapshot: JobSnapshot = JobSnapshot(),
    val loaded: Boolean = false,
    val available: Boolean = false,
    val busy: Boolean = false,
    val preparing: Boolean = false,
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
    private val jobStore by lazy { DecompileJobStore(application.noBackupFilesDir.resolve(DecompileService.JOBS_DIRECTORY)) }
    private val jobReads = Mutex()
    private val mutableState = MutableStateFlow(InputUiState())
    private val mutableJobs = MutableStateFlow(JobUiState())
    val state = mutableState.asStateFlow()
    val jobs = mutableJobs.asStateFlow()
    private val restoreJob = viewModelScope.launch {
        updateInput(R.string.input_loading) { store.load() }
    }
    private var copyJob: Job? = null
    private var pendingDocument: (() -> InputDocument)? = null

    fun acquireResult(id: UUID): OpenResult? = jobStore.openResult(id)

    fun deleteResult(id: UUID) = updateJob(errorMessage = R.string.history_delete_failed) {
        val outcome = withContext(Dispatchers.IO) { jobStore.deleteResult(id) }
        if (outcome == DeleteResultOutcome.IN_USE) {
            mutableJobs.update { it.copy(actionMessage = R.string.history_result_in_use) }
        }
    }

    fun select(uri: Uri?, offeredType: String? = null) {
        if (uri != null) {
            selectDocument { getApplication<Application>().contentResolver.inputDocument(uri, offeredType) }
        }
    }

    fun selectInstalledApp(app: InstalledApp) {
        selectDocument { getApplication<Application>().packageManager.inputDocument(app) }
    }

    private fun selectDocument(document: () -> InputDocument) {
        pendingDocument = document
        if (copyJob?.isActive == true) return
        copyJob = viewModelScope.launch {
            restoreJob.join()
            while (true) {
                jobs.first { !it.preparing }
                val next = pendingDocument ?: break
                pendingDocument = null
                updateInput(R.string.input_copying) { store.stage(next) }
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
            mutableState.value = current.copy(engine = engine)
        }
    }

    fun startDecompilation() {
        val current = state.value
        val input = current.input ?: return
        val engine = current.engine ?: return
        if (current.busy || copyJob?.isActive == true || jobs.value.snapshot.job?.phase?.isActive == true) return
        updateJob(preparing = true) {
            val id = jobStore.enqueue(input, engine) ?: return@updateJob
            try {
                DecompileService.start(getApplication(), id)
            } catch (_: RuntimeException) {
                withContext(Dispatchers.IO) { jobStore.failToStart(id) }
            }
        }
    }

    fun cancelDecompilation() {
        val job = jobs.value.snapshot.job ?: return
        updateJob { withContext(Dispatchers.IO) { jobStore.cancel(job.id) } }
    }

    suspend fun observeJobs() {
        while (true) {
            refreshJobs()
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
            } catch (_: IOException) {
                mutableJobs.update { it.copy(actionMessage = errorMessage) }
            } catch (_: SecurityException) {
                mutableJobs.update { it.copy(actionMessage = errorMessage) }
            } finally {
                mutableJobs.update { it.copy(busy = false, preparing = false) }
            }
        }
    }

    private suspend fun refreshJobs() = jobReads.withLock {
        try {
            val snapshot = withContext(Dispatchers.IO) { jobStore.snapshot() }
            mutableJobs.update { it.copy(snapshot = snapshot, loaded = true, available = true) }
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
            val engine = input?.let { staged -> JobEngine.entries.firstOrNull { it.supports(staged.format) } }
            InputUiState(input = input, engine = engine)
        } catch (_: OperationCanceledException) {
            previous
        } catch (error: InputImportException) {
            val message = when (error.reason) {
                InputImportException.Reason.UNSUPPORTED -> R.string.input_unsupported
                InputImportException.Reason.MALFORMED -> R.string.input_malformed
                InputImportException.Reason.TOO_LARGE -> R.string.input_too_large
                InputImportException.Reason.UNREADABLE -> R.string.input_unreadable
            }
            previous.copy(message = message)
        } catch (_: IOException) {
            previous.copy(message = R.string.input_io_error)
        } catch (_: SecurityException) {
            previous.copy(message = R.string.input_unreadable)
        }
    }
}
