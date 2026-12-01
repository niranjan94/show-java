package com.njlabs.showjava.hybrid.hermes

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.njlabs.showjava.hybrid.HybridArtifact
import com.njlabs.showjava.hybrid.HybridHermesException
import com.njlabs.showjava.hybrid.HybridHermesFailure
import com.njlabs.showjava.hybrid.HybridHermesPage
import com.njlabs.showjava.hybrid.HybridInputUnavailable
import com.njlabs.showjava.hybrid.openHybridPart
import com.njlabs.showjava.hybrid.requireArtifact
import com.njlabs.showjava.hybrid.requireHermesVersion
import com.njlabs.showjava.inspection.ApkArchiveBudget
import com.njlabs.showjava.inspection.InspectionLimitException
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.isInsufficientStorage
import com.njlabs.showjava.storage.requireStorageSpace
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class HermesWorkerClient(private val context: Context) {
    private val scratch = context.cacheDir.resolve("hermes-input")
    private var swept = false

    @Synchronized
    fun sweepScratch() {
        if (swept) return
        scratch.listFiles()?.forEach { file ->
            if (file.name.startsWith("artifact-") && file.extension == "hbc") file.delete()
        }
        swept = true
    }

    fun functions(input: StagedInput, artifact: HybridArtifact, start: Int, check: () -> Unit): HybridHermesPage {
        val bytes = request(input, artifact, HermesWorkerProtocol.FUNCTION_PAGE, start, check)
        return try {
            HermesWorkerProtocol.readPage(bytes, start, artifact.size)
        } catch (error: IOException) {
            throw HybridHermesException(HybridHermesFailure.INTERRUPTED, error)
        }
    }

    fun disassemble(input: StagedInput, artifact: HybridArtifact, functionId: Int, check: () -> Unit): ByteArray =
        request(input, artifact, HermesWorkerProtocol.DISASSEMBLE, functionId, check)

    private fun request(
        input: StagedInput,
        artifact: HybridArtifact,
        type: Int,
        selection: Int,
        check: () -> Unit,
    ): ByteArray {
        input.requireArtifact(artifact)
        val version = artifact.requireHermesVersion()
        if (artifact.size > HERMES_INPUT_BYTES) throw HybridHermesException(HybridHermesFailure.LIMIT)
        if (selection < 0) throw HybridHermesException(HybridHermesFailure.MALFORMED)
        check()
        return materialize(input, artifact, check).use { source ->
            try {
                exchange(source, version, type, selection, check)
            } catch (error: HybridHermesException) {
                throw error
            } catch (error: IOException) {
                throw HybridHermesException(HybridHermesFailure.INTERRUPTED, error)
            } catch (error: ErrnoException) {
                throw HybridHermesException(HybridHermesFailure.INTERRUPTED, error)
            } catch (error: RemoteException) {
                throw HybridHermesException(HybridHermesFailure.INTERRUPTED, error)
            } catch (error: SecurityException) {
                throw HybridHermesException(HybridHermesFailure.UNAVAILABLE, error)
            }
        }
    }

    private fun materialize(
        input: StagedInput,
        artifact: HybridArtifact,
        check: () -> Unit,
    ): ParcelFileDescriptor {
        sweepScratch()
        val file = try {
            Files.createDirectories(scratch.toPath())
            requireStorageSpace(scratch, artifact.size)
            File.createTempFile("artifact-", ".hbc", scratch)
        } catch (error: IOException) {
            throw HybridHermesException(storageFailure(error), error)
        }
        try {
            file.outputStream().buffered().use { output ->
                try {
                    input.openHybridPart(artifact.id.part, ApkArchiveBudget(HERMES_INPUT_BYTES), check) { apk ->
                        if (apk.fileSize(artifact.id.path) != artifact.size) throw HybridInputUnavailable()
                        apk.copyEntry(artifact.id.path, output, HERMES_INPUT_BYTES)
                    }
                } catch (error: IOException) {
                    val failure = if (error is InspectionLimitException || error.isInsufficientStorage()) {
                        HybridHermesFailure.LIMIT
                    } else {
                        HybridHermesFailure.MALFORMED
                    }
                    throw HybridHermesException(failure, error)
                }
            }
            check()
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                // The worker gets a seekable descriptor without a path into app storage.
                Files.delete(file.toPath())
                return descriptor
            } catch (error: IOException) {
                descriptor.close()
                throw error
            }
        } catch (error: HybridHermesException) {
            throw error
        } catch (error: IOException) {
            throw HybridHermesException(storageFailure(error), error)
        } finally {
            file.delete()
        }
    }

    private fun storageFailure(error: IOException): HybridHermesFailure =
        if (error.isInsufficientStorage()) HybridHermesFailure.LIMIT else HybridHermesFailure.UNAVAILABLE

    private fun exchange(
        source: ParcelFileDescriptor,
        version: Int,
        type: Int,
        selection: Int,
        check: () -> Unit,
    ): ByteArray {
        val connection = WorkerConnection()
        val intent = Intent(context, HermesWorkerService::class.java)
        val instance = "hermes_" + UUID.randomUUID().toString().replace("-", "")
        val bound = context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE, instance, { it.run() }, connection)
        if (!bound) throw HybridHermesException(HybridHermesFailure.UNAVAILABLE)
        try {
            val service = connection.await(check)
            val deadline = SystemClock.elapsedRealtime() + 15_000
            fun checkWorker() {
                check()
                if (SystemClock.elapsedRealtime() >= deadline) throw HybridHermesException(HybridHermesFailure.LIMIT)
            }
            val (reader, writer) = ParcelFileDescriptor.createPipe()
            val descriptor = reader.fileDescriptor
            return ParcelFileDescriptor.AutoCloseInputStream(reader).use { stream ->
                writer.use {
                    val request = Message.obtain(null, type, selection, 0)
                    request.data.putParcelable(HermesWorkerProtocol.INPUT, source)
                    request.data.putParcelable(HermesWorkerProtocol.OUTPUT, writer)
                    request.data.putInt(HermesWorkerProtocol.VERSION, version)
                    service.send(request)
                }
                val input = DataInputStream(BufferedInputStream(PollingInput(descriptor, stream, ::checkWorker)))
                HermesWorkerProtocol.readReply(input)
            }
        } finally {
            context.unbindService(connection)
        }
    }

    private class WorkerConnection : ServiceConnection {
        private val signal = CountDownLatch(1)
        @Volatile private var binder: IBinder? = null

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binder = service
            signal.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnect()
        override fun onBindingDied(name: ComponentName) = disconnect()
        override fun onNullBinding(name: ComponentName) = disconnect()

        private fun disconnect() {
            binder = null
            signal.countDown()
        }

        fun await(check: () -> Unit): Messenger {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            do {
                check()
                if (signal.await(50, TimeUnit.MILLISECONDS)) {
                    return Messenger(binder ?: throw HybridHermesException(HybridHermesFailure.UNAVAILABLE))
                }
            } while (SystemClock.elapsedRealtime() < deadline)
            throw HybridHermesException(HybridHermesFailure.UNAVAILABLE)
        }
    }

    private class PollingInput(
        descriptor: FileDescriptor,
        private val input: InputStream,
        private val check: () -> Unit,
    ) : InputStream() {
        private val signals = arrayOf(StructPollfd().apply {
            fd = descriptor
            events = OsConstants.POLLIN.toShort()
        })

        override fun read(): Int {
            waitForData()
            return input.read()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            waitForData()
            return input.read(buffer, offset, length)
        }

        private fun waitForData() {
            do {
                check()
            } while (Os.poll(signals, 50) == 0)
        }
    }
}
