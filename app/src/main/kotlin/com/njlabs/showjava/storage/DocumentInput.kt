package com.njlabs.showjava.storage

import android.content.ContentResolver
import android.content.Intent
import android.database.Cursor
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

    val metadata = readFromProvider {
        try {
            try {
                queryInputMetadata(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            } catch (_: IllegalArgumentException) {
                queryInputMetadata(uri, arrayOf(OpenableColumns.DISPLAY_NAME))
            }
        } catch (_: UnsupportedOperationException) {
            null
        }
    }
    return InputDocument(
        displayName = metadata?.first,
        mimeType = {
            val providerType = readFromProvider { getType(uri) }
            if (InputFormat.fromMimeType(providerType) != null) providerType else offeredType ?: providerType
        },
        open = {
            readFromProvider { openInputStream(uri) }
                ?: throw InputImportException(InputImportException.Reason.UNREADABLE)
        },
        sizeBytes = metadata?.second,
    )
}

private fun ContentResolver.queryInputMetadata(uri: Uri, columns: Array<String>): Pair<String?, Long?>? =
    query(uri, columns, null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            .takeIf { it >= 0 }?.let(cursor::getString)
        val size = cursor.getColumnIndex(OpenableColumns.SIZE)
            .takeIf { it >= 0 && cursor.getType(it) == Cursor.FIELD_TYPE_INTEGER }
            ?.let(cursor::getLong)?.takeIf { it >= 0 }
        name to size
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
