package com.njlabs.showjava.jobs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.njlabs.showjava.MainActivity
import com.njlabs.showjava.R
import com.njlabs.showjava.decompiler.DecompilerRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

internal class DecompileService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serial = Mutex()
    private val store by lazy { DecompileJobStore(noBackupFilesDir.resolve(JOBS_DIRECTORY)) }
    private var inFlight = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_JOB_ID)?.let(UUID::fromString)
        if (id == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not start foreground decompilation", error)
            launchRequest(startId) { store.failToStart(id) }
            return START_NOT_STICKY
        }

        launchRequest(startId) {
            val cancellation = scope.launch(Dispatchers.IO) {
                while (true) {
                    delay(CANCEL_POLL_MS)
                    try {
                        // Synchronous decompilers can ignore interrupts, so cancellation stops the worker process.
                        store.killIfCancelling(id, ::killWorker)
                    } catch (error: IOException) {
                        Log.w(TAG, "Could not check cancellation", error)
                    }
                }
            }
            try {
                store.run(id) { job, input, sources, work ->
                    val engine = job.engine.adapter
                    val format = checkNotNull(job.inputFormat.engineFormat)
                    Log.i(TAG, "ART heap ceiling: ${Runtime.getRuntime().maxMemory()} bytes")
                    Log.i(TAG, "Decompiling $format with ${job.engine.name} ${engine.version}")
                    engine.decompile(DecompilerRequest(input, format, sources, work))
                }
            } catch (_: OutOfMemoryError) {
                try {
                    Log.w(TAG, "Decompilation exceeded the worker heap")
                } finally {
                    killWorker()
                }
            } finally {
                cancellation.cancel()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
        if (inFlight != 0) killWorker()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
        if (inFlight != 0) killWorker()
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
                stopSelfResult(startId)
            }
        }
    }

    private fun notification(): Notification {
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
            .setContentText(getString(R.string.job_notification_working))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
    }

    private fun killWorker() = Process.killProcess(Process.myPid())

    companion object {
        const val JOBS_DIRECTORY = "decompile-jobs"
        private const val EXTRA_JOB_ID = "job-id"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "decompile"
        private const val CANCEL_POLL_MS = 500L
        private const val TAG = "DecompileService"

        fun start(context: Context, id: UUID) {
            val intent = Intent(context, DecompileService::class.java).putExtra(EXTRA_JOB_ID, id.toString())
            checkNotNull(context.startForegroundService(intent)) { "Decompilation service is unavailable" }
        }
    }
}
