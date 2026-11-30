package com.njlabs.showjava.results

import android.content.ActivityNotFoundException
import android.os.CancellationSignal
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.njlabs.showjava.R
import com.njlabs.showjava.jobs.DecompileResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.DirectoryIteratorException

@Composable
internal fun ResultScreen(result: DecompileResult, onBack: () -> Unit) {
    val application = LocalContext.current.applicationContext
    val sources = remember(application, result.id) {
        PublishedSources({ application.noBackupFilesDir }, result.id)
    }
    key(result.id) {
        ResultBrowser(result.inputName, sources, onBack) { atRoot, showAction ->
            if (atRoot) {
                Text(
                    pluralStringResource(R.plurals.job_source_count, result.fileCount, result.fileCount),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            ExportControls(result, sources, showAction)
        }
    }
}

@Composable
internal fun ResultBrowser(
    resultName: String,
    sources: BrowseSources,
    onBack: () -> Unit,
    actions: @Composable (atRoot: Boolean, showExport: Boolean) -> Unit = { _, _ -> },
) {
    var directory by rememberSaveable { mutableStateOf("") }
    var directoryAnchor by rememberSaveable { mutableStateOf<String?>(null) }
    var previousDirectoryPage by rememberSaveable { mutableStateOf(false) }
    var openFile by rememberSaveable { mutableStateOf<String?>(null) }
    var sourcePage by rememberSaveable { mutableLongStateOf(0L) }
    val goBack: () -> Unit = {
        when {
            openFile != null -> {
                openFile = null
                sourcePage = 0
            }
            directory.isNotEmpty() -> {
                directory = directory.substringBeforeLast('/', "")
                directoryAnchor = null
                previousDirectoryPage = false
            }
            else -> onBack()
        }
    }
    BackHandler(onBack = goBack)

    val location = directory
    val anchor = directoryAnchor
    val backwards = previousDirectoryPage
    val file = openFile
    val pageIndex = sourcePage
    val directoryScroll = key(location, anchor, backwards) { rememberLazyListState() }
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        val expanded = maxWidth >= 840.dp
        val showDirectory = expanded || file == null
        val directoryWidth = (maxWidth * 0.3f).coerceIn(264.dp, 360.dp)
        val title = if (expanded) resultName else file ?: location.substringAfterLast('/').ifEmpty { resultName }
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = goBack) { Text(stringResource(R.string.result_back)) }
                ResultTitle(title, Modifier.weight(1f))
            }
            if (!expanded && location.isNotEmpty()) DirectoryPath(location)
            actions(showDirectory && location.isEmpty(), showDirectory)
            HorizontalDivider()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (showDirectory) {
                    Column(if (expanded) Modifier.width(directoryWidth) else Modifier.weight(1f)) {
                        if (expanded && location.isNotEmpty()) {
                            DirectoryPath(location, Modifier.padding(vertical = 8.dp))
                            HorizontalDivider()
                        }
                        key(location, anchor, backwards) {
                            ResultPage(sources, load = { readDirectory(location, anchor, backwards, it) }) { page ->
                                DirectoryContents(
                                    page,
                                    directoryScroll,
                                    selectedFile = file,
                                    onOpen = { entry ->
                                        if (entry.directory) {
                                            directory = if (location.isEmpty()) entry.name else "$location/${entry.name}"
                                            directoryAnchor = null
                                            previousDirectoryPage = false
                                            openFile = null
                                            sourcePage = 0
                                        } else if (file != entry.name) {
                                            openFile = entry.name
                                            sourcePage = 0
                                        }
                                    },
                                    onPrevious = {
                                        directoryAnchor = page.entries.first().name
                                        previousDirectoryPage = true
                                    },
                                    onNext = {
                                        directoryAnchor = page.entries.last().name
                                        previousDirectoryPage = false
                                    },
                                )
                            }
                        }
                    }
                }
                if (expanded) VerticalDivider(Modifier.fillMaxHeight())
                if (file != null) {
                    Column(Modifier.weight(1f)) {
                        if (expanded) {
                            ResultTitle(file, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                            HorizontalDivider()
                        }
                        key(location, file, pageIndex) {
                            ResultPage(sources, load = { readSource(location, file, pageIndex, it) }) { page ->
                                SourceContents(page, pageIndex, onPrevious = { sourcePage-- }, onNext = { sourcePage++ })
                            }
                        }
                    }
                } else if (expanded) {
                    Column(Modifier.weight(1f)) { ResultMessage(R.string.result_select_file) }
                }
            }
        }
    }
}

