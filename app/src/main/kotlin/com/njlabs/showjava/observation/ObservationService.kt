package com.njlabs.showjava.observation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PatternMatcher
import androidx.annotation.StringRes
import com.njlabs.showjava.MainActivity
import com.njlabs.showjava.R
import java.io.IOException
import kotlin.concurrent.thread

internal class ObservationService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private var stopSignal: ParcelFileDescriptor? = null
    private var stopReason: Int? = null
    private val networkCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private var packageReceiver: BroadcastReceiver? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when {
            intent?.action == STOP && stopSignal != null -> stop()
            stopSignal != null -> Unit
            intent?.action == START && ObservationSession.state.value.phase == ObservationPhase.STARTING ->
                ObservationSession.state.value.target?.let { start(it) }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun start(target: ObservationTarget) {
        if (!observationNotificationsEnabled()) return fail(R.string.observation_notifications_required)
        if (connectivity.hasVpn()) return fail(R.string.observation_other_vpn)
        if (prepare(this) != null) return fail(R.string.observation_consent_required)
        if (packageManager.observationTarget(target.packageName)?.uid != target.uid) {
            return fail(R.string.observation_app_unavailable)
        }
        val network = connectivity.activeNetwork ?: return fail(R.string.observation_no_network)
        val properties = connectivity.getLinkProperties(network) ?: return fail(R.string.observation_no_network)
        val exclusions = properties.observationExclusions()
        var validated = connectivity.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val tunnel = try {
            ObservationTunnel { fd -> protectOnNetwork(network, fd) }
        } catch (_: LinkageError) {
            return fail(R.string.observation_start_failed)
        }

        var readSignal: ParcelFileDescriptor? = null
        var tun: ParcelFileDescriptor? = null
        try {
            val notification = notification(target)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            } else startForeground(NOTIFICATION_ID, notification)
            val pipe = ParcelFileDescriptor.createPipe()
            readSignal = pipe[0]
            stopSignal = pipe[1]
            watchPackage(target.packageName)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(current: Network) {
                    if (Build.VERSION.SDK_INT >= 31 && current != network) stop(R.string.observation_network_changed)
                }

                override fun onLost(current: Network) {
                    if (current == network) stop(R.string.observation_network_changed)
                }

                override fun onCapabilitiesChanged(current: Network, capabilities: NetworkCapabilities) {
                    if (current != network) return
                    val currentValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (validated && !currentValidated) stop(R.string.observation_network_changed)
                    validated = currentValidated
                }

                override fun onLinkPropertiesChanged(current: Network, properties: LinkProperties) {
                    if (current == network && properties.observationExclusions() != exclusions) {
                        stop(R.string.observation_network_changed)
                    }
                }
            }
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            if (Build.VERSION.SDK_INT >= 31) {
                connectivity.registerBestMatchingNetworkCallback(request, callback, main)
            } else {
                connectivity.registerNetworkCallback(request, callback, main)
            }
            networkCallbacks.add(callback)
            if (Build.VERSION.SDK_INT < 31) {
                val defaultCallback = object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(current: Network, capabilities: NetworkCapabilities) {
                        if (current != network && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            stop(R.string.observation_network_changed)
                        }
                    }
                }
                connectivity.registerDefaultNetworkCallback(defaultCallback, main)
                networkCallbacks.add(defaultCallback)
            }
            val interfaceFd = Builder()
                .setSession(getString(R.string.observation_title))
                .setConfigureIntent(openAppIntent())
                .addAllowedApplication(target.packageName)
                .addAddress("198.18.0.1", 32)
                .addAddress("fd7e:535a:1::1", 128)
                .setMtu(VPN_MTU)
                .setMetered(false)
                .setUnderlyingNetworks(arrayOf(network))
                .apply { addObservationRoutes(exclusions) }
                .establish()
            if (interfaceFd == null) {
                fail(R.string.observation_consent_required)
                return
            }
            tun = interfaceFd

            val startedAt = System.currentTimeMillis()
            thread(name = "Network observation") {
                val stopped = try {
                    tunnel.run(interfaceFd.fd, pipe[0].fd)
                } catch (_: RuntimeException) {
                    false
                } catch (_: LinkageError) {
                    false
                } finally {
                    interfaceFd.closeQuietly()
                    pipe[0].closeQuietly()
                }
                val report = tunnel.report(target, startedAt)
                main.post {
                    finish(report, stopReason ?: R.string.observation_forwarding_stopped.takeUnless { stopped })
                }
            }
            tun = null
            readSignal = null
            ObservationSession.active()
        } catch (_: PackageManager.NameNotFoundException) {
            fail(R.string.observation_app_unavailable)
        } catch (_: IOException) {
            fail(R.string.observation_start_failed)
        } catch (_: RuntimeException) {
            fail(R.string.observation_start_failed)
        } finally {
            tun?.closeQuietly()
            readSignal?.closeQuietly()
        }
    }

    private fun protectOnNetwork(network: Network, fd: Int): Boolean {
        if (!protect(fd)) return false
        return try {
            ParcelFileDescriptor.fromFd(fd).use { network.bindSocket(it.fileDescriptor) }
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun watchPackage(packageName: String) {
        val filter = IntentFilter(Intent.ACTION_PACKAGE_REMOVED).apply {
            addDataScheme("package")
            addDataSchemeSpecificPart(packageName, PatternMatcher.PATTERN_LITERAL)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                stop(R.string.observation_app_unavailable)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
        packageReceiver = receiver
    }

    private fun stop(@StringRes reason: Int? = null) {
        val signal = stopSignal ?: return
        if (ObservationSession.state.value.phase == ObservationPhase.STOPPING) return
        stopReason = reason
        ObservationSession.stopping()
        signal.closeQuietly()
    }

    override fun onRevoke() {
        main.post { stop(R.string.observation_revoked) }
    }

    override fun onDestroy() {
        stop(R.string.observation_forwarding_stopped)
        unregisterCallbacks()
        super.onDestroy()
    }

    private fun fail(@StringRes message: Int) = finish(null, message)

    private fun finish(report: ObservationReport?, @StringRes message: Int?) {
        unregisterCallbacks()
        stopSignal?.closeQuietly()
        stopSignal = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        ObservationSession.finish(report, message)
    }

    private fun unregisterCallbacks() {
        networkCallbacks.forEach { connectivity.unregisterNetworkCallback(it) }
        networkCallbacks.clear()
        packageReceiver?.let(::unregisterReceiver)
        packageReceiver = null
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, NOTIFICATION_ID, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notification(target: ObservationTarget): Notification {
        val stop = PendingIntent.getService(
            this, NOTIFICATION_ID, Intent(this, ObservationService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, OBSERVATION_CHANNEL)
            .setSmallIcon(R.drawable.show_java_mark)
            .setContentTitle(getString(R.string.observation_title))
            .setContentText(getString(R.string.observation_active_app, target.label))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
            .addAction(Notification.Action.Builder(null, getString(R.string.observation_stop), stop).build())
            .build()
    }

    companion object {
        const val START = "com.njlabs.showjava.observation.START"
        const val STOP = "com.njlabs.showjava.observation.STOP"
        private const val NOTIFICATION_ID = 21
        private const val VPN_MTU = 65535
    }
}

internal const val OBSERVATION_CHANNEL = "network_observation"

internal fun Context.observationNotificationsEnabled(): Boolean {
    val notifications = getSystemService(NotificationManager::class.java)
    notifications.createNotificationChannel(NotificationChannel(
        OBSERVATION_CHANNEL, getString(R.string.observation_title), NotificationManager.IMPORTANCE_LOW,
    ))
    return notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(OBSERVATION_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

private fun ParcelFileDescriptor.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
    }
}
