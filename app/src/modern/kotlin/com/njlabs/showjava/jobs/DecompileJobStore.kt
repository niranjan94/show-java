package com.njlabs.showjava.jobs

import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import com.njlabs.showjava.R
import com.njlabs.showjava.decompiler.CfrEngine
import com.njlabs.showjava.decompiler.DecompilerEngine
import com.njlabs.showjava.decompiler.JadxEngine
import com.njlabs.showjava.decompiler.VineflowerEngine
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.MAX_APK_PARTS
import com.njlabs.showjava.storage.STAGED_INPUT_LIMIT_BYTES
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.apkParts
import com.njlabs.showjava.storage.isInsufficientStorage
import com.njlabs.showjava.storage.requireStorageSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext
import com.njlabs.showjava.decompiler.InputFormat as EngineInputFormat

internal enum class JobEngine(@StringRes val label: Int, val adapter: DecompilerEngine) {
    CFR(R.string.engine_cfr, CfrEngine),
    JADX(R.string.engine_jadx, JadxEngine),
    VINEFLOWER(R.string.engine_vineflower, VineflowerEngine);

    fun supports(format: InputFormat): Boolean = format.engineFormat in adapter.supportedFormats
}

internal val InputFormat.engineFormat: EngineInputFormat?
    get() = when (this) {
        InputFormat.APK -> EngineInputFormat.APK
        InputFormat.JAR -> EngineInputFormat.JAR
        InputFormat.DEX -> EngineInputFormat.DEX
        InputFormat.ODEX -> null
    }

internal enum class JobPhase {
    QUEUED, RUNNING, CANCELLING, SUCCEEDED, FAILED, OUT_OF_MEMORY, START_FAILED, CANCELLED, INTERRUPTED;

    val isActive: Boolean get() = this == QUEUED || this == RUNNING || this == CANCELLING
}

internal data class DecompileJob(
    val id: UUID,
    val inputName: String,
    val inputFormat: InputFormat,
    val engine: JobEngine,
    val phase: JobPhase,
    val queuedAt: Long,
    val apkCount: Int = 1,
    val stage: JobStage? = null,
    val failure: JobFailure? = null,
    val inputId: UUID? = null,
    val processedClasses: Int? = null,
    val totalClasses: Int? = null,
) {
    init {
        require(engine.supports(inputFormat)) { "Unsupported input format for ${engine.name}: $inputFormat" }
        require(apkCount in 1..MAX_APK_PARTS && (apkCount == 1 || inputFormat == InputFormat.APK))
    }
}

internal data class DecompileResult(
    val id: UUID,
    val inputName: String,
    val fileCount: Int,
    val sourceBytes: Long?,
    val completedAt: Long?,
    val engine: JobEngine?,
    val elapsedMillis: Long? = null,
)

internal data class JobSnapshot(val job: DecompileJob? = null, val results: List<DecompileResult> = emptyList()) {
    val result: DecompileResult? get() = results.firstOrNull()
}

internal const val RESULT_HISTORY_LIMIT = 10
internal const val OLDER_RESULTS_LIMIT_BYTES = 256L * 1024 * 1024

internal enum class DeleteResultOutcome { DELETED, MISSING, IN_USE }

internal class OpenResult(val result: DecompileResult, private val release: () -> Unit) : Closeable {
    override fun close() = release()
}

internal class DecompileJobStore(private val root: File) {
    private var swept = false
    private val preparingInput get() = root.resolve("input.part")

    fun snapshot(): JobSnapshot {
        if (preparingInput.exists()) tryWithPreparation { preparingInput.deleteRecursively() }
        return access {
            val state = recover(read())
            val retained = trimHistory(state.results)
            val snapshot = if (retained == state.results) state else saveResults(state, retained)
            if (!swept) {
                removeOrphans(snapshot)
                swept = true
            }
            snapshot
        }
    }

