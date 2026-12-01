package com.njlabs.showjava.results

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.njlabs.showjava.R
import com.njlabs.showjava.preferences.ReaderPreferences
import com.njlabs.showjava.ui.ShowJavaAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

internal fun TextStyle.sourceTextMetrics(size: Int): TextStyle = copy(
    fontFamily = FontFamily.Monospace,
    fontSize = size.sp,
    lineHeight = (size * 1.48f).sp,
    letterSpacing = 0.sp,
    textGeometricTransform = TextGeometricTransform(scaleX = 0.9f),
    lineBreak = LineBreak.Paragraph,
    textDirection = TextDirection.Ltr,
)

@Composable
internal fun ContinuousSource(
    document: SourceDocument,
    file: String,
    preferences: ReaderPreferences,
    scroll: LazyListState,
    showPosition: Boolean,
    onRetry: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val wrap = preferences.wrapLines && !document.binary
    val numbered = preferences.lineNumbers && !document.binary
    val codeStyle = MaterialTheme.typography.bodyMedium.sourceTextMetrics(preferences.textSize).copy(
        color = if (document.binary) colors.onSurface else Color(0xFFE3E5E6),
    )
    val panel = when {
        document.binary -> colors.surfaceContainer
        dark -> Color(0xFF0B0D0F)
        else -> Color(0xFF1D2226)
    }
    val density = LocalDensity.current
    val gutter = with(density) { (document.lineCount.toString().length * preferences.textSize * 0.58f).sp.toDp() + 5.dp }
    val rowHeight = with(density) { codeStyle.lineHeight.toDp() }
    val indent = gutter + 3.dp
    val numberedStyle = with(density) { codeStyle.copy(textIndent = TextIndent(firstLine = indent.toSp())) }
    val highlighted = !document.binary && file.endsWith(".java", ignoreCase = true) && preferences.syntaxHighlighting
    val cache = remember(document, highlighted) { mutableStateMapOf<Int, List<AnnotatedString>>() }
    var failed by remember(document, highlighted) { mutableStateOf(false) }
    val visibleRows by remember(document, scroll) {
        derivedStateOf {
            val first = scroll.firstVisibleItemIndex.coerceIn(0, document.rowCount - 1)
            val last = (scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first)
                .coerceIn(first, document.rowCount - 1)
            first..last
        }
    }
    LaunchedEffect(document, highlighted, scroll) {
        snapshotFlow { document.pageForRow(visibleRows.first)..document.pageForRow(visibleRows.last) }
            .collectLatest { visible ->
                val lower = (visible.first - 1).coerceAtLeast(0)
                val upper = (visible.last + 1).coerceAtMost(document.pageCount - 1)
                cache.keys.toList().filter { it !in lower..upper }.forEach(cache::remove)
                val wanted = visible.toList() + listOf(lower, upper)
                try {
                    for (page in wanted) {
                        if (page in cache) continue
                        cache[page] = withContext(Dispatchers.IO) {
                            val context = currentCoroutineContext()
                            val lines = document.readPage(page, context::ensureActive)
                            if (highlighted) highlightJavaSource(lines, ShowJavaAccent, Color(0xFFA9D4FF), Color(0xFF9AA0A5))
                            else lines.map(::AnnotatedString)
                        }
                    }
                } catch (_: IOException) {
                    failed = true
                } catch (_: SecurityException) {
                    failed = true
                }
            }
    }
    if (failed) {
        ResultMessage(R.string.result_unavailable, onRetry = onRetry)
        return
    }

    Column(Modifier.fillMaxSize().background(panel)) {
        if (document.binary || document.truncated) {
            val note = when {
                !document.binary -> R.string.legacy_text_preview
                document.truncated -> R.string.legacy_binary_excerpt
                else -> R.string.legacy_binary_preview
            }
            Column(Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 16.dp, vertical = 8.dp)) {
                if (document.binary) Text(stringResource(R.string.legacy_preview_file, sourceLabel(file)), style = MaterialTheme.typography.labelLarge)
                Text(stringResource(note), style = MaterialTheme.typography.bodySmall)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            SelectionContainer(Modifier.fillMaxSize()) {
                val horizontal = rememberScrollState()
                LazyColumn(
                    modifier = Modifier.fillMaxSize().then(if (wrap) Modifier else Modifier.horizontalScroll(horizontal)),
                    state = scroll,
                    contentPadding = PaddingValues(start = 6.dp, end = 13.dp, top = 8.dp, bottom = if (document.binary) 8.dp else 38.dp),
                ) {
                    items(document.rowCount) { row ->
                        val page = document.pageForRow(row)
                        val line = cache[page]?.getOrNull(row - document.firstRow(page))
                        val startsLine = numbered && document.startsLine(row)
                        Box(Modifier.heightIn(min = rowHeight)) {
                            if (line != null) {
                                Text(
                                    line,
                                    modifier = when {
                                        wrap -> Modifier.fillMaxWidth()
                                        numbered -> Modifier.padding(start = indent)
                                        else -> Modifier
                                    },
                                    style = if (wrap && startsLine) numberedStyle else codeStyle,
                                    softWrap = wrap,
                                )
                            }
                            if (startsLine) {
                                DisableSelection {
                                    Text(
                                        document.lineAt(row).toString(),
                                        modifier = Modifier.width(gutter).padding(end = 5.dp).clearAndSetSemantics {},
                                        style = codeStyle,
                                        color = Color(0xFF90999F),
                                        textAlign = TextAlign.End,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (!document.binary) {
                var dragging by remember(document) { mutableStateOf(false) }
                val first = document.lineAt(visibleRows.first)
                val last = document.lineAt(visibleRows.last)
                val track = (maxHeight - 12.dp).coerceAtLeast(0.dp)
                val thumb = (track * (visibleRows.count().toFloat() / document.rowCount))
                    .coerceAtLeast(if (dragging) 56.dp else 24.dp).coerceAtMost(track)
                val fraction = (visibleRows.first.toFloat() / (document.rowCount - visibleRows.count()).coerceAtLeast(1))
                    .coerceIn(0f, 1f)
                val thumbTop = 6.dp + (track - thumb) * fraction
                if (!document.truncated && (dragging || showPosition)) {
                    SourcePosition(
                        if (dragging) stringResource(R.string.reader_line_position, first)
                        else stringResource(R.string.reader_line_range, first, last, document.lineCount),
                        dragging,
                        if (dragging) Modifier.align(Alignment.TopEnd).offset(y = (thumbTop + thumb / 2 - 16.dp)
                            .coerceIn(0.dp, (maxHeight - 36.dp).coerceAtLeast(0.dp))).padding(end = 22.dp)
                        else Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    )
                }
                if (dragging || scroll.canScrollForward || scroll.canScrollBackward) {
                    val drag = Modifier.pointerInput(document, scroll) {
                        fun move(y: Float) {
                            val fraction = (y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            scroll.requestScrollToItem((fraction * (document.rowCount - 1)).roundToInt())
                        }
                        detectVerticalDragGestures(
                            onDragStart = {
                                dragging = true
                                move(it.y)
                            },
                            onDragEnd = { dragging = false },
                            onDragCancel = { dragging = false },
                        ) { change, _ ->
                            change.consume()
                            move(change.position.y)
                        }
                    }
                    Canvas(Modifier.align(Alignment.CenterEnd).width(22.dp).fillMaxHeight().then(drag)) {
                        val thickness = if (dragging) 7.dp.toPx() else 3.dp.toPx()
                        drawRoundRect(
                            color = if (dragging) ShowJavaAccent else Color.White.copy(alpha = 0.35f),
                            topLeft = Offset(size.width - thickness - 2.dp.toPx(), thumbTop.toPx()),
                            size = Size(thickness, thumb.toPx()),
                            cornerRadius = CornerRadius(thickness / 2),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcePosition(label: String, active: Boolean, modifier: Modifier) {
    Surface(
        modifier = modifier,
        color = if (active) ShowJavaAccent else Color(0xE6414549),
        contentColor = if (active) Color(0xFF3D2A00) else Color(0xFFE3E5E6),
        shape = RoundedCornerShape(20.dp),
    ) {
        Text(label, modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace))
    }
}
