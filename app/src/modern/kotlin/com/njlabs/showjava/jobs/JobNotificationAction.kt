package com.njlabs.showjava.jobs

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.njlabs.showjava.R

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
        TextButton(onClick = {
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
        }) {
            Text(stringResource(R.string.job_enable_notifications))
        }
    }
}
