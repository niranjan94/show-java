package com.njlabs.showjava.inspection.ui

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.njlabs.showjava.R
import com.njlabs.showjava.inspection.FindingState
import com.njlabs.showjava.inspection.InspectionArea
import com.njlabs.showjava.inspection.InspectionComparisonCandidate
import com.njlabs.showjava.inspection.InspectionEvidence
import com.njlabs.showjava.inspection.InspectionJson
import com.njlabs.showjava.inspection.InspectionOrigin
import com.njlabs.showjava.inspection.InspectionReport
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

private enum class ReportPage(@StringRes val title: Int, val area: InspectionArea? = null) {
    OVERVIEW(R.string.inspection_overview),
    FINDINGS(R.string.inspection_findings),
    COVERAGE(R.string.inspection_coverage),
    PACKAGE(R.string.inspection_package_and_splits, InspectionArea.PACKAGE),
    PERMISSIONS(R.string.inspection_permissions_and_entry_points, InspectionArea.PERMISSIONS),
    CURRENT_PERMISSIONS(R.string.inspection_current_permissions),
    CONFIGURATION(R.string.inspection_configuration_and_network, InspectionArea.CONFIGURATION),
    BYTECODE(R.string.inspection_bytecode, InspectionArea.BYTECODE),
    EVIDENCE(R.string.inspection_finding),
    FACT(R.string.inspection_fact),
    PART(R.string.inspection_parts),
    COMPARE(R.string.inspection_compare),
    ;

