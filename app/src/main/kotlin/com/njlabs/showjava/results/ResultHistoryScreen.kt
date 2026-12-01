package com.njlabs.showjava.results

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.njlabs.showjava.JobUiState
import com.njlabs.showjava.R
import com.njlabs.showjava.jobs.DecompileResult
import com.njlabs.showjava.jobs.InspectionResult
import com.njlabs.showjava.jobs.OLDER_RESULTS_LIMIT_BYTES
import com.njlabs.showjava.jobs.PublishedArtifact
import com.njlabs.showjava.jobs.RESULT_HISTORY_LIMIT
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import com.njlabs.showjava.ui.ShowJavaAccent
import java.text.DateFormat
import java.util.Date
import java.util.UUID

@Composable
internal fun ResultHistoryScreen(
    jobs: JobUiState,
    scroll: LazyListState,
    onOpen: (PublishedArtifact) -> Unit,
    onDelete: (UUID) -> Unit,
    onBack: () -> Unit,
    onLegacyHistory: (() -> Unit)? = null,
) {
    val results = jobs.snapshot.artifacts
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

    HistoryLayout(stringResource(R.string.history_title), onBack) {
        LazyColumn(
            state = scroll,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (jobs.loaded && jobs.available) {
                item("retention") { HistoryRetention(results) }
            }
            if (message != null) {
                item("status") {
                    Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        HistoryNotice(stringResource(message), live = true)
                    }
                }
            }
            itemsIndexed(results, key = { _, result -> result.id.toString() }) { index, result ->
                HistoryResultRow(result, index == 0, canDelete, { onOpen(result) }) {
                    deleteId = result.id.toString()
                }
            }
        }
        if (onLegacyHistory != null) {
            TextButton(
                onClick = onLegacyHistory,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).heightIn(min = 48.dp),
            ) {
                AppIcon(AppGlyph.HISTORY, Modifier.size(18.dp))
                Text(stringResource(R.string.legacy_history), Modifier.padding(start = 8.dp))
            }
        }
    }
    results.firstOrNull { it.id.toString() == deleteId }?.let { result ->
        AlertDialog(
            onDismissRequest = { deleteId = null },
            icon = { AppIcon(AppGlyph.TRASH, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
            title = { Text(stringResource(R.string.history_delete_title, sourceLabel(result.inputName)),
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center, fontWeight = FontWeight.Normal) },
            text = {
                val message = when (result) {
                    is DecompileResult -> {
                        val files = pluralStringResource(R.plurals.job_source_count, result.fileCount, result.fileCount)
                        stringResource(R.string.history_delete_confirm, files)
                    }
                    is InspectionResult -> stringResource(R.string.inspection_history_delete_confirm)
                }
                Text(message)
            },
            shape = RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            confirmButton = {
                TextButton(
                    enabled = canDelete,
                    onClick = {
                        deleteId = null
                        onDelete(result.id)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.history_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteId = null }) { Text(stringResource(R.string.history_delete_cancel)) }
            },
        )
    }
}

@Composable
private fun HistoryRetention(results: List<PublishedArtifact>) {
    val context = LocalContext.current
    val savedBytes = results.takeIf { list -> list.all { it.storageBytes != null } }
        ?.sumOf { it.storageBytes ?: 0L }
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainer,
        contentColor = colors.onSurfaceVariant,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (savedBytes == null) {
                    pluralStringResource(R.plurals.history_retention_count, RESULT_HISTORY_LIMIT, results.size, RESULT_HISTORY_LIMIT)
                } else {
                    pluralStringResource(
                        R.plurals.history_retention_usage, RESULT_HISTORY_LIMIT, results.size, RESULT_HISTORY_LIMIT,
                        Formatter.formatFileSize(context, savedBytes),
                    )
                },
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            )
            LinearProgressIndicator(
                progress = { (results.size.toFloat() / RESULT_HISTORY_LIMIT).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(), color = colors.primary, trackColor = colors.outlineVariant,
                strokeCap = StrokeCap.Round, gapSize = 0.dp, drawStopIndicator = {},
            )
            Text(stringResource(R.string.history_retention_summary, OLDER_RESULTS_LIMIT_BYTES / (1024 * 1024)),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun HistoryResultRow(result: PublishedArtifact, newest: Boolean, canDelete: Boolean, onOpen: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    val date = remember(result.completedAt) {
        result.completedAt?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
    }
    val title = sourceLabel(result.inputName)
    val details = when (result) {
        is DecompileResult -> listOfNotNull(
            stringResource(R.string.inspection_history_java),
            pluralStringResource(R.plurals.job_source_count, result.fileCount, result.fileCount),
            result.engine?.let { stringResource(it.label) },
            result.sourceBytes?.let { Formatter.formatShortFileSize(context, it) },
        )
        is InspectionResult -> listOf(
            stringResource(R.string.inspection_report),
            pluralStringResource(R.plurals.inspection_history_review_count, result.reviewCount, result.reviewCount),
        )
    }.joinToString(" · ")
    val naming = if (result is DecompileResult) {
        listOfNotNull(
            if (result.deobfuscationEnabled) stringResource(R.string.history_deobfuscation_enabled) else null,
            if (result.deobfuscationMappingUsed) stringResource(R.string.history_mapping_used) else null,
        ).joinToString(" · ")
    } else {
        ""
    }
    val dateLabel = when {
        newest && date != null -> stringResource(R.string.history_newest_date, date)
        newest -> stringResource(R.string.history_newest)
        else -> date
    }
    val colors = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }

    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier.weight(1f).heightIn(min = 88.dp).clickable(role = Role.Button, onClick = onOpen)
                .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = if (newest) ShowJavaAccent else colors.outlineVariant,
                contentColor = if (newest) Color(0xFF3D2A00) else colors.onSurface,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    val initial = title.firstOrNull { it.isLetterOrDigit() }
                    if (initial == null) {
                        AppIcon(AppGlyph.CODE, Modifier.size(18.dp))
                    } else {
                        Text(initial.uppercase(), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(details, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                if (naming.isNotEmpty()) {
                    Text(naming, style = MaterialTheme.typography.labelMedium, color = colors.primary)
                }
                if (dateLabel != null) {
                    Text(dateLabel, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (canDelete) {
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    AppIcon(AppGlyph.MORE, contentDescription = stringResource(R.string.history_result_options, title))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.history_delete), color = MaterialTheme.colorScheme.error) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun HistoryLayout(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onBack)
    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onBack) {
                    AppIcon(AppGlyph.BACK, contentDescription = stringResource(R.string.result_back))
                }
                Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal))
            }
            content()
        }
    }
}

@Composable
internal fun HistoryCard(shape: Shape = RoundedCornerShape(16.dp), content: @Composable () -> Unit) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        content = content,
    )
}

@Composable
internal fun HistoryEntry(title: String, details: String?, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (details != null) {
            Text(
                details, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun HistoryChevron() {
    AppIcon(AppGlyph.RIGHT, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun HistoryNotice(message: String, live: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(AppGlyph.INFO, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            message,
            modifier = if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
