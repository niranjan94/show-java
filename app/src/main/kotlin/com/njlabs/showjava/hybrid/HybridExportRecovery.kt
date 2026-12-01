package com.njlabs.showjava.hybrid

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.util.AtomicFile
import com.njlabs.showjava.inspection.sha256
import com.njlabs.showjava.results.ZipExportOutcome
import com.njlabs.showjava.results.discardProviderFile
import com.njlabs.showjava.results.exportProviderFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

internal class HybridExportRecovery(root: File, private val resolver: ContentResolver) {
    private val legacy = AtomicFile(root.resolve("hybrid-export"))
    private val directory = root.resolve("hybrid-exports")
    private val lock = Mutex()

    suspend fun export(
        uri: Uri,
        cancellation: CancellationSignal,
        write: suspend (OutputStream, () -> Unit) -> Unit,
    ): ZipExportOutcome {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) return ZipExportOutcome.FAILED
        val record = AtomicFile(directory.resolve(sha256(uri.toString().toByteArray(Charsets.UTF_8))))
        var locked = false
        var recorded = false
        var clearRecord = false
        var exportStarted = false
        try {
            // Android has created the destination by the time the picker returns.
            withContext(NonCancellable + Dispatchers.IO) {
                lock.lock()
                locked = true
                register(record, uri)
                recorded = true
            }
            exportStarted = true
            return exportProviderFile(resolver, uri, cancellation, onDiscarded = { clearRecord = true }, write = write).also {
                if (it == ZipExportOutcome.SAVED) clearRecord = true
            }
        } catch (error: CancellationException) {
            if (!exportStarted) discardProviderFile(resolver, uri) { clearRecord = true }
            throw error
        } catch (_: IOException) {
            discardProviderFile(resolver, uri) { clearRecord = true }
            return if (clearRecord) ZipExportOutcome.FAILED else ZipExportOutcome.FAILED_WITH_DOCUMENT
        } finally {
            try {
                if (recorded && clearRecord) withContext(NonCancellable + Dispatchers.IO) { forget(record, uri) }
            } finally {
                if (locked) lock.unlock()
            }
        }
    }

    suspend fun recover(): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            var recovered = recover(legacy)
            val records = directory.list().orEmpty().map { it.removeSuffix(".new").removeSuffix(".bak") }
                .filter(recordName::matches).toSet()
            for (name in records) {
                if (!recover(AtomicFile(directory.resolve(name)))) recovered = false
            }
            recovered
        }
    }

    private suspend fun recover(record: AtomicFile): Boolean {
        val uri = try {
            record.openRead().use { DataInputStream(it).readUTF() }.let(Uri::parse)
        } catch (_: FileNotFoundException) {
            record.delete()
            return true
        } catch (_: IOException) {
            return false
        }
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) return false
        return discardProviderFile(resolver, uri) { forget(record, uri) }
    }

    private fun register(record: AtomicFile, uri: Uri) {
        Files.createDirectories(directory.toPath())
        val output = record.startWrite()
        try {
            DataOutputStream(output).apply {
                writeUTF(uri.toString())
                flush()
            }
            record.finishWrite(output)
        } catch (error: IOException) {
            record.failWrite(output)
            throw error
        }
        if (record.openRead().use { DataInputStream(it).readUTF() } != uri.toString()) {
            record.delete()
            throw IOException("Could not record the hybrid export destination")
        }
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Some providers only grant access for the current activity.
        }
    }

    private fun forget(record: AtomicFile, uri: Uri) {
        record.delete()
        try {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
    }

    private companion object {
        val recordName = Regex("[0-9a-f]{64}")
    }
}
