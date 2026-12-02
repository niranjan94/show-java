package com.njlabs.showjava.observation

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.icu.text.DateFormat
import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.njlabs.showjava.R
import com.njlabs.showjava.storage.InstalledAppPicker
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ObservationScreen(initialPackage: String?, onBack: () -> Unit) {
    val context = LocalContext.current
    val packages = context.packageManager
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val state by ObservationSession.state.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf(initialPackage) }
    var awaitingConsent by rememberSaveable { mutableStateOf<String?>(null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var showSystemApps by rememberSaveable { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<Int?>(null) }
    val target = remember(selected) { selected?.let(packages::observationTarget) }
    val idle = state.phase == ObservationPhase.IDLE
    val latest = state.report?.takeIf { idle }
    var setupAfterSession by rememberSaveable {
        mutableStateOf(latest?.takeIf { initialPackage != null && it.target.packageName != initialPackage }?.startedAt)
    }

    fun start(packageName: String) {
        awaitingConsent = null
        val app = packages.observationTarget(packageName)
        message = when {
            app == null || app.uid != target?.uid -> R.string.observation_app_unavailable
            connectivity.hasVpn() -> R.string.observation_other_vpn
            else -> {
                ObservationSession.start(context, app)
                null
            }
        }
    }

    val vpnConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val packageName = awaitingConsent
        awaitingConsent = null
        if (packageName != null) {
            if (result.resultCode == Activity.RESULT_OK && packageName == selected) start(packageName)
            else message = R.string.observation_consent_required
        }
    }

    fun prepare(packageName: String) {
        if (!context.observationNotificationsEnabled()) {
            awaitingConsent = null
            message = R.string.observation_notifications_required
            return
        }
        if (connectivity.hasVpn()) {
            awaitingConsent = null
            message = R.string.observation_other_vpn
            return
        }
        try {
            val request = VpnService.prepare(context)
            if (request == null) start(packageName) else vpnConsent.launch(request)
        } catch (_: ActivityNotFoundException) {
            awaitingConsent = null
            message = R.string.observation_start_failed
        } catch (_: SecurityException) {
            awaitingConsent = null
            message = R.string.observation_start_failed
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val packageName = awaitingConsent
        if (granted && packageName != null && packageName == selected) prepare(packageName)
        else {
            awaitingConsent = null
            message = R.string.observation_notifications_required
        }
    }

    fun open(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            message = R.string.observation_open_failed
        } catch (_: SecurityException) {
            message = R.string.observation_open_failed
        }
    }

    if (choosing && idle) {
        InstalledAppPicker(showSystemApps, { showSystemApps = it }, { choosing = false }) { app ->
            choosing = false
            if (packages.observationTarget(app.packageName) == null) {
                message = R.string.observation_app_unavailable
            } else {
                selected = app.packageName
                message = null
            }
        }
    }

    val displayedTarget = state.target ?: target
    val visibleMessage = message ?: state.message
    val report = latest?.takeUnless { it.startedAt == setupAfterSession }
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val date = remember(locale) { DateFormat.getInstanceForSkeleton("yMd", locale) }
    val timeInterval = remember(locale) { DateIntervalFormat.getInstance("jms", locale) }
    val dateInterval = remember(locale) { DateIntervalFormat.getInstance("yMdjms", locale) }
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }

    @Composable
    fun Interval(start: Long, end: Long) {
        val range = DateInterval(start, end)
        val startDay = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
        val endDay = Instant.ofEpochMilli(end).atZone(zone).toLocalDate()
        val label = if (startDay == endDay) {
            stringResource(R.string.observation_same_day_interval, date.format(Date(start)), timeInterval.format(range))
        } else {
            dateInterval.format(range)
        }
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.observation_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        AppIcon(AppGlyph.BACK, contentDescription = stringResource(R.string.observation_back))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (visibleMessage != null) item("observation-message") {
                Column {
                    ObservationStatus(visibleMessage)
                    when (visibleMessage) {
                        R.string.observation_notifications_required -> TextButton(onClick = {
                            open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        }) { Text(stringResource(R.string.observation_open_settings)) }
                        R.string.observation_other_vpn -> TextButton(onClick = { open(Intent(Settings.ACTION_VPN_SETTINGS)) }) {
                            Text(stringResource(R.string.observation_open_vpn_settings))
                        }
                    }
                }
            }
            if (report != null) {
                item("latest-session") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.observation_latest), style = MaterialTheme.typography.titleLarge)
                        Text(report.target.label, style = MaterialTheme.typography.titleMedium)
                        Text(report.target.packageName, style = MaterialTheme.typography.bodySmall)
                        Interval(report.startedAt, report.endedAt)
                        val count = report.connections.size
                        Text(if (count == 0) stringResource(R.string.observation_no_connections)
                            else pluralStringResource(R.plurals.observation_connection_count, count, count))
                        Text(stringResource(R.string.observation_retention), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (report.truncated) Text(stringResource(R.string.observation_truncated))
                        Button(onClick = { setupAfterSession = report.startedAt; message = null }) {
                            Text(stringResource(R.string.observation_new_session))
                        }
                        TextButton(onClick = { ObservationSession.clear(); message = null }) {
                            Text(stringResource(R.string.observation_clear))
                        }
                        HorizontalDivider()
                    }
                }
            }
            if (report == null) item("observation-controls") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (idle) {
                        Text(stringResource(R.string.observation_disclosure))
                        Text(stringResource(R.string.observation_scope), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (displayedTarget != null) {
                        Text(displayedTarget.label, style = MaterialTheme.typography.titleMedium)
                        Text(displayedTarget.packageName, style = MaterialTheme.typography.bodySmall)
                    }
                    when (state.phase) {
                        ObservationPhase.IDLE -> {
                            if (latest != null) TextButton(onClick = { setupAfterSession = null; message = null }) {
                                Text(stringResource(R.string.observation_show_latest))
                            }
                            OutlinedButton(enabled = awaitingConsent == null, onClick = { choosing = true }) {
                                Text(stringResource(if (target == null) R.string.observation_choose else R.string.observation_change_app))
                            }
                            Button(enabled = target != null && awaitingConsent == null, onClick = {
                                target?.let { app ->
                                    awaitingConsent = app.packageName
                                    message = null
                                    if (Build.VERSION.SDK_INT >= 33 &&
                                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                    ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    else prepare(app.packageName)
                                }
                            }) { Text(stringResource(R.string.observation_start)) }
                        }
                        ObservationPhase.STARTING -> ObservationStatus(R.string.observation_starting)
                        ObservationPhase.ACTIVE -> {
                            ObservationStatus(R.string.observation_active)
                            Button(onClick = {
                                context.startService(Intent(context, ObservationService::class.java).setAction(ObservationService.STOP))
                            }) { Text(stringResource(R.string.observation_stop)) }
                            OutlinedButton(onClick = {
                                val launch = displayedTarget?.packageName?.let(packages::getLaunchIntentForPackage)
                                if (launch != null) open(launch) else message = R.string.observation_open_failed
                            }) { Text(stringResource(R.string.observation_open_app)) }
                        }
                        ObservationPhase.STOPPING -> ObservationStatus(R.string.observation_stopping)
                    }
                }
            }

            if (report != null && report.connections.isNotEmpty()) {
                item("connection-details") {
                    Text(stringResource(R.string.observation_connections), style = MaterialTheme.typography.titleMedium)
                }
                items(report.connections) { connection ->
                    val address = if (connection.port == 0) connection.address else if (':' in connection.address) {
                        "[${connection.address}]:${connection.port}"
                    } else "${connection.address}:${connection.port}"
                    val protocol = when (connection.protocol) {
                        6 -> "TCP"
                        17 -> "UDP"
                        else -> "ICMP"
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("$protocol $address", style = MaterialTheme.typography.titleMedium)
                        Interval(connection.firstSeen, connection.lastSeen)
                        Text(stringResource(R.string.observation_bytes,
                            numbers.format(connection.sent), numbers.format(connection.received)))
                    }
                    HorizontalDivider(Modifier.padding(top = 12.dp))
                }
            }
        }
    }
}

@Composable
private fun ObservationStatus(@StringRes message: Int) {
    Text(
        stringResource(message),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
