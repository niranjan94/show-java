package com.njlabs.showjava.results

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal enum class ZipExportOutcome {
    SAVED, CANCELLED, CANCELLED_WITH_DOCUMENT, FAILED, FAILED_WITH_DOCUMENT,
}

internal suspend fun exportResultZip(
    resolver: ContentResolver,
    uri: Uri,
    sources: PublishedSources,
    cancellation: CancellationSignal,
    onFileWritten: () -> Unit,
): ZipExportOutcome = exportProviderFile(resolver, uri, cancellation) { output, checkActive ->
    sources.retain().use { lease ->
        val result = lease.result
        writeProviderZip(output) { zip ->
            sources.writeZip(zip, result.fileCount, onFileWritten, checkActive)
            checkActive()
            if (result.deobfuscationEnabled || result.deobfuscationMappingUsed) {
                val metadata = JSONObject()
                    .put("schemaVersion", 1)
                    .put("deobfuscationEnabled", result.deobfuscationEnabled)
                    .put("mappingUsed", result.deobfuscationMappingUsed)
                zip.putNextEntry(ZipEntry("show-java-metadata.json"))
                zip.write(metadata.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }
}

internal fun writeProviderZip(output: OutputStream, write: (ZipOutputStream) -> Unit) {
    // Keep the descriptor open for the provider's error check after flushing the ZIP.
    val borrowed = object : OutputStream() {
        override fun write(byte: Int) = output.write(byte)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = output.write(bytes, offset, length)
        override fun flush() = output.flush()
    }
    ZipOutputStream(borrowed).use { zip ->
        write(zip)
        zip.finish()
        zip.flush()
    }
}

internal suspend fun exportProviderFile(
    resolver: ContentResolver,
    uri: Uri,
    cancellation: CancellationSignal,
    onDiscarded: () -> Unit = {},
    write: suspend (OutputStream, () -> Unit) -> Unit,
): ZipExportOutcome {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) {
        return ZipExportOutcome.FAILED
    }
    val cancelled = try {
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            fun checkActive() {
                context.ensureActive()
                cancellation.throwIfCanceled()
            }
            checkActive()
            val descriptor = resolver.openFileDescriptor(uri, "wt", cancellation)
                ?: throw IOException("Export destination is unavailable")
            BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(descriptor)).use { output ->
                write(output, ::checkActive)
                checkActive()
                output.flush()
                if (descriptor.canDetectErrors()) descriptor.checkError()
            }
            checkActive()
        }
        return ZipExportOutcome.SAVED
    } catch (error: CancellationException) {
        discardProviderFile(resolver, uri, onDiscarded)
        throw error
    } catch (_: OperationCanceledException) {
        true
    } catch (_: IOException) {
        cancellation.isCanceled
    } catch (_: RuntimeException) {
        cancellation.isCanceled
    }
    val discarded = discardProviderFile(resolver, uri, onDiscarded)
    return when {
        cancelled && discarded -> ZipExportOutcome.CANCELLED
        cancelled -> ZipExportOutcome.CANCELLED_WITH_DOCUMENT
        discarded -> ZipExportOutcome.FAILED
        else -> ZipExportOutcome.FAILED_WITH_DOCUMENT
    }
}

internal suspend fun discardProviderFile(
    resolver: ContentResolver,
    uri: Uri,
    onDiscarded: () -> Unit = {},
): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        val discarded = try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: FileNotFoundException) {
            true
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) {
            false
        }
        if (discarded) onDiscarded()
        discarded
    }
