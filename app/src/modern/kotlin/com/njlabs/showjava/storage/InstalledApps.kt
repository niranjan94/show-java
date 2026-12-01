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
internal fun PackageManager.installedApkSet(app: InstalledApp): InstalledApkSet {
    val installed = packageApkSnapshot(app.packageName)
    return InstalledApkSet("${app.label.ifBlank { app.packageName }}.apk", installed.files, app.packageName) {
        if (packageApkSnapshot(app.packageName) != installed) {
            throw InputImportException(InputImportException.Reason.PACKAGE_CHANGED)
        }
    }
}

@Suppress("DEPRECATION")
private fun PackageManager.packageApkSnapshot(packageName: String): PackageApkSnapshot {
    val info = try {
        if (Build.VERSION.SDK_INT >= 33) {
            getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            getPackageInfo(packageName, 0)
        }
    } catch (error: PackageManager.NameNotFoundException) {
        throw InputImportException(InputImportException.Reason.PACKAGE_CHANGED, error)
    }
    val application = info.applicationInfo ?: throw InputImportException(InputImportException.Reason.UNREADABLE)
    val base = application.sourceDir?.takeIf(String::isNotBlank)
        ?: throw InputImportException(InputImportException.Reason.UNREADABLE)
    val paths = listOf(base) + application.splitSourceDirs.orEmpty()
    if (paths.any { it.isBlank() } || paths.toSet().size != paths.size) {
        throw InputImportException(InputImportException.Reason.UNREADABLE)
    }
    return PackageApkSnapshot(info.longVersionCode, info.lastUpdateTime, paths.map(::File))
}

private data class PackageApkSnapshot(val version: Long, val updatedAt: Long, val files: List<File>)
