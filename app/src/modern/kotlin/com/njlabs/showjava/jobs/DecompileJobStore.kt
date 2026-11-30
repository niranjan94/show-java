package com.njlabs.showjava.jobs

import android.os.SystemClock
import android.util.Log
import com.njlabs.showjava.storage.STAGED_INPUT_LIMIT_BYTES
import com.njlabs.showjava.storage.StagedInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlin.coroutines.CoroutineContext

internal enum class JobPhase {
    QUEUED, RUNNING, CANCELLING, SUCCEEDED, FAILED, START_FAILED, CANCELLED, INTERRUPTED;

    val isActive: Boolean get() = this == QUEUED || this == RUNNING || this == CANCELLING
}

internal data class DecompileJob(
    val id: UUID,
    val inputName: String,
    val phase: JobPhase,
    val queuedAt: Long,
)

internal data class DecompileResult(
    val id: UUID,
    val inputName: String,
    val fileCount: Int,
    val preview: List<String>,
)

internal data class JobSnapshot(val job: DecompileJob? = null, val result: DecompileResult? = null)

internal class DecompileJobStore(private val root: File) {
    fun snapshot(): JobSnapshot = access { recover(read()) }

    suspend fun enqueue(input: StagedInput): UUID? = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        access {
            val previous = recover(read())
            if (previous.job?.phase?.isActive == true) return@access null
            prune(previous.result?.id)

            val id = UUID.randomUUID()
            val directory = jobDirectory(id)
            Files.createDirectory(directory.toPath())
            var saved = false
            try {
                retainInput(input, directory.resolve(INPUT), context)
                context.ensureActive()
                val job = DecompileJob(id, input.displayName, JobPhase.QUEUED, SystemClock.elapsedRealtime())
                write(previous.copy(job = job))
                saved = true
                id
            } finally {
                if (!saved) directory.deleteRecursively()
            }
        }
    }

    fun cancel(id: UUID) = access {
        val state = recover(read())
        val job = state.job?.takeIf { it.id == id } ?: return@access
        when (job.phase) {
            JobPhase.QUEUED -> {
                write(state.copy(job = job.copy(phase = JobPhase.CANCELLED)))
                jobDirectory(id).deleteRecursively()
            }
            JobPhase.RUNNING -> write(state.copy(job = job.copy(phase = JobPhase.CANCELLING)))
            else -> Unit
        }
    }

    fun failToStart(id: UUID) = access {
        val state = read()
        val job = state.job?.takeIf { it.id == id && it.phase == JobPhase.QUEUED } ?: return@access
        write(state.copy(job = job.copy(phase = JobPhase.START_FAILED)))
        jobDirectory(id).deleteRecursively()
    }

    fun run(id: UUID, decompile: (File, File, File) -> Int) {
        RandomAccessFile(root.resolve(WORKER_LOCK), "rw").use { lease ->
            val lock = access {
                val state = read()
                val job = state.job?.takeIf { it.id == id && it.phase == JobPhase.QUEUED } ?: return@access null
                val acquired = lease.channel.tryLock() ?: return@access null
                write(state.copy(job = job.copy(phase = JobPhase.RUNNING)))
                acquired
            } ?: return

            lock.use {
                val directory = jobDirectory(id)
                val input = directory.resolve(INPUT)
                val sources = directory.resolve(PENDING_SOURCES)
                val work = directory.resolve("work")
                val summary = try {
                    Files.createDirectory(sources.toPath())
                    Files.createDirectory(work.toPath())
                    val expectedCount = decompile(input, sources, work)
                    validateSources(sources, expectedCount)
                } catch (error: IOException) {
                    Log.w("DecompileJobStore", "Could not decompile JAR", error)
                    null
                } catch (error: RuntimeException) {
                    Log.w("DecompileJobStore", "Could not decompile JAR", error)
                    null
                } finally {
                    input.delete()
                    work.deleteRecursively()
                }

                access {
                    val state = read()
                    val job = checkNotNull(state.job?.takeIf { it.id == id })
                    val result = if (job.phase == JobPhase.RUNNING && summary != null) {
                        try {
                            Files.move(sources.toPath(), directory.resolve("sources").toPath(), ATOMIC_MOVE)
                            DecompileResult(id, job.inputName, summary.fileCount, summary.preview)
                        } catch (_: IOException) {
                            null
                        }
                    } else {
                        null
                    }
                    val phase = when {
                        job.phase == JobPhase.CANCELLING -> JobPhase.CANCELLED
                        result != null -> JobPhase.SUCCEEDED
                        else -> JobPhase.FAILED
                    }
                    write(JobSnapshot(job.copy(phase = phase), result ?: state.result))
                }
                sources.deleteRecursively()
            }
        }
    }

    fun killIfCancelling(id: UUID, kill: () -> Unit) = access {
        if (read().job?.let { it.id == id && it.phase == JobPhase.CANCELLING } == true) kill()
    }

    private fun recover(state: JobSnapshot): JobSnapshot {
        val job = state.job ?: return state
        val phase = when (job.phase) {
            JobPhase.QUEUED -> {
                if (SystemClock.elapsedRealtime() - job.queuedAt in 0 until START_TIMEOUT_MS) return state
                JobPhase.INTERRUPTED
            }
            JobPhase.RUNNING, JobPhase.CANCELLING -> {
                // Android releases the lease on process death, including SIGKILL and OOM.
                RandomAccessFile(root.resolve(WORKER_LOCK), "rw").use { lease ->
                    val free = lease.channel.tryLock() ?: return state
                    free.release()
                }
                if (job.phase == JobPhase.CANCELLING) JobPhase.CANCELLED else JobPhase.INTERRUPTED
            }
            else -> return state
        }
        val recovered = state.copy(job = job.copy(phase = phase))
        write(recovered)
        jobDirectory(job.id).deleteRecursively()
        return recovered
    }

    private fun jobDirectory(id: UUID): File = root.resolve(id.toString())

    private fun prune(keep: UUID?) {
        Files.newDirectoryStream(root.toPath()).use { entries ->
            for (path in entries) {
                val name = path.fileName.toString()
                if (JOB_DIRECTORY.matches(name) && name != keep?.toString()) path.toFile().deleteRecursively()
            }
        }
    }

    private fun retainInput(input: StagedInput, target: File, context: CoroutineContext) {
        if (input.sizeBytes !in 1..STAGED_INPUT_LIMIT_BYTES || Files.size(input.file.toPath()) != input.sizeBytes) {
            throw IOException("Staged input size changed")
        }
        try {
            Files.createLink(target.toPath(), input.file.toPath())
            return
        } catch (_: IOException) {
            // The staging volume may forbid hard links.
        } catch (_: UnsupportedOperationException) {
        }
        input.file.inputStream().use { source ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    context.ensureActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > input.sizeBytes) throw IOException("Staged input grew during copy")
                    output.write(buffer, 0, count)
                }
                if (size != input.sizeBytes) throw IOException("Staged input shrank during copy")
                output.fd.sync()
            }
        }
    }

    private data class SourceSummary(val fileCount: Int, val preview: List<String>)

    private fun validateSources(directory: File, expectedCount: Int): SourceSummary {
        val root = directory.toPath()
        val preview = mutableListOf<String>()
        var count = 0
        Files.walk(root).use { paths ->
            for (path in paths) {
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) continue
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || !path.fileName.toString().endsWith(".java") ||
                    Files.size(path) == 0L
                ) {
                    throw IOException("Invalid Java source output")
                }
                count++
                if (preview.size < PREVIEW_LIMIT) {
                    val name = root.relativize(path).toString().filterNot { it.category == CharCategory.FORMAT }
                    preview += if (name.length <= PREVIEW_PATH_LIMIT) name else "…${name.takeLast(PREVIEW_PATH_LIMIT)}"
                }
            }
        }
        if (count == 0 || count != expectedCount) throw IOException("Java source count mismatch")
        return SourceSummary(count, preview.sorted())
    }

    private fun <T> access(operation: () -> T): T = synchronized(processLock) {
        Files.createDirectories(root.toPath())
        RandomAccessFile(root.resolve("state.lock"), "rw").use { file ->
            file.channel.lock().use { operation() }
        }
    }

    private fun read(): JobSnapshot = try {
        val json = JSONObject(Files.newBufferedReader(root.resolve("state.json").toPath()).use { it.readText() })
        val job = json.optJSONObject("job")?.let {
            DecompileJob(
                UUID.fromString(it.getString("id")), it.getString("inputName"),
                JobPhase.valueOf(it.getString("phase")), it.getLong("queuedAt"),
            )
        }
        val result = json.optJSONObject("result")?.let {
            val preview = it.getJSONArray("preview")
            DecompileResult(
                UUID.fromString(it.getString("id")), it.getString("inputName"), it.getInt("fileCount"),
                List(preview.length()) { index -> preview.getString(index) },
            )
        }
        JobSnapshot(job, result)
    } catch (_: NoSuchFileException) {
        JobSnapshot()
    } catch (error: JSONException) {
        throw IOException("Invalid decompilation state", error)
    } catch (error: IllegalArgumentException) {
        throw IOException("Invalid decompilation state", error)
    }

    private fun write(state: JobSnapshot) {
        val json = JSONObject()
        state.job?.let { job ->
            json.put("job", JSONObject().put("id", job.id.toString()).put("inputName", job.inputName)
                .put("phase", job.phase.name).put("queuedAt", job.queuedAt))
        }
        state.result?.let { result ->
            json.put("result", JSONObject().put("id", result.id.toString()).put("inputName", result.inputName)
                .put("fileCount", result.fileCount).put("preview", JSONArray(result.preview)))
        }
        val pending = root.resolve("state.part")
        pending.outputStream().use { output ->
            output.write(json.toString().toByteArray())
            output.fd.sync()
        }
        Files.move(pending.toPath(), root.resolve("state.json").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private companion object {
        const val WORKER_LOCK = "worker.lock"
        const val INPUT = "input.jar"
        const val PENDING_SOURCES = "sources.part"
        const val START_TIMEOUT_MS = 30_000L
        const val PREVIEW_LIMIT = 8
        const val PREVIEW_PATH_LIMIT = 240
        val JOB_DIRECTORY = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val processLock = Any()
    }
}
