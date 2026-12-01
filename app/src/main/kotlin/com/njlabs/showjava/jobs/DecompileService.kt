package com.njlabs.showjava.jobs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.njlabs.showjava.MainActivity
import com.njlabs.showjava.R
import com.njlabs.showjava.decompiler.DecompilerRequest
import com.njlabs.showjava.decompiler.DeobfuscationOptions
import com.njlabs.showjava.inspection.inspectApk
import com.njlabs.showjava.inspection.inspectDex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

internal class DecompileService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serial = Mutex()
    private val store by lazy { DecompileJobStore(noBackupFilesDir.resolve(JOBS_DIRECTORY)) }
    private var inFlight = 0
    private var foregroundNotification: Notification? = null
    private val notificationRefresh = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val notification = foregroundNotification ?: return
            try {
                val manager = getSystemService(NotificationManager::class.java) ?: return
                if (manager.areNotificationsEnabled() &&
                    manager.activeNotifications.none { it.id == NOTIFICATION_ID && it.tag == null }
                ) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "Could not refresh the decompilation notification", error)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(notificationRefresh, IntentFilter(ACTION_REFRESH_NOTIFICATION), Context.RECEIVER_NOT_EXPORTED)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_JOB_ID)?.let(UUID::fromString)
        if (id == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        try {
            val notification = notification(intent.getBooleanExtra(EXTRA_INSPECTION, false))
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            foregroundNotification = notification
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not start foreground decompilation", error)
            launchRequest(startId) { store.failToStart(id) }
            return START_NOT_STICKY
        }

        val sampleHeap = intent.getBooleanExtra(EXTRA_SAMPLE_HEAP, false)
        val backend = if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            DecompileBackend.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_BACKEND) } ?: DecompileBackend.AUTO
        } else {
            DecompileBackend.AUTO
        }
        launchRequest(startId) {
            val activeHotSpot = AtomicReference<HotSpotWorker?>()
            val cancellation = watchCancellation(id, sampleHeap, activeHotSpot)
            try {
                if (store.isInspectionJob(id)) {
                    store.runInspection(id) { input, expanded, checkpoint, progress ->
                        val report = inspectApk(input, checkpoint, progress, ::permissionType)
                        if (expanded) inspectDex(input, report, checkpoint) else report
                    }
                } else store.run(id) { job, inputs, sources, work ->
                    val format = checkNotNull(job.inputFormat.engineFormat)
                    var classProgressStartedAt: Long? = null
                    var nextProgressAt = 0L
                    val request = DecompilerRequest(
                        inputs.first(), format, sources, work, splitApks = inputs.drop(1),
                        deobfuscation = DeobfuscationOptions(job.deobfuscationEnabled, job.mappingFormat?.retainedFile(work)),
                    ) { done, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (done == 0) classProgressStartedAt = now
                        if (total > 0 && (now >= nextProgressAt || done == total)) {
                            // Let the first processed class establish an estimate before throttling.
                            nextProgressAt = if (done == 0) 0L else now + PROGRESS_UPDATE_MS
                            try {
                                store.recordClassProgress(id, done, total, classProgressStartedAt?.let { now - it })
                            } catch (_: IOException) {
                                nextProgressAt = Long.MAX_VALUE
                            }
                        }
                    }
                    decompile(checkNotNull(job.engine), request, backend, sampleHeap, activeHotSpot)
                }
            } catch (_: OutOfMemoryError) {
                exitAfterHeapExhaustion(id)
            } finally {
                cancellation.interrupt()
                cancellation.join()
            }
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun permissionType(name: String): String? = try {
        when (packageManager.getPermissionInfo(name, 0).protection) {
            PermissionInfo.PROTECTION_DANGEROUS -> "Runtime"
            PermissionInfo.PROTECTION_NORMAL, PermissionInfo.PROTECTION_SIGNATURE -> "Install time"
            else -> null
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun decompile(
        engine: JobEngine,
        request: DecompilerRequest,
        backend: DecompileBackend,
        sampleHeap: Boolean,
        activeHotSpot: AtomicReference<HotSpotWorker?>,
    ): Int {
        if (backend != DecompileBackend.ART) {
            val hotSpot = HotSpotWorker.available(this)
            if (hotSpot != null) {
                activeHotSpot.set(hotSpot)
                try {
                    Log.i(TAG, "Decompiling ${request.format} with ${engine.name} ${engine.adapter.version} on HotSpot")
                    return hotSpot.decompile(engine, request, sampleHeap)
                } catch (failure: HotSpotWorker.StartFailure) {
                    if (backend == DecompileBackend.HOTSPOT || request.sourceDirectory.list()?.isEmpty() != true) throw failure
                    Log.w(TAG, "HotSpot startup failed, falling back to ART", failure)
                    activeHotSpot.set(null)
                }
            } else if (backend == DecompileBackend.HOTSPOT) {
                throw IOException("HotSpot worker is unavailable")
            }
        }
        Log.i(TAG, "ART heap ceiling: ${Runtime.getRuntime().maxMemory()} bytes")
        Log.i(TAG, "Decompiling ${request.format} with ${engine.name} ${engine.adapter.version}")
        return engine.adapter.decompile(request)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
        if (inFlight != 0) killWorker()
    }

    override fun onDestroy() {
        foregroundNotification = null
        if (Build.VERSION.SDK_INT >= 33) unregisterReceiver(notificationRefresh)
        scope.cancel()
        super.onDestroy()
        if (inFlight != 0) killWorker()
    }

    // A sleeping thread avoids resuming coroutine continuations while the engine exhausts the heap.
    private fun watchCancellation(
        id: UUID,
        sampleHeap: Boolean,
        activeHotSpot: AtomicReference<HotSpotWorker?>,
    ): Thread = thread(isDaemon = true, name = "DecompileCancellation") {
        var memory: WorkerMemorySampler? = null
        try {
            if (sampleHeap) memory = WorkerMemorySampler(noBackupFilesDir.resolve(JOBS_DIRECTORY), id)
            while (!Thread.currentThread().isInterrupted) {
                Thread.sleep(CANCEL_POLL_MS)
                try {
                    // Decompilers can ignore interrupts, so cancellation stops the worker process.
                    store.killIfCancelling(id, ::killWorker)
                    val hotSpot = activeHotSpot.get()
                    if (hotSpot == null) {
                        memory?.sample()
                    } else {
                        hotSpot.heap?.let { sample -> memory?.sample(sample) }
                    }
                } catch (error: IOException) {
                    if (!Thread.currentThread().isInterrupted) Log.w(TAG, "Could not check cancellation", error)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: OutOfMemoryError) {
            exitAfterHeapExhaustion(id)
        } finally {
            memory?.close()
        }
    }

    private fun exitAfterHeapExhaustion(id: UUID) {
        try {
            runCatching { store.recordMemoryFailure(id) }
            Log.w(TAG, "Decompilation exceeded the worker heap")
        } finally {
            killWorker()
        }
    }

    private fun launchRequest(startId: Int, operation: () -> Unit) {
        inFlight++
        scope.launch {
            try {
                serial.withLock { withContext(Dispatchers.IO) { operation() } }
            } catch (error: IOException) {
                Log.w(TAG, "Could not access decompilation state", error)
            } finally {
                inFlight--
                if (inFlight == 0) foregroundNotification = null
                stopSelfResult(startId)
            }
        }
    }

    private fun notification(inspection: Boolean): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.job_notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(if (inspection) R.string.inspection_notification_working else R.string.job_notification_working))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
    }

    private fun killWorker() = Process.killProcess(Process.myPid())

    companion object {
        const val JOBS_DIRECTORY = "decompile-jobs"
        private const val EXTRA_JOB_ID = "job-id"
        private const val EXTRA_SAMPLE_HEAP = "sample-heap"
        private const val EXTRA_INSPECTION = "inspection"
        private const val EXTRA_BACKEND = "decompile-backend"
        private const val ACTION_REFRESH_NOTIFICATION = "com.njlabs.showjava.action.REFRESH_DECOMPILE_NOTIFICATION"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "decompile"
        private const val CANCEL_POLL_MS = 500L
        private const val PROGRESS_UPDATE_MS = 750L
        private const val TAG = "DecompileService"

        fun start(
            context: Context,
            id: UUID,
            sampleHeap: Boolean = false,
            backend: DecompileBackend = DecompileBackend.AUTO,
            inspection: Boolean = false,
        ) {
            val intent = Intent(context, DecompileService::class.java)
                .putExtra(EXTRA_JOB_ID, id.toString())
                .putExtra(EXTRA_SAMPLE_HEAP, sampleHeap)
                .putExtra(EXTRA_BACKEND, backend.name)
                .putExtra(EXTRA_INSPECTION, inspection)
            checkNotNull(context.startForegroundService(intent)) { "Decompilation service is unavailable" }
        }

        fun refreshNotification(context: Context) {
            context.sendBroadcast(Intent(ACTION_REFRESH_NOTIFICATION).setPackage(context.packageName))
        }
    }
}
