package com.njlabs.showjava.jobs

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.njlabs.showjava.R
import com.njlabs.showjava.ui.AppGlyph
import com.njlabs.showjava.ui.AppIcon

@Composable
internal fun JobNotificationAction() {
    if (Build.VERSION.SDK_INT < 33) return

    val context = LocalContext.current
    val notifications = context.getSystemService(NotificationManager::class.java)
    var enabled by remember { mutableStateOf(notifications?.areNotificationsEnabled() == true) }
    var requested by rememberSaveable { mutableStateOf(false) }

    fun updateEnabled(allowed: Boolean) {
        enabled = allowed
        if (allowed) DecompileService.refreshNotification(context)
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), ::updateEnabled)
    LifecycleResumeEffect(notifications) {
        updateEnabled(notifications?.areNotificationsEnabled() == true)
        onPauseOrDispose {}
    }
    if (!enabled) {
        val colors = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth(), RoundedCornerShape(16.dp), colors.secondaryContainer, colors.onSecondaryContainer) {
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    modifier = Modifier.align(Alignment.CenterVertically),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppIcon(AppGlyph.BELL, Modifier.size(20.dp))
                    Text(stringResource(R.string.workspace_notifications_off), style = MaterialTheme.typography.bodyMedium)
                }
                TextButton(
                    onClick = {
                        if (requested) {
                            val settings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            try {
                                context.startActivity(settings)
                            } catch (_: ActivityNotFoundException) {
                                requested = false
                            }
                        } else {
                            requested = true
                            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSecondaryContainer),
                ) {
                    Text(stringResource(R.string.job_enable_notifications))
                }
            }
        }
    }
}
