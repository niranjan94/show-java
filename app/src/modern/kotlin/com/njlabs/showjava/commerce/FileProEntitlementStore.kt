package com.njlabs.showjava.commerce

import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal class FileProEntitlementStore(directory: File, scope: String) : ProEntitlementStore {
    private val file = AtomicFile(File(directory, "show-java-pro-v1-${sha256(scope)}"))

    override suspend fun read(): String? = withContext(Dispatchers.IO) {
        try {
            file.readFully().decodeToString().takeIf { Regex("[0-9a-f]{64}").matches(it) }
        } catch (_: IOException) {
            null
        }
    }

    override suspend fun write(fingerprint: String?): Boolean = withContext(Dispatchers.IO) {
        val bytes = fingerprint.orEmpty().toByteArray()
        try {
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                stream.fd.sync()
                file.finishWrite(stream)
            } catch (error: IOException) {
                file.failWrite(stream)
                throw error
            }
            file.readFully().contentEquals(bytes)
        } catch (_: IOException) {
            false
        }
    }
}
