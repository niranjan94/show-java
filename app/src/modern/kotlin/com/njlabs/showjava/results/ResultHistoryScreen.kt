package com.njlabs.showjava.results

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.JobUiState
import com.njlabs.showjava.R
import com.njlabs.showjava.jobs.DecompileResult
import com.njlabs.showjava.jobs.OLDER_RESULTS_LIMIT_BYTES
import com.njlabs.showjava.jobs.RESULT_HISTORY_LIMIT
import java.text.DateFormat
import java.util.Date
import java.util.UUID

@Composable
internal fun ResultHistoryScreen(
    jobs: JobUiState,
    scroll: LazyListState,
    onOpen: (UUID) -> Unit,
    onDelete: (UUID) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val results = jobs.snapshot.results
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    val canDelete = jobs.available && !jobs.busy
    val message = when {
        !jobs.loaded -> R.string.history_loading
        !jobs.available -> R.string.history_unavailable
        jobs.actionMessage == R.string.history_delete_failed -> R.string.history_delete_failed
        jobs.actionMessage == R.string.history_result_in_use -> R.string.history_result_in_use
        results.isEmpty() -> R.string.history_empty
        else -> null
    }

    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.result_back)) }
            Text(
                stringResource(R.string.result_history),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll) {
            item {
                Text(
                    pluralStringResource(
                        R.plurals.history_retention, RESULT_HISTORY_LIMIT, RESULT_HISTORY_LIMIT,
                        Formatter.formatFileSize(context, OLDER_RESULTS_LIMIT_BYTES),
                    ),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
                message?.let {
                    Text(
                        stringResource(it),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                HorizontalDivider()
            }
            items(results, key = { it.id.toString() }) { result ->
                HistoryResultRow(result, canDelete, { onOpen(result.id) }, { deleteId = result.id.toString() })
                HorizontalDivider()
            }
        }
    }
    results.firstOrNull { it.id.toString() == deleteId }?.let { result ->
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text(stringResource(R.string.history_delete_title)) },
            text = { Text(stringResource(R.string.history_delete_confirm, sourceLabel(result.inputName))) },
            confirmButton = {
                TextButton(enabled = canDelete, onClick = {
                    deleteId = null
                    onDelete(result.id)
                }) { Text(stringResource(R.string.history_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteId = null }) { Text(stringResource(R.string.history_delete_cancel)) }
            },
        )
    }
}

@Composable
private fun HistoryResultRow(result: DecompileResult, canDelete: Boolean, onOpen: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    val date = remember(result.completedAt) {
        result.completedAt?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(it)) }
    }
    val fileCount = pluralStringResource(R.plurals.job_source_count, result.fileCount, result.fileCount)
    val size = result.sourceBytes?.let { Formatter.formatShortFileSize(context, it) }
    val engine = result.engine?.let { stringResource(it.label) }
    val details = listOfNotNull(engine, date).joinToString(" · ")
    Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                sourceLabel(result.inputName), style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall)
            Text(listOfNotNull(fileCount, size).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = onDelete, enabled = canDelete) { Text(stringResource(R.string.history_delete)) }
    }
}