@Composable
private fun ResultTitle(title: String, modifier: Modifier) {
    Text(
        text = sourceLabel(title),
        modifier = modifier.semantics { heading() },
        style = MaterialTheme.typography.titleLarge,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun DirectoryPath(path: String, modifier: Modifier = Modifier) {
    Text(
        text = sourceLabel(path),
        modifier = modifier.padding(horizontal = 16.dp),
        style = MaterialTheme.typography.bodySmall,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun <T> ResultPage(
    sources: BrowseSources,
    load: BrowseSources.(checkActive: () -> Unit) -> T,
    content: @Composable (T) -> Unit,
) {
    var reload by remember(sources) { mutableIntStateOf(0) }
    val state by key(sources, reload) {
        produceState<ResultContent<T>>(ResultContent.Loading) {
            value = try {
                withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    ResultContent.Loaded(sources.load(context::ensureActive))
                }
            } catch (_: IOException) {
                ResultContent.Unavailable
            } catch (_: SecurityException) {
                ResultContent.Unavailable
            } catch (_: DirectoryIteratorException) {
                ResultContent.Unavailable
            }
        }
    }
    when (val page = state) {
        ResultContent.Loading -> ResultMessage(R.string.result_loading)
        ResultContent.Unavailable -> ResultMessage(R.string.result_unavailable, onRetry = { reload++ })
        is ResultContent.Loaded -> content(page.value)
    }
}

@Composable
private fun ResultMessage(@StringRes message: Int, onRetry: (() -> Unit)? = null) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(stringResource(message))
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.result_retry)) }
        }
    }
}

@Composable
private fun DirectoryContents(
    page: DirectoryPage,
    scroll: LazyListState,
    selectedFile: String?,
    onOpen: (SourceEntry) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    if (page.entries.isEmpty()) {
        ResultMessage(R.string.result_empty_folder)
        return
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll) {
            items(page.entries, key = SourceEntry::name) { entry ->
                val selected = !entry.directory && entry.name == selectedFile
                val openEntry = if (entry.directory) {
                    Modifier.clickable(role = Role.Button) { onOpen(entry) }
                } else {
                    Modifier.selectable(selected, role = Role.Button) { onOpen(entry) }
                }
                val highlight = if (selected) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).then(highlight).then(openEntry)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        sourceLabel(entry.name),
                        color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (entry.directory) {
                        Text(stringResource(R.string.result_folder), style = MaterialTheme.typography.bodySmall)
                    }
                }
                HorizontalDivider()
            }
        }
        if (page.hasPrevious || page.hasNext) {
            PageControls(
                pluralStringResource(R.plurals.result_directory_paging, DIRECTORY_PAGE_SIZE, DIRECTORY_PAGE_SIZE),
                page.hasPrevious, page.hasNext, onPrevious, onNext,
            )
        }
    }
}