    fun openResult(id: UUID): OpenResult? = access {
        val result = read().results.firstOrNull { it.id == id } ?: return@access null
        if (!Files.isDirectory(sourcesDirectory(id).toPath(), NOFOLLOW_LINKS)) return@access null
        val path = leasePath(id)
        val lease = resultLeases.getOrPut(path) {
            val file = RandomAccessFile(path.toFile(), "rw")
            try {
                file.channel.tryLock(0, Long.MAX_VALUE, true) ?: throw IOException("Could not retain result")
                ResultLease(file)
            } catch (error: Exception) {
                file.close()
                throw error
            }
        }
        lease.readers++
        var closed = false
        OpenResult(result) {
            synchronized(processLock) {
                if (!closed) {
                    closed = true
                    if (--lease.readers == 0) {
                        resultLeases.remove(path)
                        lease.file.close()
                    }
                }
            }
        }
    }

    fun deleteResult(id: UUID): DeleteResultOutcome = access {
        val state = read()
        if (state.results.none { it.id == id }) return@access DeleteResultOutcome.MISSING
        if (isResultOpen(id)) return@access DeleteResultOutcome.IN_USE
        saveResults(state, state.results.filterNot { it.id == id })
        DeleteResultOutcome.DELETED
    }

    suspend fun enqueue(input: StagedInput, engine: JobEngine): UUID? = withContext(Dispatchers.IO) {
        require(engine.supports(input.format)) { "Unsupported input format for ${engine.name}: ${input.format}" }
        val context = currentCoroutineContext()
        tryWithPreparation {
            val available = access {
                val previous = recover(read())
                if (previous.job?.phase?.isActive == true) return@access false
                removeOrphans(previous)
                true
            }
            if (!available) return@tryWithPreparation null

            val pending = preparingInput
            pending.deleteRecursively()
            Files.createDirectory(pending.toPath())
            try {
                retainInput(input, pending.resolve(retainedInputName(input.format, input.apkCount)), context)
                access {
                    val previous = recover(read())
                    if (previous.job?.phase?.isActive == true) return@access null
                    context.ensureActive()
                    val id = UUID.randomUUID()
                    val directory = jobDirectory(id)
                    val job = DecompileJob(
                        id, input.displayName, input.format, engine, JobPhase.QUEUED, SystemClock.elapsedRealtime(),
                        input.apkCount, stage = JobStage.STARTING, inputId = input.id,
                    )
                    Files.move(pending.toPath(), directory.toPath(), ATOMIC_MOVE)
                    try {
                        write(previous.copy(job = job))
                    } catch (error: Exception) {
                        directory.deleteRecursively()
                        throw error
                    }
                    id
                }
            } finally {
                pending.deleteRecursively()
            }
        }
    }

