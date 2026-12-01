package com.njlabs.showjava.preferences

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.njlabs.showjava.JobUiState
import com.njlabs.showjava.R
import com.njlabs.showjava.jobs.DecompileService
import com.njlabs.showjava.jobs.JobEngine
import com.njlabs.showjava.jobs.OLDER_RESULTS_LIMIT_BYTES
import com.njlabs.showjava.jobs.RESULT_HISTORY_LIMIT
import com.njlabs.showjava.results.highlightJavaSource
import com.njlabs.showjava.results.sourceTextMetrics
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import com.njlabs.showjava.ui.ShowJavaAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.NumberFormat

private enum class SettingsPage(@StringRes val title: Int, val icon: AppGlyph = AppGlyph.FILE) {
    OVERVIEW(R.string.settings_title),
    APPEARANCE(R.string.theme_title, AppGlyph.CONTRAST),
    READER(R.string.settings_source_viewer, AppGlyph.CODE),
    DECOMPILATION(R.string.settings_decompilation, AppGlyph.CHIP),
    STORAGE(R.string.settings_apps_and_storage, AppGlyph.DATABASE),
    ABOUT(R.string.settings_about, AppGlyph.INFO),
    PRIVACY(R.string.privacy_policy),
    LICENSES(R.string.settings_licenses),
}

private val settingsSections = listOf(
    SettingsPage.APPEARANCE,
    SettingsPage.READER,
    SettingsPage.DECOMPILATION,
    SettingsPage.STORAGE,
    SettingsPage.ABOUT,
)

private enum class LicenseDocument(
    @StringRes val title: Int,
    val path: String,
    val asset: Boolean = true,
) {
    NOTICES(R.string.settings_license_notices, "licenses/NOTICE.txt"),
    SHOW_JAVA(R.string.app_name, "licenses/Show-Java-GPL-3.0.txt"),
    CFR(R.string.engine_cfr, "META-INF/LICENSE-cfr.txt", false),
    JADX(R.string.engine_jadx, "licenses/JADX-Apache-2.0.txt"),
    JADX_NOTICES(R.string.settings_license_jadx_notice, "licenses/JADX-NOTICE.txt"),
    SMALI(R.string.settings_license_smali, "licenses/Smali-LICENSE.txt"),
    HERMES(R.string.settings_license_hermes, "licenses/Hermes-MIT.txt"),
    ZDTUN(R.string.observation_license, "licenses/Zdtun-LGPL-3.0.txt"),
    VINEFLOWER(R.string.engine_vineflower, "META-INF/LICENSE-vineflower.txt", false),
    VINEFLOWER_NOTICES(R.string.settings_license_vineflower_notice, "META-INF/NOTICE-vineflower.txt", false),
    DEX2JAR_NOTICES(R.string.settings_license_dex2jar_notice, "licenses/Dex2jar-NOTICE.txt"),
    ASM(R.string.settings_license_asm, "licenses/ASM-LICENSE.txt"),
    SLF4J(R.string.settings_license_slf4j, "licenses/SLF4J.txt"),
    DESUGAR(R.string.settings_license_desugar, "licenses/Desugar-JDK-Libs-2.1.5.txt"),
    DESUGAR_ASSEMBLY(R.string.settings_license_desugar_assembly, "licenses/Desugar-JDK-Libs-Assembly-Exception.txt"),
    DESUGAR_INFO(R.string.settings_license_desugar_info, "licenses/Desugar-JDK-Libs-Additional-License-Info.txt"),
    DATASTORE(R.string.settings_license_datastore, "META-INF/androidx/datastore/datastore-preferences-external-protobuf/LICENSE.txt", false),
}

