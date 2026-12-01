package com.njlabs.showjava.jobs

import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.UUID

internal data class WorkerMemory(val usedBytes: Long, val heapLimitBytes: Long)

private fun sampleFile(root: File, id: UUID) = root.resolve(id.toString()).resolve("work/heap-sample")

internal fun readWorkerMemory(root: File, id: UUID): WorkerMemory? = try {
    val file = sampleFile(root, id)
    if (!file.isFile) null else DataInputStream(file.inputStream()).use { input ->
        val limit = input.readLong()
        val used = input.readLong()
        if (limit > 0 && used in 0..limit) WorkerMemory(used, limit) else null
    }
} catch (_: IOException) {
    null
}

internal class WorkerMemorySampler(root: File, id: UUID) : Closeable {
    private val file = sampleFile(root, id)
    private val directory = checkNotNull(file.parentFile)
    private val runtime = Runtime.getRuntime()
    private val buffer = ByteBuffer.allocate(2 * Long.SIZE_BYTES)
    private var output: RandomAccessFile? = null
    private var unavailable = false

    fun sample() {
        sample(runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory())
    }

    fun sample(memory: WorkerMemory) {
        sample(memory.usedBytes, memory.heapLimitBytes)
    }

    private fun sample(usedBytes: Long, heapLimitBytes: Long) {
        if (unavailable) return
        try {
            val writer = output ?: run {
                if (!directory.isDirectory) return
                RandomAccessFile(file, "rw").also { output = it }
            }
            buffer.putLong(0, heapLimitBytes)
            buffer.putLong(Long.SIZE_BYTES, usedBytes)
            writer.seek(0)
            writer.write(buffer.array())
        } catch (_: IOException) {
            unavailable = true
        } catch (_: SecurityException) {
            unavailable = true
        }
    }

    override fun close() {
        try {
            output?.close()
        } catch (_: IOException) {
            // A diagnostic sample never changes the terminal job state.
        }
    }
}
