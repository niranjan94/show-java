package com.njlabs.showjava.observation

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import androidx.annotation.Keep
import androidx.annotation.StringRes
import com.njlabs.showjava.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ObservationTarget(val packageName: String, val label: String, val uid: Int)

internal enum class ObservationPhase { IDLE, STARTING, ACTIVE, STOPPING }

internal data class ObservedConnection(
    val address: String,
    val port: Int,
    val protocol: Int,
    val firstSeen: Long,
    val lastSeen: Long,
    val sent: Long,
    val received: Long,
)

internal data class ObservationReport(
    val target: ObservationTarget,
    val startedAt: Long,
    val endedAt: Long,
    val connections: List<ObservedConnection>,
    val truncated: Boolean,
)

internal data class ObservationState(
    val phase: ObservationPhase = ObservationPhase.IDLE,
    val target: ObservationTarget? = null,
    val report: ObservationReport? = null,
    @StringRes val message: Int? = null,
)

internal object ObservationSession {
    private val mutableState = MutableStateFlow(ObservationState())
    val state = mutableState.asStateFlow()

    fun start(context: Context, target: ObservationTarget) {
        if (state.value.phase != ObservationPhase.IDLE) return
        mutableState.value = state.value.copy(phase = ObservationPhase.STARTING, target = target, message = null)
        try {
            context.startService(Intent(context, ObservationService::class.java).setAction(ObservationService.START))
        } catch (_: IllegalStateException) {
            finish(null, R.string.observation_start_failed)
        } catch (_: SecurityException) {
            finish(null, R.string.observation_start_failed)
        }
    }

    fun active() {
        mutableState.value = state.value.copy(phase = ObservationPhase.ACTIVE, report = null)
    }

    fun stopping() {
        mutableState.value = state.value.copy(phase = ObservationPhase.STOPPING)
    }

    fun finish(report: ObservationReport?, @StringRes message: Int?) {
        mutableState.value = ObservationState(report = report ?: state.value.report, message = message)
    }

    fun clear() {
        if (state.value.phase == ObservationPhase.IDLE) mutableState.value = ObservationState()
    }
}

@Suppress("DEPRECATION")
internal fun PackageManager.observationTarget(packageName: String): ObservationTarget? {
    val info = try {
        if (Build.VERSION.SDK_INT >= 33) getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        else getPackageInfo(packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        return null
    }
    val application = info.applicationInfo ?: return null
    if (info.sharedUserId != null || application.uid < Process.FIRST_APPLICATION_UID ||
        application.uid == Process.myUid() || getPackagesForUid(application.uid)?.singleOrNull() != packageName
    ) return null
    return ObservationTarget(packageName, application.loadLabel(this).toString().ifBlank { packageName }.take(160), application.uid)
}

@Suppress("DEPRECATION")
internal fun ConnectivityManager.hasVpn(): Boolean = allNetworks.any {
    getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
}

@Keep
internal class ObservationTunnel(private val protect: (Int) -> Boolean) {
    private val connections = ArrayDeque<ObservedConnection>()
    private var truncated = false

    external fun run(tunFd: Int, stopFd: Int): Boolean

    private fun protectSocket(fd: Int): Boolean = protect(fd)

    private fun reportConnection(
        address: String,
        port: Int,
        protocol: Int,
        firstSeen: Long,
        lastSeen: Long,
        sent: Long,
        received: Long,
    ) {
        if (connections.size == 500) {
            connections.removeFirst()
            truncated = true
        }
        connections.addLast(ObservedConnection(address, port, protocol, firstSeen, lastSeen, sent, received))
    }

    fun report(target: ObservationTarget, startedAt: Long): ObservationReport = ObservationReport(
        target, startedAt, System.currentTimeMillis(), connections.sortedByDescending { it.firstSeen }, truncated,
    )

    companion object {
        init {
            System.loadLibrary("showjava_observation")
        }
    }
}