    private fun <T> tryWithPreparation(operation: () -> T): T? {
        if (preparationLock.isHeldByCurrentThread || !preparationLock.tryLock()) return null
        try {
            Files.createDirectories(root.toPath())
            RandomAccessFile(root.resolve("prepare.lock"), "rw").use { file ->
                val lock = file.channel.tryLock() ?: return null
                lock.use { return operation() }
            }
        } finally {
            preparationLock.unlock()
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

    fun run(id: UUID, decompile: (DecompileJob, List<File>, File, File) -> Int) {
        RandomAccessFile(root.resolve(WORKER_LOCK), "rw").use { lease ->
            val (job, lock) = access {
                val state = read()
                val job = state.job?.takeIf { it.id == id && it.phase == JobPhase.QUEUED }
                    ?.copy(phase = JobPhase.RUNNING, stage = JobStage.STARTING) ?: return@access null
                val acquired = lease.channel.tryLock() ?: return@access null
                write(state.copy(job = job))
                job to acquired
            } ?: return

            lock.use {
                val started = System.nanoTime()
                val directory = jobDirectory(id)
                val input = directory.resolve(retainedInputName(job.inputFormat, job.apkCount))
                val sources = directory.resolve(PENDING_SOURCES)
                val work = directory.resolve("work")
                var failure: JobFailure? = null
                var stage = JobStage.STARTING
                val candidate = try {
                    Files.createDirectory(sources.toPath())
                    Files.createDirectory(work.toPath())
                    val files = if (job.apkCount == 1) listOf(input) else apkParts(input, job.apkCount)
                    if (files.any { !Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) || !it.canRead() }) {
                        failure = JobFailure.INPUT_UNREADABLE
                        null
                    } else if (advanceStage(id, JobStage.DECOMPILING)) {
                        stage = JobStage.DECOMPILING
                        val fileCount = decompile(job, files, sources, work)
                        if (advanceStage(id, JobStage.SAVING)) {
                            stage = JobStage.SAVING
                            val sourceBytes = measureSources(sources, fileCount)
                            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
                            DecompileResult(id, job.inputName, fileCount, sourceBytes, System.currentTimeMillis(), job.engine, elapsedMillis)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                } catch (error: OutOfMemoryError) {
                    // Worker-death recovery still applies if there is too little heap to record the failure.
                    runCatching {
                        recordMemoryFailure(id)
                        directory.deleteRecursively()
                    }
                    throw error
                } catch (error: Exception) {
                    if (error !is IOException && error !is RuntimeException) throw error
                    val reason = error.failureOr(if (stage == JobStage.DECOMPILING) JobFailure.ENGINE else JobFailure.OUTPUT)
                    failure = reason
                    Log.w("DecompileJobStore", "${job.engine.name} ${job.inputFormat} failed during $stage ($reason)")
                    null
                } finally {
                    input.deleteRecursively()
                    work.deleteRecursively()
                }

                access {
                    val state = read()
                    val current = checkNotNull(state.job?.takeIf { it.id == id })
                    if (!current.phase.isActive) return@access
                    if (current.phase == JobPhase.RUNNING && candidate != null) {
                        val destination = sourcesDirectory(id)
                        try {
                            Files.move(sources.toPath(), destination.toPath(), ATOMIC_MOVE)
                            val finished = state.copy(job = current.copy(phase = JobPhase.SUCCEEDED))
                            saveResults(finished, trimHistory(listOf(candidate) + state.results.map(::measureOlderResult)))
                            return@access
                        } catch (error: IOException) {
                            failure = error.failureOr(JobFailure.OUTPUT)
                            destination.deleteRecursively()
                        }
                    }
                    sources.deleteRecursively()
                    val terminal = if (current.phase == JobPhase.CANCELLING) {
                        current.copy(phase = JobPhase.CANCELLED)
                    } else {
                        current.copy(phase = JobPhase.FAILED, failure = failure ?: JobFailure.OUTPUT)
                    }
                    write(state.copy(job = terminal))
                }
                sources.deleteRecursively()
            }
        }
    }

    private fun advanceStage(id: UUID, stage: JobStage): Boolean = access {
        val state = read()
        val job = state.job?.takeIf { it.id == id && it.phase == JobPhase.RUNNING } ?: return@access false
        write(state.copy(job = job.copy(stage = stage)))
        true
    }

    fun recordClassProgress(id: UUID, processed: Int, total: Int) = access {
        val state = read()
        val current = state.job?.takeIf { it.id == id && it.phase == JobPhase.RUNNING && it.stage == JobStage.DECOMPILING }
            ?: return@access
        if (total > 0 && processed in 0..total) {
            write(state.copy(job = current.copy(processedClasses = processed, totalClasses = total)))
        }
    }

    private fun Throwable.failureOr(fallback: JobFailure): JobFailure =
        if (isInsufficientStorage()) JobFailure.LOW_STORAGE else fallback

    fun recordMemoryFailure(id: UUID) = access {
        val state = read()
        val job = state.job?.takeIf { it.id == id && it.phase.isActive } ?: return@access
        val phase = if (job.phase == JobPhase.CANCELLING) JobPhase.CANCELLED else JobPhase.OUT_OF_MEMORY
        write(state.copy(job = job.copy(phase = phase)))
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

    private fun sourcesDirectory(id: UUID): File = jobDirectory(id).resolve("sources")

    private fun leasePath(id: UUID): Path = jobDirectory(id).resolve("result.lock").toPath().toAbsolutePath().normalize()

    private fun retainedInputName(format: InputFormat, apkCount: Int): String =
        if (apkCount == 1) "input.${format.extension}" else "input.apks"

    private fun isResultOpen(id: UUID): Boolean {
        val path = leasePath(id)
        if (resultLeases.containsKey(path)) return true
        return try {
            FileChannel.open(path, WRITE).use { file ->
                val lock = file.tryLock() ?: return true
                lock.release()
                false
            }
        } catch (_: NoSuchFileException) {
            false
        }
    }

    private fun trimHistory(results: List<DecompileResult>): List<DecompileResult> {
        val latest = results.firstOrNull() ?: return results
        val retained = mutableListOf(latest)
        var remainingSlots = RESULT_HISTORY_LIMIT - 1
        var remainingBytes = OLDER_RESULTS_LIMIT_BYTES
        for (result in results.drop(1)) {
            val bytes = result.sourceBytes ?: OLDER_RESULTS_LIMIT_BYTES
            if (remainingSlots > 0 && bytes <= remainingBytes) {
                retained += result
                remainingSlots--
                remainingBytes -= bytes
            } else if (isResultOpen(result.id)) {
                retained += result
            }
        }
        return retained
    }

    private fun saveResults(state: JobSnapshot, results: List<DecompileResult>): JobSnapshot {
        val snapshot = state.copy(results = results)
        // The index must stop referencing a result before its sources can be removed.
        write(snapshot)
        val retained = results.mapTo(mutableSetOf(), DecompileResult::id)
        for (result in state.results) {
            if (result.id !in retained) jobDirectory(result.id).deleteRecursively()
        }
        return snapshot
    }

    private fun removeOrphans(state: JobSnapshot) {
        val keep = state.results.mapTo(mutableSetOf()) { it.id.toString() }
        state.job?.takeIf { it.phase.isActive }?.let { keep += it.id.toString() }
        Files.newDirectoryStream(root.toPath()).use { entries ->
            for (path in entries) {
                val name = path.fileName.toString()
                if (JOB_DIRECTORY.matches(name) && name !in keep) path.toFile().deleteRecursively()
            }
        }
    }

    private fun retainInput(input: StagedInput, target: File, context: CoroutineContext) {
        if (input.sizeBytes !in 1..STAGED_INPUT_LIMIT_BYTES) throw IOException("Invalid staged input size")
        val files = input.files
        var remaining = input.sizeBytes
        val sizes = files.map { source ->
            val attrs = Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val size = attrs.size()
            if (!attrs.isRegularFile || size !in 1..remaining) throw IOException("Staged input size changed")
            remaining -= size
            size
        }
        if (remaining != 0L) throw IOException("Staged input size changed")
        val targets = if (input.apkCount == 1) {
            listOf(target)
        } else {
            Files.createDirectory(target.toPath())
            apkParts(target, input.apkCount)
        }
        files.indices.forEach { index -> retainFile(files[index], targets[index], sizes[index], context) }
    }

    private fun retainFile(sourceFile: File, target: File, expectedSize: Long, context: CoroutineContext) {
        context.ensureActive()
        try {
            Files.createLink(target.toPath(), sourceFile.toPath())
            return
        } catch (error: IOException) {
            if (error.isInsufficientStorage()) throw error
            // The staging volume may forbid hard links.
        } catch (_: UnsupportedOperationException) {
        }
        requireStorageSpace(checkNotNull(target.parentFile), expectedSize)
        sourceFile.inputStream().use { source ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    context.ensureActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > expectedSize) throw IOException("Staged input grew during copy")
                    output.write(buffer, 0, count)
                }
                if (size != expectedSize) throw IOException("Staged input shrank during copy")
                output.fd.sync()
            }
        }
    }

    private fun measureOlderResult(result: DecompileResult): DecompileResult {
        if (result.sourceBytes != null) return result
        return try {
            result.copy(sourceBytes = measureSources(sourcesDirectory(result.id), result.fileCount))
        } catch (_: IOException) {
            result
        } catch (_: UncheckedIOException) {
            result
        }
    }

    private fun measureSources(directory: File, expectedCount: Int): Long {
        var count = 0
        var sourceBytes = 0L
        Files.walk(directory.toPath()).use { paths ->
            for (path in paths) {
                val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (attributes.isDirectory) continue
                if (!attributes.isRegularFile || !path.fileName.toString().endsWith(".java") || attributes.size() == 0L) {
                    throw IOException("Invalid Java source output")
                }
                sourceBytes += attributes.size()
                count++
            }
        }
        if (count == 0 || count != expectedCount) throw IOException("Java source count mismatch")
        return sourceBytes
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
            val legacy = !it.has("inputFormat") && !it.has("engine")
            DecompileJob(
                id = UUID.fromString(it.getString("id")),
                inputName = it.getString("inputName"),
                inputFormat = if (legacy) InputFormat.JAR else InputFormat.valueOf(it.getString("inputFormat")),
                engine = if (legacy) JobEngine.CFR else JobEngine.valueOf(it.getString("engine")),
                phase = JobPhase.valueOf(it.getString("phase")),
                queuedAt = it.getLong("queuedAt"),
                apkCount = if (it.has("apkCount")) it.getInt("apkCount") else 1,
                stage = JobStage.entries.firstOrNull { stage -> stage.name == it.optString("stage") },
                failure = JobFailure.entries.firstOrNull { failure -> failure.name == it.optString("failure") },
                inputId = it.optString("inputId").takeIf(String::isNotEmpty)?.let(UUID::fromString),
                processedClasses = it.optInt("processedClasses", -1).takeIf { count -> count >= 0 },
                totalClasses = it.optInt("totalClasses", 0).takeIf { count -> count > 0 },
            )
        }
        val results = if (json.has("results")) {
            val entries = json.getJSONArray("results")
            List(entries.length()) { index -> readResult(entries.getJSONObject(index)) }
        } else {
            listOfNotNull(json.optJSONObject("result")?.let(::readResult))
        }
        require(results.distinctBy(DecompileResult::id).size == results.size)
        JobSnapshot(job, results)
    } catch (_: NoSuchFileException) {
        JobSnapshot()
    } catch (error: JSONException) {
        throw IOException("Invalid decompilation state", error)
    } catch (error: IllegalArgumentException) {
        throw IOException("Invalid decompilation state", error)
    }

