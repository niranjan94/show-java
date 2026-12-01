package com.njlabs.showjava.inspection

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import com.njlabs.showjava.storage.STAGED_INPUT_LIMIT_BYTES
import com.njlabs.showjava.storage.apkFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal data class InspectionOrigin(val installedPackage: String?)

internal sealed interface CurrentPermissions {
    enum class Unavailable : CurrentPermissions {
        FILE, UNKNOWN_ORIGIN, INCOMPLETE, PACKAGE_UNAVAILABLE, DIFFERENT_BUILD, LOOKUP_FAILED,
    }

    data class Available(
        val packageName: String,
        val requested: Map<String, PermissionGrant>,
        val location: LocationGrants?,
    ) : CurrentPermissions
}

internal enum class PermissionGrant { GRANTED, NOT_GRANTED, NOT_REQUESTED, UNKNOWN }
internal enum class ForegroundLocationGrant { PRECISE, APPROXIMATE, NOT_GRANTED, NOT_REQUESTED, UNKNOWN }

internal data class LocationGrants(val foreground: ForegroundLocationGrant, val background: PermissionGrant)

private val locationPermissions = setOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION, ACCESS_BACKGROUND_LOCATION)

internal class CurrentPermissionReader(
    private val packages: PackageManager,
    private val report: InspectionReport,
    private val origin: InspectionOrigin?,
) {
    private var verifiedInstall: InstalledApks? = null

    suspend fun read(): CurrentPermissions = withContext(Dispatchers.IO) {
        if (origin == null) return@withContext CurrentPermissions.Unavailable.UNKNOWN_ORIGIN
        val packageName = origin.installedPackage
            ?: return@withContext CurrentPermissions.Unavailable.FILE
        val expected = report.apkFingerprints() ?: return@withContext CurrentPermissions.Unavailable.INCOMPLETE
        try {
            val info = packageInfo(packageName)
            val installed = info.installedApks() ?: return@withContext CurrentPermissions.Unavailable.LOOKUP_FAILED
            val current = if (installed == verifiedInstall) {
                info
            } else {
                val coroutine = currentCoroutineContext()
                if (!installed.matches(expected, coroutine::ensureActive)) {
                    return@withContext CurrentPermissions.Unavailable.DIFFERENT_BUILD
                }
                val refreshed = packageInfo(packageName)
                if (installed != refreshed.installedApks()) {
                    return@withContext CurrentPermissions.Unavailable.DIFFERENT_BUILD
                }
                verifiedInstall = installed
                refreshed
            }
            if (current.packageName != packageName) return@withContext CurrentPermissions.Unavailable.DIFFERENT_BUILD
            val coroutine = currentCoroutineContext()
            permissionGrants(packageName, report.facts, current.requestedPermissions, current.requestedPermissionsFlags) { name ->
                coroutine.ensureActive()
                isRuntimePermission(name)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            CurrentPermissions.Unavailable.PACKAGE_UNAVAILABLE
        } catch (_: IOException) {
            CurrentPermissions.Unavailable.LOOKUP_FAILED
        } catch (_: SecurityException) {
            CurrentPermissions.Unavailable.LOOKUP_FAILED
        }
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(packageName: String): PackageInfo = if (Build.VERSION.SDK_INT >= 33) {
        packages.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
    } else {
        packages.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
    }

    @Suppress("DEPRECATION")
    private fun isRuntimePermission(name: String): Boolean? = try {
        packages.getPermissionInfo(name, 0).protection == PermissionInfo.PROTECTION_DANGEROUS
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

private data class ApkFingerprints(val base: String, val splits: List<String>)

private fun InspectionReport.apkFingerprints(): ApkFingerprints? {
    if (parts.any { it.status != PartStatus.SCANNED || it.sha256 == null || it.role == PartRole.UNKNOWN }) return null
    val base = parts.singleOrNull { it.role == PartRole.BASE }?.sha256 ?: return null
    val splits = parts.filter { it.role == PartRole.SPLIT }.mapNotNull(InspectionPart::sha256).sorted()
    return ApkFingerprints(base, splits)
}

private data class InstalledApks(
    val version: Long,
    val installedAt: Long,
    val updatedAt: Long,
    val files: List<File>,
) {
    fun matches(expected: ApkFingerprints, checkpoint: () -> Unit): Boolean {
        if (files.size != 1 + expected.splits.size) return false
        var remaining = STAGED_INPUT_LIMIT_BYTES
        fun fingerprint(file: File): String {
            val size = file.length()
            if (size <= 0) throw IOException("Installed APK size is unavailable")
            if (size > remaining) throw IOException("Installed APK set exceeds the scan limit")
            remaining -= size
            return apkFingerprint(file, size, checkpoint)
        }
        return fingerprint(files.first()) == expected.base &&
            files.drop(1).map(::fingerprint).sorted() == expected.splits
    }
}

private fun PackageInfo.installedApks(): InstalledApks? = applicationInfo?.apkFiles()?.let {
    InstalledApks(longVersionCode, firstInstallTime, lastUpdateTime, it)
}

internal fun permissionGrants(
    packageName: String,
    facts: List<InspectionFact>,
    requestedNames: Array<String>?,
    requestedFlags: IntArray?,
    isRuntimePermission: (String) -> Boolean? = { null },
): CurrentPermissions.Available {
    val names = requestedNames.orEmpty()
    val flags = requestedFlags ?: IntArray(0)
    val grants = if (names.size == flags.size) names.indices.associate { index ->
        names[index] to (flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0)
    } else null
    fun grant(permission: String): PermissionGrant = when {
        grants == null -> PermissionGrant.UNKNOWN
        grants[permission] == true -> PermissionGrant.GRANTED
        permission in grants -> PermissionGrant.NOT_GRANTED
        else -> PermissionGrant.NOT_REQUESTED
    }

    val requested = facts.asSequence()
        .filter { it.kind == FactKind.PERMISSION && it.title == "Requested permission" }
        .groupBy(InspectionFact::value).toSortedMap()
        .filter { (name, declarations) ->
            name in locationPermissions ||
                (name.takeUnless(::isRedacted)?.let(isRuntimePermission) ?: declarations.any { it.badge == FactBadge.RUNTIME })
        }
        .mapValues { (name, _) -> if (isRedacted(name)) PermissionGrant.UNKNOWN else grant(name) }
    val location = if (requested.keys.any { it in locationPermissions }) {
        val foreground = when {
            grant(ACCESS_FINE_LOCATION) == PermissionGrant.GRANTED -> ForegroundLocationGrant.PRECISE
            grant(ACCESS_COARSE_LOCATION) == PermissionGrant.GRANTED -> ForegroundLocationGrant.APPROXIMATE
            grant(ACCESS_FINE_LOCATION) == PermissionGrant.NOT_GRANTED ||
                grant(ACCESS_COARSE_LOCATION) == PermissionGrant.NOT_GRANTED -> ForegroundLocationGrant.NOT_GRANTED
            grants == null -> ForegroundLocationGrant.UNKNOWN
            else -> ForegroundLocationGrant.NOT_REQUESTED
        }
        LocationGrants(foreground, grant(ACCESS_BACKGROUND_LOCATION))
    } else null
    return CurrentPermissions.Available(packageName, requested, location)
}

private fun isRedacted(name: String): Boolean = "[redacted]" in name