@Composable
private fun SourceContents(page: SourcePage, pageIndex: Long, onPrevious: () -> Unit, onNext: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        if (page.binary || page.truncated) {
            val notice = when {
                !page.binary -> R.string.legacy_text_preview
                page.truncated -> R.string.legacy_binary_excerpt
                else -> R.string.legacy_binary_preview
            }
            Text(
                stringResource(notice),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val codeStyle = MaterialTheme.typography.bodyMedium.copy(
            fontFamily = FontFamily.Monospace,
            textDirection = TextDirection.Ltr,
        )
        SelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
                items(page.lines) { line ->
                    Text(line, style = codeStyle, softWrap = true)
                }
            }
        }
        if (pageIndex > 0 || page.hasNext) {
            PageControls(
                stringResource(R.string.result_source_paging, pageIndex + 1),
                pageIndex > 0, page.hasNext, onPrevious, onNext,
            )
        }
    }
}

@Composable
private fun PageControls(
    description: String,
    hasPrevious: Boolean,
    hasNext: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(description, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onPrevious, enabled = hasPrevious) {
                Text(stringResource(R.string.result_previous_page))
            }
            TextButton(onClick = onNext, enabled = hasNext) {
                Text(stringResource(R.string.result_next_page))
            }
        }
    }
}

@Composable
private fun ExportControls(result: DecompileResult, sources: PublishedSources, showAction: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<Int?>(null) }
    var cancellation by remember { mutableStateOf<CancellationSignal?>(null) }
    var cancelling by remember { mutableStateOf(false) }
    val createZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        pickerOpen = false
        if (uri == null) {
            message = R.string.result_export_cancelled
        } else {
            val signal = CancellationSignal()
            cancellation = signal
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    message = when (exportResultZip(context.contentResolver, uri, sources, result.fileCount, signal)) {
                        ZipExportOutcome.SAVED -> R.string.result_export_saved
                        ZipExportOutcome.CANCELLED -> R.string.result_export_cancelled
                        ZipExportOutcome.CANCELLED_WITH_DOCUMENT -> R.string.result_export_cancelled_with_document
                        ZipExportOutcome.FAILED -> R.string.result_export_failed
                        ZipExportOutcome.FAILED_WITH_DOCUMENT -> R.string.result_export_failed_with_document
                    }
                } finally {
                    cancellation = null
                    cancelling = false
                }
            }
        }
    }
    val activeExport = cancellation
    val status = when {
        cancelling -> R.string.result_export_cancelling
        activeExport != null -> R.string.result_export_writing
        else -> message
    }
    if (showAction || activeExport != null || status != null) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            if (activeExport != null) {
                TextButton(
                    enabled = !cancelling,
                    onClick = {
                        cancelling = true
                        scope.launch(Dispatchers.IO) { activeExport.cancel() }
                    },
                ) { Text(stringResource(R.string.result_export_cancel)) }
            } else if (showAction) {
                val baseName = result.inputName.substringBeforeLast('.')
                    .map { if (it in "\\/:*?\"<>|") '_' else it }
                    .joinToString("")
                    .take(60)
                    .trimEnd { it.isHighSurrogate() }
                    .trim()
                    .ifEmpty { stringResource(R.string.result_export_default_name) }
                val filename = stringResource(R.string.result_export_filename, baseName)
                Button(
                    enabled = !pickerOpen,
                    onClick = {
                        pickerOpen = true
                        message = null
                        try {
                            createZip.launch(filename)
                        } catch (_: ActivityNotFoundException) {
                            pickerOpen = false
                            message = R.string.result_export_picker_unavailable
                        } catch (_: SecurityException) {
                            pickerOpen = false
                            message = R.string.result_export_picker_unavailable
                        }
                    },
                ) { Text(stringResource(R.string.result_export)) }
            }
            status?.let {
                Text(
                    stringResource(it),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

internal fun sourceLabel(name: String): String = name.map {
    if (it.isISOControl() || it.category == CharCategory.FORMAT) '\uFFFD' else it
}.joinToString("")

private sealed interface ResultContent<out T> {
    data object Loading : ResultContent<Nothing>
    data object Unavailable : ResultContent<Nothing>
    data class Loaded<T>(val value: T) : ResultContent<T>
}