    val isTab: Boolean get() = this == OVERVIEW || this == FINDINGS
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InspectionReportScreen(
    report: InspectionReport,
    origin: InspectionOrigin?,
    onBack: () -> Unit,
    comparisons: List<InspectionComparisonCandidate> = emptyList(),
    loadComparison: suspend (UUID) -> InspectionReport? = { null },
    javaAction: ((InspectionEvidence) -> (() -> Unit)?)? = null,
) {
    val index = remember(report) { ReportIndex(report) }
    var page by rememberSaveable(report.snapshotId) { mutableStateOf(ReportPage.OVERVIEW) }
    var detailParent by rememberSaveable(report.snapshotId) { mutableStateOf(ReportPage.OVERVIEW) }
    var selectedItem by rememberSaveable(report.snapshotId) { mutableStateOf<Int?>(null) }
    var filter by rememberSaveable(report.snapshotId) { mutableStateOf(index.initialFilter) }
    var comparisonId by rememberSaveable(report.snapshotId) { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val stateHolder = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    fun showMessage(@StringRes message: Int) {
        scope.launch { snackbar.showSnackbar(resources.getString(message)) }
    }

    val export = rememberReportExport(report, ::showMessage)
    val stateKey = when (page) {
        ReportPage.FINDINGS -> "findings-${filter.name}"
        ReportPage.COMPARE -> "compare-${comparisonId.orEmpty()}"
        else -> "${page.name}:${selectedItem ?: ""}"
    }
    fun goBack() {
        if (selectedItem != null || page == ReportPage.COMPARE) stateHolder.removeState(stateKey)
        page = when (page) {
            ReportPage.OVERVIEW -> return onBack()
            ReportPage.CURRENT_PERMISSIONS -> ReportPage.PERMISSIONS
            ReportPage.EVIDENCE, ReportPage.FACT, ReportPage.PART -> detailParent
            ReportPage.COMPARE -> if (comparisonId != null) {
                comparisonId = null
                return
            } else {
                detailParent
            }
            else -> ReportPage.OVERVIEW
        }
        selectedItem = null
    }

    fun openDetail(destination: ReportPage, item: Int) {
        detailParent = page
        selectedItem = item
        page = destination
    }

    fun openComparison() {
        detailParent = page
        page = ReportPage.COMPARE
    }

    fun openReference(url: String) {
        val uri = url.toUri()
        if (uri.scheme != "https" || uri.host.isNullOrBlank()) return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            showMessage(R.string.inspection_link_unavailable)
        } catch (_: SecurityException) {
            showMessage(R.string.inspection_link_unavailable)
        }
    }

    BackHandler(onBack = ::goBack)
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = ::goBack) {
                    AppIcon(AppGlyph.BACK, contentDescription = stringResource(R.string.result_back))
                }
                Column(Modifier.weight(1f)) {
                    val title = if (page.isTab) report.displayName else stringResource(page.title)
                    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val reportLabel = stringResource(R.string.inspection_report)
                    ReportSecondary(if (page.isTab) reportLabel else "${report.displayName} · $reportLabel", maxLines = 2)
                }
                if (page.isTab) {
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            AppIcon(AppGlyph.MORE, contentDescription = stringResource(R.string.inspection_report_options))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.inspection_export_json)) },
                                leadingIcon = { AppIcon(AppGlyph.EXPORT) },
                                enabled = export.enabled,
                                onClick = {
                                    menuOpen = false
                                    export.openPicker()
                                },
                            )
                            if (comparisons.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.inspection_compare)) },
                                    leadingIcon = { AppIcon(AppGlyph.HISTORY) },
                                    onClick = {
                                        menuOpen = false
                                        openComparison()
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (export.saving) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    stringResource(R.string.inspection_export_working),
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (page.isTab) {
                PrimaryTabRow(selectedTabIndex = if (page == ReportPage.OVERVIEW) 0 else 1) {
                    listOf(ReportPage.OVERVIEW, ReportPage.FINDINGS).forEach { tab ->
                        Tab(
                            selected = page == tab,
                            onClick = { page = tab },
                            text = { Text(stringResource(tab.title)) },
                        )
                    }
                }
            }
            val activePage = page
            stateHolder.SaveableStateProvider(stateKey) {
                val currentPermissions = if (activePage == ReportPage.CURRENT_PERMISSIONS) {
                    rememberCurrentPermissions(report, origin)
                } else null
                val comparison = if (activePage == ReportPage.COMPARE && comparisonId != null) {
                    rememberComparison(report, comparisonId.orEmpty(), loadComparison)
                } else {
                    null
                }
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    state = rememberLazyListState(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (activePage) {
                        ReportPage.OVERVIEW -> overviewContent(
                            index,
                            openFindings = {
                                filter = index.initialFilter
                                page = ReportPage.FINDINGS
                            },
                            openCoverage = { page = ReportPage.COVERAGE },
                            openComparison = if (comparisons.isEmpty()) null else ::openComparison,
                            openArea = { area -> page = ReportPage.entries.first { it.area == area } },
                        )
                        ReportPage.FINDINGS -> findingsContent(index, filter, { filter = it }) {
                            openDetail(ReportPage.EVIDENCE, it)
                        }
                        ReportPage.COVERAGE -> coverageContent(index) { openDetail(ReportPage.PART, it) }
                        ReportPage.PACKAGE -> packageContent(index, { openDetail(ReportPage.FACT, it) },
                            { openDetail(ReportPage.PART, it) }, ::showMessage)
                        ReportPage.PERMISSIONS, ReportPage.CONFIGURATION, ReportPage.BYTECODE -> {
                            if (activePage == ReportPage.PERMISSIONS) {
                                currentPermissionsLink { page = ReportPage.CURRENT_PERMISSIONS }
                            }
                            areaContent(index, requireNotNull(activePage.area), { openDetail(ReportPage.FACT, it) },
                                { openDetail(ReportPage.EVIDENCE, it) }, ::openReference)
                        }
                        ReportPage.CURRENT_PERMISSIONS -> currentPermissionsContent(currentPermissions, ::showMessage)
                        ReportPage.EVIDENCE -> selectedItem?.let(report.findings::getOrNull)?.let { finding ->
                            evidenceContent(index, finding, ::openReference, javaAction)
                        }
                        ReportPage.FACT -> selectedItem?.let(report.facts::getOrNull)?.let { fact -> factContent(index, fact) }
                        ReportPage.PART -> selectedItem?.let(index.partsByOrdinal::get)?.let { part -> partContent(part) }
                        ReportPage.COMPARE -> comparisonContent(report, comparisons, comparison) {
                            comparisonId = it.toString()
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).widthIn(max = 640.dp))
    }
}

private class ReportExport(val saving: Boolean, val enabled: Boolean, val openPicker: () -> Unit)

@Composable
private fun rememberReportExport(report: InspectionReport, showMessage: (Int) -> Unit): ReportExport {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val baseName = report.packageName?.takeIf { it.matches(Regex("[a-zA-Z0-9_.]{1,120}")) } ?: "apk"
    val createJson = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        pickerOpen = false
        if (uri != null) {
            saving = true
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    showMessage(writeReport(context.contentResolver, uri, report))
                } finally {
                    saving = false
                }
            }
        }
    }
    return ReportExport(saving, !saving && !pickerOpen) {
        pickerOpen = true
        try {
            createJson.launch("$baseName-inspection.json")
        } catch (_: ActivityNotFoundException) {
            pickerOpen = false
            showMessage(R.string.inspection_export_picker_unavailable)
        } catch (_: SecurityException) {
            pickerOpen = false
            showMessage(R.string.inspection_export_picker_unavailable)
        }
    }
}

private suspend fun writeReport(resolver: ContentResolver, uri: Uri, report: InspectionReport): Int {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) {
        return R.string.inspection_export_failed
    }
    var saved = false
    try {
        withContext(Dispatchers.IO) {
            val bytes = InspectionJson.encode(report)
            val context = currentCoroutineContext()
            context.ensureActive()
            val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("Report destination is unavailable")
            output.use {
                for (offset in bytes.indices step 64 * 1024) {
                    context.ensureActive()
                    it.write(bytes, offset, (bytes.size - offset).coerceAtMost(64 * 1024))
                }
            }
            saved = true
        }
        return R.string.inspection_export_saved
    } catch (error: CancellationException) {
        if (!saved) discardReport(resolver, uri)
        throw error
    } catch (_: IOException) {
    } catch (_: RuntimeException) {
    }
    return if (discardReport(resolver, uri)) R.string.inspection_export_failed else R.string.inspection_export_partial
}

private suspend fun discardReport(resolver: ContentResolver, uri: Uri): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }
