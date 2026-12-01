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
import java.io.BufferedOutputStream
import java.io.IOException
import java.util.zip.ZipOutputStream

internal enum class ZipExportOutcome {
    SAVED, CANCELLED, CANCELLED_WITH_DOCUMENT, FAILED, FAILED_WITH_DOCUMENT,
}

internal suspend fun exportResultZip(
    resolver: ContentResolver,
    uri: Uri,
    sources: PublishedSources,
    fileCount: Int,
    cancellation: CancellationSignal,
    onFileWritten: () -> Unit,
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
            sources.retain().use {
                val descriptor = resolver.openFileDescriptor(uri, "wt", cancellation)
                    ?: throw IOException("ZIP destination is unavailable")
                ZipOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(descriptor))).use { zip ->
                    sources.writeZip(zip, fileCount, onFileWritten, ::checkActive)
                    checkActive()
                    zip.finish()
                    zip.flush()
                    if (descriptor.canDetectErrors()) descriptor.checkError()
                }
                checkActive()
            }
        }
        return ZipExportOutcome.SAVED
    } catch (error: CancellationException) {
        discardZip(resolver, uri)
        throw error
    } catch (_: OperationCanceledException) {
        true
    } catch (_: IOException) {
        cancellation.isCanceled
    } catch (_: RuntimeException) {
        cancellation.isCanceled
    }
    val discarded = discardZip(resolver, uri)
    return when {
        cancelled && discarded -> ZipExportOutcome.CANCELLED
        cancelled -> ZipExportOutcome.CANCELLED_WITH_DOCUMENT
        discarded -> ZipExportOutcome.FAILED
        else -> ZipExportOutcome.FAILED_WITH_DOCUMENT
    }
}

private suspend fun discardZip(resolver: ContentResolver, uri: Uri): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }
