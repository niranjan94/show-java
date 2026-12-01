package com.njlabs.showjava.storage

import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.IOException

internal class InsufficientStorageException : IOException("Insufficient storage space")

internal fun requireStorageSpace(
    directory: File,
    requiredBytes: Long,
    usableBytes: (File) -> Long = File::getUsableSpace,
) {
    if (requiredBytes > 0 && usableBytes(directory) < requiredBytes) throw InsufficientStorageException()
}

internal fun Throwable.isInsufficientStorage(): Boolean = generateSequence(this, Throwable::cause).take(16).any { error ->
    when (error) {
        is InsufficientStorageException -> true
        is ErrnoException -> error.errno == OsConstants.ENOSPC || error.errno == OsConstants.EDQUOT
        is IOException -> error.message?.let(storageError::containsMatchIn) == true
        else -> false
    }
}

private val storageError = Regex(
    """(?:^|: )(?:(?:ENOSPC|EDQUOT)(?: \([^\r\n]*\))?|No space left on device|Disk quota exceeded)$""",
)
