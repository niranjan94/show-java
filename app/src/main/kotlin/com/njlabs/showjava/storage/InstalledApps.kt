package com.njlabs.showjava.storage

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Collator
import kotlin.math.roundToInt

internal data class InstalledApp(val packageName: String, val label: String, val isSystem: Boolean, val apkSizeBytes: Long?)

private val appIconDispatcher = Dispatchers.IO.limitedParallelism(4)
private const val APP_ICON_CACHE_BYTES = 4 * 1024 * 1024

internal class InstalledAppIcons(private val packages: PackageManager, private val sizePx: Int) {
    private val cache = object : LruCache<String, Bitmap>(APP_ICON_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    fun cached(packageName: String): Bitmap? = cache.get(packageName)

    suspend fun load(packageName: String): Bitmap? = withContext(appIconDispatcher) {
        cached(packageName)?.let { return@withContext it }
        val bitmap = try {
            val icon = packages.getApplicationIcon(packageName)
            val width = icon.intrinsicWidth.takeIf { it > 0 } ?: sizePx
            val height = icon.intrinsicHeight.takeIf { it > 0 } ?: sizePx
            val scale = sizePx.toFloat() / maxOf(width, height)
            icon.toBitmap(
                width = (width * scale).roundToInt().coerceIn(1, sizePx),
                height = (height * scale).roundToInt().coerceIn(1, sizePx),
                config = Bitmap.Config.ARGB_8888,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: PackageManager.NameNotFoundException) {
            return@withContext null
        } catch (_: RuntimeException) {
            return@withContext null
        }
        cache.put(packageName, bitmap)
        bitmap
    }
}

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
                app.apkFiles()?.let(::installedApkSizeBytes),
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
    val files = application.apkFiles()
        ?: throw InputImportException(InputImportException.Reason.UNREADABLE)
    return PackageApkSnapshot(info.longVersionCode, info.lastUpdateTime, files)
}

internal fun ApplicationInfo.apkFiles(): List<File>? {
    val base = sourceDir?.takeIf(String::isNotBlank) ?: return null
    val paths = listOf(base) + splitSourceDirs.orEmpty()
    return paths.takeIf { it.none(String::isBlank) && it.toSet().size == it.size }?.map(::File)
}

internal fun installedApkSizeBytes(files: List<File>): Long? {
    var total = 0L
    for (file in files) {
        val bytes = try {
            file.length()
        } catch (_: SecurityException) {
            return null
        }
        if (bytes <= 0) return null
        total += bytes
    }
    return total.takeIf { it > 0 }
}

private data class PackageApkSnapshot(val version: Long, val updatedAt: Long, val files: List<File>)
