package com.njlabs.showjava.results

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.CancellationSignal
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.njlabs.showjava.R
import com.njlabs.showjava.jobs.DecompileResult
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import com.njlabs.showjava.ui.ShowJavaAccent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.DirectoryIteratorException

@Composable
internal fun ResultScreen(
    result: DecompileResult,
    onBack: () -> Unit,
    readerPreferences: ReaderPreferences = ReaderPreferences(),
    onWrapLinesChange: ((Boolean) -> Unit)? = null,
    startExport: Boolean = false,
    onViewerSettings: (() -> Unit)? = null,
    initialSource: String? = null,
) {
    val context = LocalContext.current
    val application = context.applicationContext
    val sources = remember(application, result.id) {
        PublishedSources({ application.noBackupFilesDir }, result.id)
    }
    key(result.id) {
        val count = pluralStringResource(R.plurals.reader_java_file_count, result.fileCount, result.fileCount)
        val engine = result.engine?.let { stringResource(it.label) }
        val subtitle = listOfNotNull(count, engine).joinToString(" · ")
        val expandedSubtitle = result.sourceBytes?.let {
            stringResource(R.string.reader_result_metadata, subtitle, Formatter.formatShortFileSize(context, it))
        } ?: subtitle
        val export = rememberResultExport(result, sources, startExport)
        ResultBrowser(
            resultName = result.inputName,
            sources = sources,
            onBack = onBack,
            readerPreferences = readerPreferences,
            onWrapLinesChange = onWrapLinesChange,
            subtitle = subtitle,
            expandedSubtitle = expandedSubtitle,
            onViewerSettings = onViewerSettings,
            initialSource = initialSource,
            exporting = export.active,
            exportMessage = export.message,
            toolbarAction = { expanded -> ExportButton(export, expanded) },
            exportProgress = { ExportProgress(export) },
            exportPanel = { ExportStatus(export) },
        )
    }
}

