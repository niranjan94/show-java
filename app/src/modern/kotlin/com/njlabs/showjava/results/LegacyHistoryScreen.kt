package com.njlabs.showjava.results

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.njlabs.showjava.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
internal fun LegacyHistoryScreen(viewModel: LegacyHistoryViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val history = state.history
    var openedName by rememberSaveable { mutableStateOf<String?>(null) }
    val scroll = rememberLazyListState()
    val resolver = LocalContext.current.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult(), viewModel::select)
    val result = history?.results?.firstOrNull { it.name == openedName }
    if (history != null && result != null) {
        key(history.tree, result.directoryId) {
            val sources = remember(resolver, history.tree, result) { LegacyTree(resolver, history.tree).sources(result) }
            ResultBrowser(result.label, sources, onBack = { openedName = null })
        }
        return
    }

    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.result_back)) }
            Text(
                stringResource(R.string.legacy_history),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (history == null && state.message != R.string.legacy_invalid_folder) {
                Text(stringResource(R.string.legacy_choose_help))
            }
            Button(
                enabled = !state.busy,
                onClick = {
                    openedName = null
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                    )
                    try {
                        picker.launch(intent)
                    } catch (_: ActivityNotFoundException) {
                        viewModel.pickerUnavailable()
                    } catch (_: SecurityException) {
                        viewModel.pickerUnavailable()
                    }
                },
            ) {
                Text(stringResource(R.string.legacy_choose_folder))
            }
            state.message?.let { message ->
                Text(stringResource(message), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll) {
            items(history?.results.orEmpty(), key = LegacyResult::name) { entry ->
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(role = Role.Button) { openedName = entry.name }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(sourceLabel(entry.label), style = MaterialTheme.typography.bodyLarge)
                    if (entry.label != entry.name) {
                        Text(sourceLabel(entry.name), style = MaterialTheme.typography.bodySmall)
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

internal data class LegacyHistoryUiState(
    val history: LegacyHistory? = null,
    val busy: Boolean = false,
    @StringRes val message: Int? = null,
)

internal class LegacyHistoryViewModel(application: Application) : AndroidViewModel(application) {
    private val store = LegacyHistoryStore(application)
    private val mutableState = MutableStateFlow(LegacyHistoryUiState())
    val state = mutableState.asStateFlow()

    private val restoration = load { store.restore() }

    fun select(result: ActivityResult) {
        val data = result.data ?: return
        val tree = data.data ?: return
        if (result.resultCode != Activity.RESULT_OK) return
        viewModelScope.launch {
            restoration.join()
            if (!state.value.busy) load { store.import(tree, data.flags) }
        }
    }

    fun pickerUnavailable() {
        mutableState.update { it.copy(message = R.string.input_picker_unavailable) }
    }

    private fun load(operation: suspend () -> LegacyHistory?): Job {
        val previous = state.value
        mutableState.value = previous.copy(busy = true, message = R.string.legacy_loading)
        return viewModelScope.launch {
            mutableState.value = try {
                val history = operation()
                when {
                    history == null -> LegacyHistoryUiState()
                    history.results.isEmpty() -> previous.copy(message = R.string.legacy_no_results)
                    else -> LegacyHistoryUiState(history = history)
                }
            } catch (_: InvalidLegacyFolder) {
                previous.copy(message = R.string.legacy_invalid_folder)
            } catch (_: LegacyHistoryLimit) {
                previous.copy(message = R.string.legacy_scan_limit)
            } catch (_: IOException) {
                previous.copy(message = R.string.legacy_unavailable)
            } catch (_: SecurityException) {
                previous.copy(message = R.string.legacy_unavailable)
            }
        }
    }
}
