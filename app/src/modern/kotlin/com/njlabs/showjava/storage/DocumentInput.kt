package com.njlabs.showjava.storage

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.OperationCanceledException
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import java.io.FileNotFoundException

internal fun Intent.decompilerDocumentUri(): Uri? = try {
    when (action) {
        Intent.ACTION_VIEW -> data
        Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)
        else -> null
    }?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() }
} catch (_: RuntimeException) {
    null
}

internal fun ContentResolver.inputDocument(uri: Uri, offeredType: String? = null): InputDocument {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) {
        throw InputImportException(InputImportException.Reason.UNREADABLE)
    }

    val name = readFromProvider {
        try {
            query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }
        } catch (_: UnsupportedOperationException) {
            null
        }
    }
    return InputDocument(name, {
        val providerType = readFromProvider { getType(uri) }
        if (InputFormat.fromMimeType(providerType) != null) providerType else offeredType ?: providerType
    }) {
        readFromProvider { openInputStream(uri) }
            ?: throw InputImportException(InputImportException.Reason.UNREADABLE)
    }
}

private inline fun <T> readFromProvider(read: () -> T): T = try {
    read()
} catch (cancelled: OperationCanceledException) {
    throw cancelled
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: FileNotFoundException) {
    throw InputImportException(InputImportException.Reason.UNREADABLE)
} catch (_: RuntimeException) {
    throw InputImportException(InputImportException.Reason.UNREADABLE)
}