    private fun readResult(json: JSONObject) = DecompileResult(
        id = UUID.fromString(json.getString("id")),
        inputName = json.getString("inputName"),
        fileCount = json.getInt("fileCount"),
        sourceBytes = if (json.has("sourceBytes")) json.getLong("sourceBytes") else null,
        completedAt = if (json.has("completedAt")) json.getLong("completedAt") else null,
        engine = if (json.has("engine")) JobEngine.valueOf(json.getString("engine")) else null,
        elapsedMillis = json.optLong("elapsedMillis", -1).takeIf { it >= 0 },
    )

    private fun write(state: JobSnapshot) {
        val json = JSONObject()
        state.job?.let { job ->
            json.put("job", JSONObject().put("id", job.id.toString()).put("inputName", job.inputName)
                .put("inputFormat", job.inputFormat.name).put("engine", job.engine.name)
                .put("phase", job.phase.name).put("queuedAt", job.queuedAt).apply {
                    if (job.apkCount > 1) put("apkCount", job.apkCount)
                    job.stage?.let { put("stage", it.name) }
                    job.failure?.let { put("failure", it.name) }
                    job.inputId?.let { put("inputId", it.toString()) }
                    job.processedClasses?.let { put("processedClasses", it) }
                    job.totalClasses?.let { put("totalClasses", it) }
                })
        }
        json.put("results", JSONArray(state.results.map { result ->
            JSONObject().put("id", result.id.toString()).put("inputName", result.inputName)
                .put("fileCount", result.fileCount).put("sourceBytes", result.sourceBytes)
                .put("completedAt", result.completedAt).put("engine", result.engine?.name)
                .put("elapsedMillis", result.elapsedMillis)
        }))
        val pending = root.resolve("state.part")
        pending.outputStream().use { output ->
            output.write(json.toString().toByteArray())
            output.fd.sync()
        }
        Files.move(pending.toPath(), root.resolve("state.json").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private class ResultLease(val file: RandomAccessFile, var readers: Int = 0)

    private companion object {
        const val WORKER_LOCK = "worker.lock"
        const val PENDING_SOURCES = "sources.part"
        const val START_TIMEOUT_MS = 30_000L
        val JOB_DIRECTORY = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val processLock = Any()
        val preparationLock = ReentrantLock()
        // Browsing and export share one channel because a JVM cannot take overlapping file locks.
        val resultLeases = mutableMapOf<Path, ResultLease>()
    }
}
