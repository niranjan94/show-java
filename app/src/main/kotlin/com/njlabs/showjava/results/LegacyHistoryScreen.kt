package com.njlabs.showjava.results

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.njlabs.showjava.R
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
internal fun LegacyHistoryScreen(
    viewModel: LegacyHistoryViewModel,
    onBack: () -> Unit,
    readerPreferences: ReaderPreferences = ReaderPreferences(),
    onWrapLinesChange: ((Boolean) -> Unit)? = null,
    onViewerSettings: (() -> Unit)? = null,
) {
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
            ResultBrowser(
                result.label, sources, onBack = { openedName = null },
                readerPreferences = readerPreferences, onWrapLinesChange = onWrapLinesChange,
                onViewerSettings = onViewerSettings,
            )
        }
        return
    }

    val chooseFolder = {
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
    }
    val results = history?.results.orEmpty()
    HistoryLayout(stringResource(R.string.legacy_history), onBack) {
        LazyColumn(
            state = scroll,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
        ) {
            item("about") {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AppIcon(AppGlyph.LOCK, Modifier.size(18.dp))
                        Text(stringResource(R.string.legacy_read_only), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            item("link") {
                HistoryCard {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            AppIcon(AppGlyph.FOLDER, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            HistoryEntry(
                                stringResource(R.string.legacy_folder),
                                stringResource(
                                    if (history != null) R.string.legacy_access_remembered
                                    else R.string.legacy_choose_help,
                                ),
                                Modifier.weight(1f),
                            )
                        }
                        OutlinedButton(
                            onClick = chooseFolder,
                            enabled = !state.busy,
                            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        ) {
                            Text(stringResource(R.string.legacy_choose_folder))
                        }
                    }
                }
            }
            state.message?.let { message ->
                item("status") {
                    Row(Modifier.padding(vertical = 8.dp)) { HistoryNotice(stringResource(message), live = true) }
                }
            }
            if (results.isNotEmpty()) item("divider") { Spacer(Modifier.height(12.dp)) }
            itemsIndexed(results, key = { _, entry -> "result:${entry.name}" }) { index, entry ->
                val type = when {
                    entry.hasJava && entry.hasResources -> R.string.legacy_java_resources
                    entry.hasJava -> R.string.legacy_java_sources
                    else -> R.string.legacy_resources
                }
                val details = listOfNotNull(
                    sourceLabel(entry.name).takeIf { entry.label != entry.name },
                    stringResource(type),
                ).joinToString(" · ")
                val firstCorner = if (index == 0) 16.dp else 0.dp
                val lastCorner = if (index == results.lastIndex) 16.dp else 0.dp
                HistoryCard(RoundedCornerShape(firstCorner, firstCorner, lastCorner, lastCorner)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)
                            .clickable(role = Role.Button) { openedName = entry.name }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        AppIcon(
                            if (entry.hasJava) AppGlyph.CODE else AppGlyph.FOLDER,
                            Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HistoryEntry(sourceLabel(entry.label), details, Modifier.weight(1f))
                        HistoryChevron()
                    }
                }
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