@Composable
internal fun ResultBrowser(
    resultName: String,
    sources: BrowseSources,
    onBack: () -> Unit,
    readerPreferences: ReaderPreferences = ReaderPreferences(),
    onWrapLinesChange: ((Boolean) -> Unit)? = null,
    onViewerSettings: (() -> Unit)? = null,
    subtitle: String? = null,
    expandedSubtitle: String? = subtitle,
    exporting: Boolean = false,
    @StringRes exportMessage: Int? = null,
    initialSource: String? = null,
    toolbarAction: @Composable (Boolean) -> Unit = {},
    exportProgress: @Composable () -> Unit = {},
    exportPanel: @Composable () -> Unit = {},
) {
    var directory by rememberSaveable { mutableStateOf(initialSource?.substringBeforeLast('/', "").orEmpty()) }
    var directoryAnchor by rememberSaveable { mutableStateOf<String?>(null) }
    var previousDirectoryPage by rememberSaveable { mutableStateOf(false) }
    var directoryPage by rememberSaveable { mutableIntStateOf(1) }
    var totalDirectoryPages by rememberSaveable { mutableStateOf<Int?>(null) }
    var openFile by rememberSaveable { mutableStateOf(initialSource?.substringAfterLast('/')) }
    var reloadSource by remember { mutableIntStateOf(0) }
    fun changeDirectory(path: String) {
        directory = path
        directoryAnchor = null
        previousDirectoryPage = false
        directoryPage = 1
        totalDirectoryPages = null
    }
    val goBack: () -> Unit = {
        when {
            openFile != null && initialSource != null -> onBack()
            openFile != null -> openFile = null
            directory.isNotEmpty() -> changeDirectory(directory.substringBeforeLast('/', ""))
            else -> onBack()
        }
    }
    BackHandler(onBack = goBack)

    val location = directory
    val anchor = directoryAnchor
    val backwards = previousDirectoryPage
    val file = openFile
    val directoryScroll = key(location, anchor, backwards) { rememberLazyListState() }
    val sourceScroll = key(location, file) { rememberLazyListState() }
    val content = if (file == null) null else key(location, file, reloadSource) {
        rememberResultContent(sources) { openSource(location, file, it) }
    }
    val document = (content as? ResultContent.Loaded)?.value
    val colors = MaterialTheme.colorScheme
    val snackbar = remember { SnackbarHostState() }
    val message = exportMessage?.let { stringResource(it) }
    LaunchedEffect(message) {
        if (message != null) snackbar.showSnackbar(message)
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()) {
        val expanded = maxWidth >= 840.dp
        val showDirectory = expanded || file == null
        val directoryWidth = (maxWidth * 0.2475f).coerceIn(216.dp, 360.dp)
        val parent = location.substringBeforeLast('/', "")
        val parentEntries = if (expanded && file != null && location.isNotEmpty()) {
            val result = key(parent) { rememberResultContent(sources) { readDirectory(parent, null, false, it) } }
            (result as? ResultContent.Loaded)?.value?.entries.orEmpty()
        } else {
            emptyList()
        }
        val branch = location.substringAfterLast('/').takeIf { name ->
            parentEntries.any { it.directory && it.name == name }
        }
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = if (file == null) 64.dp else 56.dp)
                    .padding(start = 4.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = goBack) {
                    AppIcon(AppGlyph.BACK, contentDescription = stringResource(R.string.result_back))
                }
                val showFileTitle = file != null && !expanded
                val secondary = when {
                    showFileTitle -> location.ifEmpty { resultName }
                    expanded -> expandedSubtitle
                    else -> subtitle
                }
                Column(Modifier.weight(1f).padding(end = 4.dp)) {
                    Text(
                        sourceLabel(if (showFileTitle) checkNotNull(file) else resultName),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 18.sp, fontWeight = FontWeight.Normal,
                        ),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (secondary != null) {
                        Text(
                            sourceLabel(secondary),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = if (showFileTitle) 11.sp else 13.sp,
                                fontFamily = if (showFileTitle) FontFamily.Monospace else FontFamily.Default,
                            ),
                            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (expanded && file != null) {
                    Text(
                        sourceLabel(listOf(location.substringAfterLast('/'), file).filter { it.isNotEmpty() }.joinToString(" / ")),
                        modifier = Modifier.widthIn(max = 230.dp).padding(end = 6.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.StartEllipsis,
                    )
                }
                if (file != null && onWrapLinesChange != null && document?.binary != true) {
                    SourceWrapToggle(readerPreferences.wrapLines, onWrapLinesChange)
                }
                toolbarAction(expanded)
                if (file != null) {
                    SourceActions(file, document, sourceScroll, snackbar, onViewerSettings, exporting)
                }
            }
            exportProgress()
            if (!expanded && file == null) {
                ReaderDirectoryPath(location, onBack = goBack.takeIf { location.isNotEmpty() })
            } else if (!exporting) {
                HorizontalDivider(color = colors.outlineVariant)
            }
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (showDirectory) {
                    val pane = if (expanded) Modifier.width(directoryWidth) else Modifier.weight(1f)
                    Column(pane.fillMaxHeight()) {
                        if (expanded) {
                            ReaderDirectoryPath(if (branch == null) location else parent, expanded = true, onBack = {
                                openFile = null
                                changeDirectory(parent)
                            }.takeIf { location.isNotEmpty() })
                        }
                        key(location, anchor, backwards) {
                            ResultPage(sources, load = { readDirectory(location, anchor, backwards, it) }) { page ->
                                DirectoryContents(
                                    page, directoryScroll, selectedFile = file, expanded = expanded,
                                    pageIndex = directoryPage, totalPages = page.totalPages ?: totalDirectoryPages,
                                    branch = branch, parentEntries = parentEntries,
                                    onOpen = { entry, sibling ->
                                        val base = if (sibling) parent else location
                                        if (entry.directory) {
                                            openFile = null
                                            changeDirectory(if (base.isEmpty()) entry.name else "$base/${entry.name}")
                                        } else {
                                            if (sibling) changeDirectory(parent)
                                            openFile = entry.name
                                        }
                                    },
                                    onPrevious = {
                                        directoryAnchor = page.entries.first().pageKey
                                        previousDirectoryPage = true
                                        directoryPage = (directoryPage - 1).coerceAtLeast(1)
                                    },
                                    onNext = {
                                        totalDirectoryPages = page.totalPages ?: totalDirectoryPages
                                        directoryAnchor = page.entries.last().pageKey
                                        previousDirectoryPage = false
                                        directoryPage++
                                    },
                                )
                            }
                        }
                    }
                }
                if (expanded) VerticalDivider(Modifier.fillMaxHeight(), color = colors.outlineVariant)
                if (file != null || expanded) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        when (content) {
                            is ResultContent.Loaded -> key(location, file, reloadSource) {
                                ContinuousSource(
                                    content.value, checkNotNull(file), readerPreferences, sourceScroll,
                                    showPosition = !exporting,
                                ) { reloadSource++ }
                            }
                            ResultContent.Loading -> ResultMessage(R.string.result_loading, loading = true)
                            ResultContent.Unavailable -> ResultMessage(R.string.result_unavailable, onRetry = { reloadSource++ })
                            null -> ResultMessage(R.string.result_select_file)
                        }
                    }
                }
            }
            exportPanel()
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 80.dp))
    }
}

