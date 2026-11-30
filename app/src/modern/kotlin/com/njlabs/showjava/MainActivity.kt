package com.njlabs.showjava

import android.app.Application
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.os.OperationCanceledException
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.njlabs.showjava.storage.InputImportException
import com.njlabs.showjava.storage.STAGED_INPUT_LIMIT_BYTES
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedInputStore
import com.njlabs.showjava.storage.inputDocument
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val inputViewModel by viewModels<InputViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    InputScreen(inputViewModel)
                }
            }
        }
    }
}

@Composable
private fun InputScreen(viewModel: InputViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), viewModel::select)

    Box(modifier = Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            Button(
                enabled = !state.busy,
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
        }
    }
}

internal data class InputUiState(
    val input: StagedInput? = null,
    val busy: Boolean = false,
    @StringRes val message: Int? = null,
)

internal class InputViewModel(application: Application) : AndroidViewModel(application) {
    private val store = StagedInputStore({ application.noBackupFilesDir.resolve("staged-input") })
    private val mutableState = MutableStateFlow(InputUiState())
    val state = mutableState.asStateFlow()
    private val restoreJob = viewModelScope.launch {
        updateInput(R.string.input_loading) { store.load() }
    }
    private var copyJob: Job? = null

    fun select(uri: Uri?) {
        if (uri == null || copyJob?.isActive == true) return
        copyJob = viewModelScope.launch {
            restoreJob.join()
            updateInput(R.string.input_copying) {
                store.stage { getApplication<Application>().contentResolver.inputDocument(uri) }
            }
        }
    }

    fun pickerUnavailable() {
        mutableState.value = state.value.copy(message = R.string.input_picker_unavailable)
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
            }
            previous.copy(message = message)
        } catch (_: IOException) {
            previous.copy(message = R.string.input_io_error)
        } catch (_: SecurityException) {
            previous.copy(message = R.string.input_unreadable)
        }
    }
}
