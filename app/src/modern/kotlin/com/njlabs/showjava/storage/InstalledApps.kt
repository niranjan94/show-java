package com.njlabs.showjava.storage

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Collator

internal data class InstalledApp(val packageName: String, val label: String, val isSystem: Boolean)

@Suppress("DEPRECATION")
internal suspend fun PackageManager.launchableApps(): List<InstalledApp> = withContext(Dispatchers.IO) {
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val activities = if (Build.VERSION.SDK_INT >= 33) {
        queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
    } else {
        queryIntentActivities(launcher, 0)
    }
    val collator = Collator.getInstance()
    activities.asSequence()
        .map { it.activityInfo.applicationInfo }
        .distinctBy { it.packageName }
        .map { app ->
            InstalledApp(
                app.packageName,
                app.loadLabel(this@launchableApps).toString().take(160),
                app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            )
        }
        .sortedWith { first, second ->
            collator.compare(first.label, second.label).takeIf { it != 0 }
                ?: first.packageName.compareTo(second.packageName)
        }
        .toList()
}

@Suppress("DEPRECATION")
internal fun PackageManager.inputDocument(app: InstalledApp): InputDocument {
    val info = try {
        if (Build.VERSION.SDK_INT >= 33) {
            getApplicationInfo(app.packageName, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            getApplicationInfo(app.packageName, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        throw InputImportException(InputImportException.Reason.UNREADABLE)
    }
    val apk = info.publicSourceDir ?: throw InputImportException(InputImportException.Reason.UNREADABLE)
    return InputDocument("${app.label.ifBlank { app.packageName }}.apk", { null }, File(apk)::inputStream)
}