@Composable
private fun ReaderDirectoryPath(directory: String, onBack: (() -> Unit)?, expanded: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val click = if (onBack != null) Modifier.clip(shape).clickable(role = Role.Button, onClick = onBack) else Modifier
    val path = if (expanded) directory else directory.replace("/", " / ")
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).then(click),
        color = if (expanded) Color.Transparent else colors.surfaceContainer,
        contentColor = colors.onSurfaceVariant,
        shape = shape,
    ) {
        Row(
            Modifier.heightIn(min = 44.dp).padding(horizontal = if (expanded) 4.dp else 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(AppGlyph.FOLDER, Modifier.size(18.dp), tint = if (expanded) ShowJavaAccent else colors.onSurfaceVariant)
            Text(
                sourceLabel(path.ifEmpty { stringResource(R.string.reader_files) }),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                maxLines = 1, overflow = TextOverflow.StartEllipsis,
            )
        }
    }
}

@Composable
internal fun SourceWrapToggle(wrapped: Boolean, onWrapLinesChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    IconToggleButton(wrapped, onCheckedChange = onWrapLinesChange) {
        Box(
            Modifier.size(40.dp).background(
                if (wrapped) colors.secondaryContainer else Color.Transparent, CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                AppGlyph.WRAP, Modifier.size(21.dp),
                contentDescription = stringResource(R.string.reader_wrap_lines),
                tint = if (wrapped) colors.onSecondaryContainer else colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun SourceActions(
    file: String,
    document: SourceDocument?,
    scroll: LazyListState,
    snackbar: SnackbarHostState,
    onViewerSettings: (() -> Unit)?,
    exporting: Boolean,
    @StringRes copyLabel: Int = R.string.reader_copy_file,
    @StringRes copiedLabel: Int = R.string.reader_copied,
) {
    var menuOpen by rememberSaveable(file) { mutableStateOf(false) }
    var lineDialog by rememberSaveable(file) { mutableStateOf(false) }
    var input by rememberSaveable(file) { mutableStateOf("") }
    var copying by remember(file) { mutableStateOf(false) }
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    Box {
        IconButton(onClick = { menuOpen = true }) {
            AppIcon(AppGlyph.MORE, contentDescription = stringResource(R.string.reader_actions))
        }
        DropdownMenu(
            expanded = menuOpen, onDismissRequest = { menuOpen = false },
            modifier = Modifier.widthIn(min = 220.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.reader_go_to_line)) },
                leadingIcon = { AppIcon(AppGlyph.CODE) },
                enabled = document != null && !document.binary,
                onClick = {
                    menuOpen = false
                    if (document != null) {
                        input = document.lineAt(scroll.firstVisibleItemIndex.coerceIn(0, document.rowCount - 1)).toString()
                        lineDialog = true
                    }
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(copyLabel)) },
                leadingIcon = { AppIcon(AppGlyph.FILE) },
                enabled = document?.canCopy == true && !copying,
                onClick = {
                    menuOpen = false
                    if (document != null) {
                        copying = true
                        scope.launch {
                            val message = try {
                                val text = withContext(Dispatchers.IO) {
                                    val active = currentCoroutineContext()
                                    document.copyText(active::ensureActive)
                                }
                                if (text == null) {
                                    R.string.reader_copy_limit
                                } else {
                                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                                    if (clipboard == null) R.string.reader_copy_failed
                                    else {
                                        clipboard.setPrimaryClip(ClipData.newPlainText(sourceLabel(file), text))
                                        if (Build.VERSION.SDK_INT < 33) copiedLabel else null
                                    }
                                }
                            } catch (_: IOException) {
                                R.string.reader_copy_failed
                            } catch (_: SecurityException) {
                                R.string.reader_copy_failed
                            } finally {
                                copying = false
                            }
                            if (message != null) snackbar.showSnackbar(resources.getString(message))
                        }
                    }
                },
            )
            if (onViewerSettings != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.reader_viewer_settings)) },
                    leadingIcon = { AppIcon(AppGlyph.CONTRAST) },
                    enabled = !exporting,
                    onClick = { menuOpen = false; onViewerSettings() },
                )
            }
        }
    }

    if (lineDialog && document != null && !document.binary) {
        val line = input.toLongOrNull()?.takeIf { it in 1..document.lineCount }
        val navigate: () -> Unit = {
            if (line != null) {
                scroll.requestScrollToItem(document.rowForLine(line))
                lineDialog = false
            }
        }
        AlertDialog(
            onDismissRequest = { lineDialog = false },
            title = { Text(stringResource(R.string.reader_go_to_line)) },
            text = {
                OutlinedTextField(
                    value = input, onValueChange = { input = it.filter { digit -> digit in '0'..'9' }.take(10) },
                    label = { Text(stringResource(R.string.reader_line_number)) },
                    supportingText = { Text(stringResource(R.string.reader_line_bounds, document.lineCount)) },
                    singleLine = true, isError = input.isNotEmpty() && line == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { navigate() }),
                )
            },
            confirmButton = { TextButton(onClick = navigate, enabled = line != null) { Text(stringResource(R.string.reader_go)) } },
            dismissButton = { TextButton(onClick = { lineDialog = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@Composable
private fun <T> ResultPage(
    sources: BrowseSources,
    load: BrowseSources.(checkActive: () -> Unit) -> T,
    content: @Composable (T) -> Unit,
) {
    var reload by remember(sources) { mutableIntStateOf(0) }
    val state = key(reload) { rememberResultContent(sources, load) }
    when (val page = state) {
        ResultContent.Loading -> ResultMessage(R.string.result_loading, loading = true)
        ResultContent.Unavailable -> ResultMessage(R.string.result_unavailable, onRetry = { reload++ })
        is ResultContent.Loaded -> content(page.value)
    }
}

@Composable
private fun <T> rememberResultContent(sources: BrowseSources, load: BrowseSources.(checkActive: () -> Unit) -> T): ResultContent<T> {
    val state by produceState<ResultContent<T>>(ResultContent.Loading, sources) {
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
    return state
}

@Composable
internal fun ResultMessage(@StringRes message: Int, loading: Boolean = false, onRetry: (() -> Unit)? = null) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(32.dp), color = ShowJavaAccent)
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
    expanded: Boolean,
    pageIndex: Int,
    totalPages: Int?,
    branch: String?,
    parentEntries: List<SourceEntry>,
    onOpen: (SourceEntry, Boolean) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    if (page.entries.isEmpty()) {
        ResultMessage(R.string.result_empty_folder)
        return
    }
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val rows = remember(page, parentEntries, branch) {
        val children = page.entries.map { DirectoryRow(it, false) }
        if (branch == null) children else buildList {
            for (entry in parentEntries) {
                add(DirectoryRow(entry, true))
                if (entry.directory && entry.name == branch) addAll(children)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = scroll,
            contentPadding = PaddingValues(horizontal = if (expanded) 12.dp else 0.dp),
        ) {
            itemsIndexed(rows, key = { _, row -> "${row.sibling}:${row.entry.name}" }) { index, row ->
                val entry = row.entry
                val selected = !row.sibling && !entry.directory && entry.name == selectedFile
                val openEntry = if (entry.directory) {
                    val folderLabel = stringResource(R.string.result_folder)
                    Modifier.clickable(role = Role.Button) { onOpen(entry, row.sibling) }
                        .semantics { stateDescription = folderLabel }
                } else {
                    Modifier.selectable(selected, role = Role.Button, onClick = { onOpen(entry, row.sibling) })
                }
                val highlight = if (selected) {
                    Modifier.clip(RoundedCornerShape(24.dp)).background(colors.secondaryContainer)
                } else {
                    Modifier
                }
                val foreground = if (selected) colors.onSecondaryContainer else colors.onSurface
                if (!expanded && index > 0) HorizontalDivider(color = colors.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = if (expanded) 44.dp else 56.dp)
                        .then(highlight).then(openEntry).padding(
                            start = if (!expanded) 24.dp else if (branch != null && !row.sibling) 28.dp else 12.dp,
                            end = if (expanded) 12.dp else 24.dp, top = 6.dp, bottom = 6.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (expanded) 12.dp else 16.dp),
                ) {
                    AppIcon(
                        if (entry.directory) AppGlyph.FOLDER else AppGlyph.FILE,
                        modifier = Modifier.size(20.dp),
                        tint = if (entry.directory) ShowJavaAccent else foreground,
                    )
                    Text(
                        sourceLabel(entry.name),
                        modifier = Modifier.weight(1f),
                        color = foreground,
                        style = if (expanded) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val details = entry.folderFiles?.let {
                        if (expanded) it.toString() else pluralStringResource(R.plurals.history_file_count, it, it)
                    }
                        ?: entry.bytes?.let { Formatter.formatShortFileSize(context, it) }
                    if (details != null) {
                        Text(
                            details,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                            color = if (selected) foreground else colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (page.hasPrevious || page.hasNext) {
            PageControls(
                position = pageIndex.toLong(),
                total = totalPages?.toLong(),
                hasPrevious = page.hasPrevious,
                hasNext = page.hasNext,
                onPrevious = onPrevious,
                onNext = onNext,
                expanded = expanded,
            )
        }
    }
}

private data class DirectoryRow(val entry: SourceEntry, val sibling: Boolean)

@Composable
private fun PageControls(
    position: Long,
    total: Long?,
    hasPrevious: Boolean,
    hasNext: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    expanded: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().background(if (expanded) Color.Transparent else colors.surfaceContainer)
            .heightIn(min = if (expanded) 56.dp else 72.dp).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onPrevious,
            enabled = hasPrevious,
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 6.dp),
        ) {
            Text(stringResource(R.string.result_previous_page), textAlign = TextAlign.Center)
        }
        Text(
            if (total == null) stringResource(R.string.reader_page, position)
            else stringResource(R.string.reader_page_count, position, total),
            modifier = Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            color = colors.onSurfaceVariant,
        )
        Button(
            onClick = onNext,
            enabled = hasNext,
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 14.dp),
        ) {
            Text(stringResource(R.string.result_next_page), textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun rememberResultExport(result: DecompileResult, sources: PublishedSources, startExport: Boolean): ResultExport {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var initialPickerLaunched by rememberSaveable { mutableStateOf(false) }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    var cancellation by remember { mutableStateOf<CancellationSignal?>(null) }
    var cancelling by remember { mutableStateOf(false) }
    var writtenFiles by remember { mutableIntStateOf(0) }
    val baseName = result.inputName.substringBeforeLast('.')
        .map { if (it in "\\/:*?\"<>|") '_' else it }
        .joinToString("")
        .take(60)
        .trimEnd { it.isHighSurrogate() }
        .trim()
        .ifEmpty { stringResource(R.string.result_export_default_name) }
    val filename = stringResource(R.string.result_export_filename, baseName)
    val createZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        pickerOpen = false
        if (uri == null) {
            message = R.string.result_export_cancelled
        } else {
            val signal = CancellationSignal()
            cancellation = signal
            writtenFiles = 0
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var written = 0
                val updateInterval = (result.fileCount - 1).coerceAtLeast(0) / 100 + 1
                try {
                    val outcome = exportResultZip(context.contentResolver, uri, sources, signal) {
                        written++
                        if (written == result.fileCount || written % updateInterval == 0) {
                            writtenFiles = written
                        }
                    }
                    message = when (outcome) {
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
    fun openPicker() {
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
    }
    LaunchedEffect(startExport) {
        if (startExport && !initialPickerLaunched) {
            initialPickerLaunched = true
            if (!pickerOpen && cancellation == null) openPicker()
        }
    }
    val active = cancellation
    return ResultExport(
        message = message,
        pickerEnabled = !pickerOpen && active == null,
        active = active != null,
        cancelling = cancelling,
        written = writtenFiles,
        expected = result.fileCount,
        openPicker = ::openPicker,
        cancel = {
            if (active != null) {
                cancelling = true
                scope.launch(Dispatchers.IO) { active.cancel() }
            }
        },
    )
}

@Composable
private fun ExportButton(export: ResultExport, expanded: Boolean) {
    val label = stringResource(R.string.result_export)
    if (expanded) {
        Button(
            onClick = export.openPicker,
            enabled = export.pickerEnabled,
            modifier = Modifier.semantics { contentDescription = label },
            contentPadding = PaddingValues(horizontal = 16.dp),
        ) {
            if (export.active) AppIcon(AppGlyph.EXPORT, Modifier.size(18.dp), tint = ShowJavaAccent)
            else AppIcon(AppGlyph.EXPORT, Modifier.size(18.dp))
            Text(stringResource(R.string.reader_export_zip), Modifier.padding(start = 8.dp))
        }
    } else {
        IconButton(onClick = export.openPicker, enabled = export.pickerEnabled) {
            AppIcon(
                AppGlyph.EXPORT,
                contentDescription = label,
                tint = when {
                    export.active -> ShowJavaAccent
                    export.pickerEnabled -> MaterialTheme.colorScheme.onSurface
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun ExportProgress(export: ResultExport) {
    if (!export.active) return
    LinearProgressIndicator(
        progress = { (export.written.toFloat() / export.expected.coerceAtLeast(1)).coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().heightIn(max = 3.dp),
        color = ShowJavaAccent,
        trackColor = MaterialTheme.colorScheme.outlineVariant,
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

@Composable
private fun ExportStatus(export: ResultExport) {
    if (!export.active) return
    val colors = MaterialTheme.colorScheme
    val percent = (export.written * 100L / export.expected.coerceAtLeast(1)).coerceIn(0L, 100L)
    Row(
        modifier = Modifier.fillMaxWidth().background(colors.surfaceContainer)
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                if (export.cancelling) stringResource(R.string.result_export_cancelling)
                else stringResource(R.string.result_export_progress, percent),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                stringResource(R.string.result_export_keep_open, export.written, export.expected),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val cancel = stringResource(R.string.result_export_cancel)
        TextButton(
            onClick = export.cancel,
            enabled = !export.cancelling,
            modifier = Modifier.semantics { contentDescription = cancel },
        ) {
            Text(stringResource(android.R.string.cancel))
        }
    }
}

private data class ResultExport(
    @StringRes val message: Int?,
    val pickerEnabled: Boolean,
    val active: Boolean,
    val cancelling: Boolean,
    val written: Int,
    val expected: Int,
    val openPicker: () -> Unit,
    val cancel: () -> Unit,
)

internal fun sourceLabel(name: String): String = name.map {
    if (it.isISOControl() || it.category == CharCategory.FORMAT) '\uFFFD' else it
}.joinToString("")

private sealed interface ResultContent<out T> {
    data object Loading : ResultContent<Nothing>
    data object Unavailable : ResultContent<Nothing>
    data class Loaded<T>(val value: T) : ResultContent<T>
}