@Composable
internal fun SettingsScreen(
    viewModel: PreferencesViewModel,
    jobs: JobUiState,
    onBack: () -> Unit,
    onHistory: () -> Unit,
    onLegacyHistory: () -> Unit,
    startInReader: Boolean = false,
) {
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val writeFailed by viewModel.writeFailed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var page by rememberSaveable { mutableStateOf(if (startInReader) SettingsPage.READER else SettingsPage.OVERVIEW) }
    var document by rememberSaveable { mutableStateOf<LicenseDocument?>(null) }
    var externalFailed by rememberSaveable { mutableStateOf(false) }

    fun navigate(destination: SettingsPage) {
        externalFailed = false
        document = null
        page = destination
    }

    fun back() {
        when {
            startInReader -> onBack()
            document != null -> document = null
            page == SettingsPage.PRIVACY || page == SettingsPage.LICENSES -> navigate(SettingsPage.ABOUT)
            page != SettingsPage.OVERVIEW -> navigate(SettingsPage.OVERVIEW)
            else -> onBack()
        }
    }

    BackHandler(enabled = page != SettingsPage.OVERVIEW || document != null, onBack = ::back)
    LifecycleResumeEffect(context) {
        if (context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true) {
            DecompileService.refreshNotification(context)
        }
        onPauseOrDispose {}
    }
    val contactSupport = {
        externalFailed = !openSettingsIntent(
            context,
            Intent(Intent.ACTION_VIEW, "https://github.com/niranjan94/show-java/issues".toUri()),
        )
    }
    val openNotifications = {
        externalFailed = !openSettingsIntent(
            context,
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
    }

    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        val expanded = maxWidth >= 840.dp
        val sidePreview = maxWidth >= 1120.dp
        val activePage = if (expanded && page == SettingsPage.OVERVIEW) SettingsPage.READER else page
        val detailTitle = document?.title ?: activePage.title
        val sidebarWidth = (maxWidth * 0.28125f).coerceIn(236.dp, 440.dp)
        val details: @Composable (Modifier) -> Unit = { modifier ->
            key(activePage, document) {
                SettingsPanel(modifier, if (sidePreview) 48.dp else 16.dp) {
                    if (expanded && !(activePage == SettingsPage.READER && sidePreview)) SettingsDetailHeading(detailTitle)
                    when (activePage) {
                        SettingsPage.OVERVIEW -> SettingsOverview(preferences, jobs, viewModel::setTheme, ::navigate)
                        SettingsPage.APPEARANCE -> ThemeSettings(preferences.theme, viewModel::setTheme)
                        SettingsPage.READER -> ReaderSettings(preferences.reader, viewModel, sidePreview)
                        SettingsPage.DECOMPILATION -> DecompilationSettings(preferences, viewModel, openNotifications)
                        SettingsPage.STORAGE -> StorageSettings(
                            preferences.showSystemApps, viewModel::setShowSystemApps, onHistory, onLegacyHistory,
                        )
                        SettingsPage.ABOUT -> AboutSettings(::navigate, contactSupport)
                        SettingsPage.PRIVACY -> SettingsDocument("privacy-policy.txt", hideHeading = true)
                        SettingsPage.LICENSES -> {
                            val selected = document
                            if (selected == null) LicensesList { document = it }
                            else SettingsDocument(selected.path, selected.asset)
                        }
                    }
                }
            }
        }
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            SettingsHeader(if (expanded) R.string.settings_title else detailTitle, ::back)
            if (writeFailed || externalFailed) {
                Text(
                    stringResource(if (writeFailed) R.string.preferences_save_failed else R.string.settings_external_unavailable),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (expanded) {
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    val selected = when (activePage) {
                        SettingsPage.PRIVACY, SettingsPage.LICENSES -> SettingsPage.ABOUT
                        else -> activePage
                    }
                    if (!startInReader) {
                        SettingsSidebar(Modifier.width(sidebarWidth).fillMaxHeight(), selected) {
                            if (it != activePage) navigate(it)
                        }
                        VerticalDivider(Modifier.fillMaxHeight(), color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    details(Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                details(Modifier.widthIn(max = 560.dp).fillMaxWidth().weight(1f))
            }
        }
    }
}

@Composable
private fun SettingsHeader(@StringRes title: Int, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            AppIcon(AppGlyph.BACK, Modifier.size(24.dp), stringResource(R.string.result_back))
        }
        Text(
            stringResource(title),
            modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge.copy(fontSize = 22.sp, fontWeight = FontWeight.Normal),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SettingsPanel(
    modifier: Modifier,
    horizontalPadding: Dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = horizontalPadding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun SettingsSidebar(modifier: Modifier, selected: SettingsPage, onClick: (SettingsPage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (section in settingsSections) {
            val active = selected == section
            val shape = RoundedCornerShape(28.dp)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape)
                    .background(if (active) colors.secondaryContainer else Color.Transparent)
                    .selectable(active, role = Role.Tab) { onClick(section) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val color = if (active) colors.onSecondaryContainer else colors.onSurface
                AppIcon(section.icon, Modifier.size(22.dp), tint = if (active) color else colors.onSurfaceVariant)
                Text(
                    stringResource(section.title),
                    color = color,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun SettingsOverview(
    preferences: PreferencesUiState,
    jobs: JobUiState,
    onThemeChange: (AppTheme) -> Unit,
    onPageChange: (SettingsPage) -> Unit,
) {
    ThemeSettings(preferences.theme, onThemeChange)
    val reader = preferences.reader
    val summaries = mapOf(
        SettingsPage.APPEARANCE to stringResource(preferences.theme.label),
        SettingsPage.READER to stringResource(
            R.string.settings_reader_summary,
            reader.textSize,
            stringResource(if (reader.wrapLines) R.string.settings_wrap_on else R.string.settings_wrap_off),
            stringResource(if (reader.lineNumbers) R.string.settings_line_numbers_on else R.string.settings_line_numbers_off),
        ),
        SettingsPage.DECOMPILATION to stringResource(R.string.settings_jar_summary, stringResource(preferences.defaultJarEngine.label)),
        SettingsPage.STORAGE to storageSummary(jobs),
        SettingsPage.ABOUT to stringResource(R.string.settings_about_summary),
    )
    SettingsCard {
        for ((index, section) in settingsSections.withIndex()) {
            if (index > 0) SettingsDivider()
            SettingsLink(section.title, summaries[section], section.icon, showChevron = false, rowHeight = 72.dp) {
                onPageChange(section)
            }
        }
    }
}

@Composable
private fun storageSummary(jobs: JobUiState): String {
    if (!jobs.available) return stringResource(R.string.settings_apps_and_storage_hint)
    val results = jobs.snapshot.artifacts
    val count = pluralStringResource(R.plurals.settings_result_count, results.size, results.size)
    val olderResults = results.drop(1)
    if (olderResults.any { it.storageBytes == null }) return count
    val locale = LocalConfiguration.current.locales[0]
    val number = remember(locale) { NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 } }
    val mib = 1024.0 * 1024.0
    return stringResource(
        R.string.settings_storage_summary,
        count,
        number.format(olderResults.sumOf { it.storageBytes ?: 0L } / mib),
        number.format(OLDER_RESULTS_LIMIT_BYTES / mib),
    )
}

@Composable
private fun ThemeSettings(theme: AppTheme, onThemeChange: (AppTheme) -> Unit) {
    SegmentedSettings(
        R.string.settings_theme,
        AppTheme.entries,
        theme,
        label = { stringResource(it.label) },
        onSelect = onThemeChange,
    )
}

@Composable
private fun <T> SegmentedSettings(
    @StringRes title: Int,
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), color = colors.surfaceContainer, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsCaption(title)
            val shape = RoundedCornerShape(percent = 50)
            Surface(shape = shape, border = BorderStroke(1.dp, colors.outline), color = colors.surfaceContainer) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()) {
                    for ((index, option) in options.withIndex()) {
                        if (index != 0) VerticalDivider(Modifier.fillMaxHeight(), color = colors.outline)
                        val active = option == selected
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp).fillMaxHeight()
                                .background(if (active) colors.secondaryContainer else Color.Transparent)
                                .selectable(active, role = Role.RadioButton) { onSelect(option) }
                                .padding(horizontal = 5.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label(option),
                                color = if (active) colors.onSecondaryContainer else colors.onSurface,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderSettings(reader: ReaderPreferences, viewModel: PreferencesViewModel, sidePreview: Boolean) {
    if (sidePreview) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsDetailHeading(R.string.settings_source_viewer)
                ReaderControls(reader, viewModel)
            }
            ReaderPreview(reader, Modifier.weight(1f))
        }
    } else {
        ReaderPreview(reader)
        ReaderControls(reader, viewModel)
    }
}

@Composable
private fun SettingsDetailHeading(@StringRes title: Int) {
    Text(
        stringResource(title), modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineSmall.copy(fontSize = 28.sp, fontWeight = FontWeight.Normal),
    )
}

@Composable
private fun ReaderControls(reader: ReaderPreferences, viewModel: PreferencesViewModel) {
    SegmentedSettings(
        R.string.settings_code_text_size,
        codeTextSizes,
        reader.textSize,
        label = { stringResource(R.string.settings_number, it) },
        onSelect = viewModel::setCodeTextSize,
    )
    SettingsCard {
        SettingsToggle(
            R.string.settings_wrap_lines, R.string.settings_wrap_lines_hint, reader.wrapLines, viewModel::setWrapLines,
        )
        SettingsDivider()
        SettingsToggle(R.string.settings_line_numbers, null, reader.lineNumbers, viewModel::setLineNumbers)
        SettingsDivider()
        SettingsToggle(R.string.settings_syntax_highlighting, null, reader.syntaxHighlighting, viewModel::setSyntaxHighlighting)
    }
}

private val previewLines = listOf(
    "    protected void onCreate(Bundle state) {",
    "        super.onCreate(state);",
    "        setContentView(R.layout.activity_main);",
    "        this.repository = NoteRepository.get(this);",
    "        this.adapter = new NoteAdapter();",
    "        loadNotes();",
    "    }",
    "",
    "    private void loadNotes() {",
)

@Composable
private fun ReaderPreview(reader: ReaderPreferences, modifier: Modifier = Modifier) {
    val metadata = Color(0xFF9CA4AA)
    val foreground = Color(0xFFE3E5E6)
    val lines = remember(reader.syntaxHighlighting) {
        if (reader.syntaxHighlighting) {
            highlightJavaSource(previewLines, ShowJavaAccent, Color(0xFFA9D4FF), metadata)
        } else {
            previewLines.map(::AnnotatedString)
        }
    }
    val codeStyle = MaterialTheme.typography.bodySmall.sourceTextMetrics(reader.textSize).copy(color = foreground)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsCaption(R.string.settings_preview)
        Surface(Modifier.fillMaxWidth(), color = Color(0xFF1D2226), shape = RoundedCornerShape(16.dp)) {
            val sideways = if (reader.wrapLines) Modifier else Modifier.horizontalScroll(rememberScrollState())
            Column(
                Modifier.fillMaxWidth().then(sideways).padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                for ((index, line) in lines.withIndex()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (reader.lineNumbers) {
                            Text(
                                (index + 12).toString(),
                                color = metadata,
                                style = codeStyle,
                                modifier = Modifier.semantics { hideFromAccessibility() },
                            )
                        }
                        Text(
                            line,
                            modifier = if (reader.wrapLines) Modifier.weight(1f) else Modifier,
                            style = codeStyle,
                            softWrap = reader.wrapLines,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DecompilationSettings(
    preferences: PreferencesUiState,
    viewModel: PreferencesViewModel,
    onNotifications: () -> Unit,
) {
    SettingsGroup(R.string.settings_defaults) {
        Column(Modifier.selectableGroup()) {
            JobEngine.entries.filter { it.supports(InputFormat.JAR) }.forEachIndexed { index, engine ->
                if (index != 0) SettingsDivider()
                val selected = engine == preferences.defaultJarEngine
                val description = when (engine) {
                    JobEngine.CFR -> R.string.settings_engine_cfr_detail
                    JobEngine.JADX -> R.string.settings_engine_jadx_detail
                    JobEngine.VINEFLOWER -> R.string.settings_engine_vineflower_detail
                }
                SettingsRow(Modifier.selectable(selected, role = Role.RadioButton) { viewModel.setDefaultJarEngine(engine) }) {
                    RadioButton(selected, onClick = null)
                    SettingsRowText(engine.label, stringResource(description), Modifier.weight(1f))
                }
            }
        }
    }
    SettingsCard {
        SettingsRow {
            AppIcon(AppGlyph.APPS, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            SettingsRowText(R.string.settings_apk_engine, stringResource(R.string.settings_apk_engine_hint), Modifier.weight(1f))
        }
        SettingsDivider()
        SettingsRow {
            AppIcon(AppGlyph.LOCK, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            SettingsRowText(R.string.settings_dex_engine, stringResource(R.string.settings_dex_engine_hint), Modifier.weight(1f))
        }
    }
    SettingsCard {
        SettingsToggle(
            R.string.settings_default_deobfuscation, R.string.workspace_deobfuscate_hint,
            preferences.defaultDeobfuscation, viewModel::setDefaultDeobfuscation,
        )
    }
    SettingsCard {
        SettingsLink(R.string.settings_notifications, stringResource(R.string.settings_notifications_hint), AppGlyph.BELL,
            trailingIcon = AppGlyph.EXTERNAL, onClick = onNotifications)
        SettingsDivider()
        SettingsToggle(
            R.string.settings_worker_memory, R.string.settings_worker_memory_hint, preferences.showWorkerMemory, viewModel::setShowWorkerMemory,
            icon = AppGlyph.CHIP,
        )
    }
}

@Composable
private fun StorageSettings(
    showSystemApps: Boolean,
    onShowSystemAppsChange: (Boolean) -> Unit,
    onHistory: () -> Unit,
    onLegacyHistory: () -> Unit,
) {
    val context = LocalContext.current
    SettingsGroup(R.string.settings_installed_apps) {
        SettingsToggle(R.string.installed_show_system, R.string.settings_system_apps_hint, showSystemApps, onShowSystemAppsChange)
    }
    SettingsGroup(R.string.settings_saved_sources) {
        SettingsLink(R.string.settings_manage_results, stringResource(R.string.settings_manage_results_hint), AppGlyph.HISTORY, onClick = onHistory)
        SettingsDivider()
        SettingsLink(R.string.legacy_history, stringResource(R.string.settings_legacy_history_hint), AppGlyph.FOLDER, onClick = onLegacyHistory)
    }
    Text(
        pluralStringResource(
            R.plurals.history_retention, RESULT_HISTORY_LIMIT, RESULT_HISTORY_LIMIT,
            Formatter.formatFileSize(context, OLDER_RESULTS_LIMIT_BYTES),
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AboutSettings(onPageChange: (SettingsPage) -> Unit, onReportProblem: () -> Unit) {
    SettingsCard {
        SettingsLink(R.string.privacy_policy, icon = AppGlyph.SHIELD) { onPageChange(SettingsPage.PRIVACY) }
        SettingsDivider()
        SettingsLink(R.string.settings_licenses, icon = AppGlyph.FILE) { onPageChange(SettingsPage.LICENSES) }
        SettingsDivider()
        SettingsLink(R.string.settings_report_problem, icon = AppGlyph.INFO, onClick = onReportProblem)
    }
}

@Composable
private fun LicensesList(onOpen: (LicenseDocument) -> Unit) {
    SettingsGroup(R.string.settings_included_licenses) {
        LicenseDocument.entries.forEachIndexed { index, license ->
            if (index > 0) SettingsDivider()
            SettingsLink(license.title, icon = AppGlyph.FILE) { onOpen(license) }
        }
    }
}

@Composable
private fun SettingsDocument(path: String, asset: Boolean = true, hideHeading: Boolean = false) {
    val context = LocalContext.current
    val unavailable = stringResource(if (hideHeading) R.string.privacy_policy_unavailable else R.string.settings_license_unavailable)
    val document by produceState<String?>(null, context, path) {
        value = withContext(Dispatchers.IO) {
            try {
                val source = if (asset) context.assets.open(path) else context.classLoader.getResourceAsStream(path)
                val text = source?.bufferedReader()?.use { it.readText() }
                if (hideHeading) text?.substringAfter('\n')?.trimStart() ?: unavailable else text ?: unavailable
            } catch (_: IOException) {
                unavailable
            }
        }
    }
    Text(
        document ?: stringResource(R.string.settings_document_loading),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun SettingsGroup(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsCaption(title, Modifier.padding(horizontal = 4.dp))
        SettingsCard(content)
    }
}

@Composable
private fun SettingsCaption(@StringRes title: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(title),
        modifier = modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
    )
}

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(content = content)
    }
}

@Composable
private fun SettingsDivider() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun SettingsLink(
    @StringRes title: Int,
    subtitle: String? = null,
    icon: AppGlyph? = null,
    showChevron: Boolean = true,
    rowHeight: Dp = 64.dp,
    trailingIcon: AppGlyph = AppGlyph.RIGHT,
    onClick: () -> Unit,
) {
    val metadata = MaterialTheme.colorScheme.onSurfaceVariant
    SettingsRow(Modifier.clickable(role = Role.Button, onClick = onClick), rowHeight) {
        if (icon != null) AppIcon(icon, Modifier.size(24.dp), tint = metadata)
        SettingsRowText(title, subtitle, Modifier.weight(1f))
        if (showChevron) {
            AppIcon(trailingIcon, Modifier.size(20.dp), tint = metadata)
        }
    }
}

@Composable
private fun SettingsToggle(
    @StringRes title: Int,
    @StringRes subtitle: Int?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    icon: AppGlyph? = null,
) {
    SettingsRow(Modifier.toggleable(checked, role = Role.Switch, onValueChange = onChange)) {
        if (icon != null) AppIcon(icon, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        SettingsRowText(title, subtitle?.let { stringResource(it) }, Modifier.weight(1f))
        Switch(
            checked,
            onCheckedChange = null,
            thumbContent = if (checked) {
                { AppIcon(AppGlyph.CHECK, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary) }
            } else null,
        )
    }
}

@Composable
private fun SettingsRow(
    modifier: Modifier = Modifier,
    minHeight: Dp = 64.dp,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = minHeight).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun SettingsRowText(@StringRes title: Int, subtitle: String?, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(stringResource(title), style = MaterialTheme.typography.bodyLarge.copy(letterSpacing = 0.sp))
        subtitle?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun openSettingsIntent(context: Context, intent: Intent): Boolean = try {
    context.startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
