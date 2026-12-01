package com.njlabs.showjava.jobs

import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import com.njlabs.showjava.R
import com.njlabs.showjava.decompiler.CfrEngine
import com.njlabs.showjava.decompiler.DEOBFUSCATION_MAPPING_LIMIT_BYTES
import com.njlabs.showjava.decompiler.DecompilerEngine
import com.njlabs.showjava.decompiler.InvalidDeobfuscationMappingException
import com.njlabs.showjava.decompiler.JadxEngine
import com.njlabs.showjava.decompiler.VineflowerEngine
import com.njlabs.showjava.inspection.FindingState
import com.njlabs.showjava.inspection.InspectionInput
import com.njlabs.showjava.inspection.InspectionInputPart
import com.njlabs.showjava.inspection.InspectionJson
import com.njlabs.showjava.inspection.InspectionLimitException
import com.njlabs.showjava.inspection.InspectionOrigin
import com.njlabs.showjava.inspection.InspectionReport
import com.njlabs.showjava.inspection.redactInspectionText
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.MAX_APK_PARTS
import com.njlabs.showjava.storage.MappingFormat
import com.njlabs.showjava.storage.STAGED_INPUT_LIMIT_BYTES
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedMapping
import com.njlabs.showjava.storage.apkParts
import com.njlabs.showjava.storage.isInsufficientStorage
import com.njlabs.showjava.storage.requireStorageSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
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
import kotlin.math.ceil
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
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
    val engine: JobEngine?,
    val phase: JobPhase,
    val queuedAt: Long,
    val apkCount: Int = 1,
    val stage: JobStage? = null,
    val failure: JobFailure? = null,
    val inputId: UUID? = null,
    val processedClasses: Int? = null,
    val totalClasses: Int? = null,
    val apkPartNames: List<String> = emptyList(),
    val installedPackage: String? = null,
    val expandedDex: Boolean = false,
    val estimatedSecondsRemaining: Long? = null,
    val deobfuscationEnabled: Boolean = false,
    val mappingFormat: MappingFormat? = null,
) {
    val isInspection: Boolean get() = engine == null

    init {
        require(engine?.supports(inputFormat) ?: (inputFormat == InputFormat.APK))
        require(apkCount in 1..MAX_APK_PARTS && (apkCount == 1 || inputFormat == InputFormat.APK))
        require(apkPartNames.size <= apkCount && (!expandedDex || isInspection))
        require(!isInspection || !deobfuscationEnabled)
        require(mappingFormat == null || engine == JobEngine.JADX)
    }
}

internal sealed interface PublishedArtifact {
    val id: UUID
    val inputName: String
    val storageBytes: Long?
    val completedAt: Long?
}

internal data class DecompileResult(
    override val id: UUID,
    override val inputName: String,
    val fileCount: Int,
    val sourceBytes: Long?,
    override val completedAt: Long?,
    val engine: JobEngine?,
    val elapsedMillis: Long? = null,
    val inputId: UUID? = null,
    val deobfuscationEnabled: Boolean = false,
    val deobfuscationMappingUsed: Boolean = false,
) : PublishedArtifact {
    override val storageBytes: Long? get() = sourceBytes
}

internal data class InspectionResult(
    override val id: UUID,
    override val inputName: String,
    override val storageBytes: Long,
    override val completedAt: Long,
    val packageName: String?,
    val version: String?,
    val reviewCount: Int,
    val origin: InspectionOrigin? = null,
) : PublishedArtifact

internal data class JobSnapshot(val job: DecompileJob? = null, val artifacts: List<PublishedArtifact> = emptyList()) {
    val results: List<DecompileResult> get() = artifacts.filterIsInstance<DecompileResult>()
    val result: DecompileResult? get() = results.firstOrNull()
}

internal const val RESULT_HISTORY_LIMIT = 10
internal const val OLDER_RESULTS_LIMIT_BYTES = 256L * 1024 * 1024

internal enum class DeleteResultOutcome { DELETED, MISSING, IN_USE }

internal class OpenResult(val result: DecompileResult, private val release: () -> Unit) : Closeable {
    override fun close() = release()
}

internal class OpenInspection(
    val report: InspectionReport,
    val origin: InspectionOrigin?,
    private val release: () -> Unit,
) : Closeable {
    override fun close() = release()
}

internal class DecompileJobStore(private val root: File, private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime) {
    private var swept = false
    private val preparingInput get() = root.resolve("input.part")

    fun snapshot(): JobSnapshot {
        if (preparingInput.exists()) tryWithPreparation { preparingInput.deleteRecursively() }
        return access {
            val state = recover(read())
            val retained = trimHistory(state.artifacts)
            val snapshot = if (retained == state.artifacts) state else saveResults(state, retained)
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
        OpenResult(result, acquireResultLease(id))
    }

    fun openInspection(id: UUID): OpenInspection? = access {
        val result = read().artifacts.filterIsInstance<InspectionResult>().firstOrNull { it.id == id }
            ?: return@access null
        val path = jobDirectory(id).resolve(INSPECTION_REPORT).toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@access null
        val release = acquireResultLease(id)
        try {
            val bytes = ByteArray(result.storageBytes.toInt())
            DataInputStream(Files.newInputStream(path)).use {
                it.readFully(bytes)
                if (it.read() != -1) throw IOException("Inspection report size changed")
            }
            OpenInspection(InspectionJson.decode(bytes), result.origin, release)
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    fun <T> tryWhileIdle(operation: () -> T): T? = tryWithPreparation {
        if (access { recover(read()).job?.phase?.isActive == true }) null else operation()
    }

    private fun acquireResultLease(id: UUID): () -> Unit {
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
        return {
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
        if (state.artifacts.none { it.id == id }) return@access DeleteResultOutcome.MISSING
        if (isResultOpen(id)) return@access DeleteResultOutcome.IN_USE
        saveResults(state, state.artifacts.filterNot { it.id == id })
        DeleteResultOutcome.DELETED
    }

    suspend fun enqueue(
        input: StagedInput,
        engine: JobEngine?,
        expandedDex: Boolean = false,
        deobfuscationEnabled: Boolean = false,
        mapping: StagedMapping? = null,
    ): UUID? = withContext(Dispatchers.IO) {
        require(engine?.supports(input.format) ?: (input.format == InputFormat.APK))
        require(engine != null || !deobfuscationEnabled)
        require(mapping == null || engine == JobEngine.JADX)
        val context = currentCoroutineContext()
        val started = TimeSource.Monotonic.markNow()
        fun prepare(): UUID? {
            context.ensureActive()
            val available = access {
                val previous = recover(read())
                if (previous.job?.phase?.isActive == true) return@access false
                removeOrphans(previous)
                true
            }
            if (!available) return null

            val pending = preparingInput
            pending.deleteRecursively()
            Files.createDirectory(pending.toPath())
            return try {
                retainInput(input, pending.resolve(retainedInputName(input.format, input.apkCount)), context)
                if (mapping != null) {
                    val work = Files.createDirectory(pending.resolve("work").toPath()).toFile()
                    val attrs = Files.readAttributes(mapping.file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (!attrs.isRegularFile || attrs.size() != mapping.sizeBytes ||
                        mapping.sizeBytes !in 1..DEOBFUSCATION_MAPPING_LIMIT_BYTES
                    ) throw InvalidDeobfuscationMappingException()
                    val target = mapping.format.retainedFile(work)
                    retainFile(mapping.file, target, mapping.sizeBytes, context, allowLink = false)
                    if (!target.setReadOnly()) throw IOException("Could not make the retained mapping read-only")
                }
                access {
                    val previous = recover(read())
                    if (previous.job?.phase?.isActive == true) return@access null
                    context.ensureActive()
                    val id = UUID.randomUUID()
                    val directory = jobDirectory(id)
                    val job = DecompileJob(
                        id, if (engine == null) redactInspectionText(input.displayName) else input.displayName,
                        input.format, engine, JobPhase.QUEUED, elapsedRealtime(),
                        input.apkCount, stage = JobStage.STARTING, inputId = input.id,
                        apkPartNames = if (engine == null) input.apkPartNames.map(::redactInspectionText) else emptyList(),
                        installedPackage = input.packageName.takeIf { engine == null },
                        expandedDex = expandedDex,
                        deobfuscationEnabled = deobfuscationEnabled,
                        mappingFormat = mapping?.format,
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
        var result = tryWithPreparation { Result.success(prepare()) }
        while (result == null && started.elapsedNow() < 30.seconds) {
            delay(100)
            result = tryWithPreparation { Result.success(prepare()) }
        }
        val queued = result ?: throw IOException("Could not acquire the APK operation lock")
        queued.getOrThrow()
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

    fun isInspectionJob(id: UUID): Boolean = access {
        read().job?.let { it.id == id && it.isInspection } == true
    }

    fun run(id: UUID, decompile: (DecompileJob, List<File>, File, File) -> Int) =
        runJob(id, JobStage.DECOMPILING) { job, files, pending, work, started ->
            Files.createDirectory(pending.toPath())
            val mapping = job.mappingFormat?.retainedFile(work)
            if (mapping == null) {
                Files.createDirectory(work.toPath())
            } else if (!Files.isRegularFile(mapping.toPath(), NOFOLLOW_LINKS) ||
                mapping.length() !in 1..DEOBFUSCATION_MAPPING_LIMIT_BYTES
            ) {
                throw InvalidDeobfuscationMappingException()
            }
            val fileCount = decompile(job, files, pending, work)
            if (!advanceStage(id, JobStage.SAVING)) return@runJob null
            val sourceBytes = measureSources(pending, fileCount)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            DecompileResult(
                id, job.inputName, fileCount, sourceBytes, System.currentTimeMillis(), job.engine, elapsedMillis, job.inputId,
                deobfuscationEnabled = job.deobfuscationEnabled, deobfuscationMappingUsed = mapping != null,
            )
        }

    fun runInspection(
        id: UUID,
        inspect: (InspectionInput, Boolean, () -> Unit, (Int, Int) -> Unit) -> InspectionReport,
    ) = runJob(id, JobStage.INSPECTING) { job, files, pending, _, _ ->
        val input = InspectionInput(
            checkNotNull(job.inputId).toString(), job.inputName, job.installedPackage,
            files.mapIndexed { ordinal, file ->
                val name = job.apkPartNames.getOrNull(ordinal) ?: if (files.size == 1) job.inputName else file.name
                val available = file.takeIf { Files.exists(it.toPath(), NOFOLLOW_LINKS) }
                InspectionInputPart(ordinal, name, available)
            },
        )
        var lastCheck = System.nanoTime() - INSPECTION_CANCEL_CHECK_NANOS
        val checkpoint = {
            val now = System.nanoTime()
            if (now - lastCheck >= INSPECTION_CANCEL_CHECK_NANOS) {
                lastCheck = now
                val active = access { read().job?.let { it.id == id && it.phase == JobPhase.RUNNING } == true }
                if (!active) throw CancellationException()
            }
        }
        val report = inspect(input, job.expandedDex, checkpoint) { done, total ->
            recordProgress(id, JobStage.INSPECTING, done, total)
        }
        if (!advanceStage(id, JobStage.SAVING)) return@runJob null
        val encoded = InspectionJson.encode(report)
        pending.outputStream().use { output ->
            output.write(encoded)
            output.fd.sync()
        }
        InspectionResult(
            id, redactInspectionText(report.displayName), encoded.size.toLong(), System.currentTimeMillis(),
            report.packageName?.let(::redactInspectionText), report.version?.let(::redactInspectionText),
            report.findings.count { it.state == FindingState.REVIEW },
            InspectionOrigin(job.installedPackage),
        )
    }

    private fun runJob(
        id: UUID,
        scanning: JobStage,
        prepare: (DecompileJob, List<File>, File, File, Long) -> PublishedArtifact?,
    ) {
        RandomAccessFile(root.resolve(WORKER_LOCK), "rw").use { lease ->
            val (job, lock) = access {
                val state = read()
                val job = state.job?.takeIf {
                    it.id == id && it.phase == JobPhase.QUEUED && it.isInspection == (scanning == JobStage.INSPECTING)
                }?.copy(phase = JobPhase.RUNNING, stage = JobStage.STARTING) ?: return@access null
                val acquired = lease.channel.tryLock() ?: return@access null
                write(state.copy(job = job))
                job to acquired
            } ?: return

            lock.use {
                val started = System.nanoTime()
                val directory = jobDirectory(id)
                val input = directory.resolve(retainedInputName(job.inputFormat, job.apkCount))
                val artifactName = if (job.isInspection) INSPECTION_REPORT else "sources"
                val pending = directory.resolve("$artifactName.part")
                val work = directory.resolve("work")
                var failure: JobFailure? = null
                val candidate = try {
                    val files = if (job.apkCount == 1) listOf(input) else apkParts(input, job.apkCount)
                    if (!job.isInspection && files.any { !Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) || !it.canRead() }) {
                        failure = JobFailure.INPUT_UNREADABLE
                        null
                    } else if (advanceStage(id, scanning)) {
                        prepare(job, files, pending, work, started)
                    } else {
                        null
                    }
                } catch (_: CancellationException) {
                    null
                } catch (error: OutOfMemoryError) {
                    // Worker-death recovery still applies if there is too little heap to record the failure.
                    runCatching {
                        recordMemoryFailure(id)
                        directory.deleteRecursively()
                    }
                    throw error
                } catch (error: Exception) {
                    if (error !is IOException && error !is RuntimeException) throw error
                    val stage = access { read().job?.stage }
                    val fallback = when {
                        error is InspectionLimitException -> JobFailure.SCAN_LIMIT
                        error is InvalidDeobfuscationMappingException -> JobFailure.MAPPING
                        stage == JobStage.DECOMPILING -> JobFailure.ENGINE
                        stage == JobStage.INSPECTING -> JobFailure.INSPECTION
                        else -> JobFailure.OUTPUT
                    }
                    val reason = error.failureOr(fallback)
                    failure = reason
                    if (error !is InspectionLimitException && error !is InvalidDeobfuscationMappingException) {
                        Log.w("DecompileJobStore", "${job.engine?.name ?: "APK inspection"} ${job.inputFormat} failed during $stage ($reason)")
                    }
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
                        val destination = directory.resolve(artifactName)
                        try {
                            Files.move(pending.toPath(), destination.toPath(), ATOMIC_MOVE)
                            val finished = state.copy(job = current.copy(phase = JobPhase.SUCCEEDED))
                            saveResults(finished, trimHistory(listOf(candidate) + state.artifacts.map { if (it is DecompileResult) measureOlderResult(it) else it }))
                            return@access
                        } catch (error: IOException) {
                            failure = error.failureOr(JobFailure.OUTPUT)
                            destination.deleteRecursively()
                        }
                    }
                    pending.deleteRecursively()
                    val terminal = if (current.phase == JobPhase.CANCELLING) {
                        current.copy(phase = JobPhase.CANCELLED)
                    } else {
                        current.copy(phase = JobPhase.FAILED, failure = failure ?: JobFailure.OUTPUT)
                    }
                    write(state.copy(job = terminal))
                }
                pending.deleteRecursively()
            }
        }
    }

    private fun advanceStage(id: UUID, stage: JobStage): Boolean = access {
        val state = read()
        val job = state.job?.takeIf { it.id == id && it.phase == JobPhase.RUNNING } ?: return@access false
        write(state.copy(job = job.copy(stage = stage)))
        true
    }

    fun recordClassProgress(id: UUID, processed: Int, total: Int, elapsedMillis: Long?) {
        val remaining = if (processed in 1 until total && elapsedMillis != null && elapsedMillis > 0) {
            ceil(elapsedMillis / 1_000.0 * (total - processed) / processed).toLong()
        } else {
            null
        }
        recordProgress(id, JobStage.DECOMPILING, processed, total, remaining)
    }

    private fun recordProgress(
        id: UUID,
        stage: JobStage,
        processed: Int,
        total: Int,
        estimatedSecondsRemaining: Long? = null,
    ) = access {
        val state = read()
        val current = state.job?.takeIf { it.id == id && it.phase == JobPhase.RUNNING && it.stage == stage }
            ?: return@access
        if (total > 0 && processed in 0..total) {
            write(state.copy(job = current.copy(
                processedClasses = processed, totalClasses = total, estimatedSecondsRemaining = estimatedSecondsRemaining,
            )))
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
                if (elapsedRealtime() - job.queuedAt in 0 until START_TIMEOUT_MS) return state
                JobPhase.INTERRUPTED
            }
            JobPhase.RUNNING, JobPhase.CANCELLING -> {
                // Android releases the lease on process death, including SIGKILL and OOM.
                try {
                    RandomAccessFile(root.resolve(WORKER_LOCK), "rw").use { lease ->
                        val free = lease.channel.tryLock() ?: return state
                        free.release()
                    }
                } catch (_: OverlappingFileLockException) {
                    return state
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

    private fun trimHistory(results: List<PublishedArtifact>): List<PublishedArtifact> {
        val latest = results.firstOrNull() ?: return results
        val retained = mutableListOf(latest)
        var remainingSlots = RESULT_HISTORY_LIMIT - 1
        var remainingBytes = OLDER_RESULTS_LIMIT_BYTES
        for (result in results.drop(1)) {
            val bytes = result.storageBytes ?: OLDER_RESULTS_LIMIT_BYTES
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

    private fun saveResults(state: JobSnapshot, results: List<PublishedArtifact>): JobSnapshot {
        val snapshot = state.copy(artifacts = results)
        // The index must stop referencing a result before its sources can be removed.
        write(snapshot)
        val retained = results.mapTo(mutableSetOf(), PublishedArtifact::id)
        for (result in state.artifacts) {
            if (result.id !in retained) jobDirectory(result.id).deleteRecursively()
        }
        return snapshot
    }

    private fun removeOrphans(state: JobSnapshot) {
        val keep = state.artifacts.mapTo(mutableSetOf()) { it.id.toString() }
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

    private fun retainFile(sourceFile: File, target: File, expectedSize: Long, context: CoroutineContext, allowLink: Boolean = true) {
        context.ensureActive()
        if (allowLink) {
            try {
                Files.createLink(target.toPath(), sourceFile.toPath())
                return
            } catch (error: IOException) {
                if (error.isInsufficientStorage()) throw error
                // The staging volume may forbid hard links.
            } catch (_: UnsupportedOperationException) {
            }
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
            val inspection = it.optString("kind") == "inspection"
            val partNames = it.optJSONArray("apkPartNames")
            DecompileJob(
                id = UUID.fromString(it.getString("id")),
                inputName = it.getString("inputName"),
                inputFormat = if (legacy) InputFormat.JAR else InputFormat.valueOf(it.getString("inputFormat")),
                engine = when {
                    inspection -> null
                    legacy -> JobEngine.CFR
                    else -> JobEngine.valueOf(it.getString("engine"))
                },
                phase = JobPhase.valueOf(it.getString("phase")),
                queuedAt = it.getLong("queuedAt"),
                apkCount = if (it.has("apkCount")) it.getInt("apkCount") else 1,
                stage = JobStage.entries.firstOrNull { stage -> stage.name == it.optString("stage") },
                failure = JobFailure.entries.firstOrNull { failure -> failure.name == it.optString("failure") },
                inputId = it.optString("inputId").takeIf(String::isNotEmpty)?.let(UUID::fromString),
                processedClasses = it.optInt("processedClasses", -1).takeIf { count -> count >= 0 },
                totalClasses = it.optInt("totalClasses", 0).takeIf { count -> count > 0 },
                apkPartNames = partNames?.let { names -> List(names.length(), names::getString) }.orEmpty(),
                installedPackage = it.optString("installedPackage").ifEmpty { null },
                expandedDex = it.optBoolean("expandedDex"),
                estimatedSecondsRemaining = it.optLong("estimatedSecondsRemaining", 0).takeIf { seconds -> seconds > 0 },
                deobfuscationEnabled = it.optBoolean("deobfuscationEnabled"),
                mappingFormat = it.optString("mappingFormat").ifEmpty { null }?.let(MappingFormat::valueOf),
            )
        }
        val results = if (json.has("results")) {
            val entries = json.getJSONArray("results")
            List(entries.length()) { index -> readResult(entries.getJSONObject(index)) }
        } else {
            listOfNotNull(json.optJSONObject("result")?.let(::readResult))
        }
        require(results.distinctBy(PublishedArtifact::id).size == results.size)
        JobSnapshot(job, results)
    } catch (_: NoSuchFileException) {
        JobSnapshot()
    } catch (error: JSONException) {
        throw IOException("Invalid decompilation state", error)
    } catch (error: IllegalArgumentException) {
        throw IOException("Invalid decompilation state", error)
    }

    private fun readResult(json: JSONObject): PublishedArtifact {
        if (json.optString("kind") == "inspection") {
            return InspectionResult(
                id = UUID.fromString(json.getString("id")),
                inputName = json.getString("inputName"),
                storageBytes = json.getLong("storageBytes").also { require(it in 1..InspectionJson.MAX_BYTES.toLong()) },
                completedAt = json.getLong("completedAt"),
                packageName = json.optString("packageName").ifEmpty { null },
                version = json.optString("version").ifEmpty { null },
                reviewCount = json.getInt("reviewCount").also { require(it >= 0) },
                origin = if (json.has("installedPackage")) {
                    InspectionOrigin(json.optString("installedPackage").ifEmpty { null })
                } else null,
            )
        }
        return DecompileResult(
            id = UUID.fromString(json.getString("id")),
            inputName = json.getString("inputName"),
            fileCount = json.getInt("fileCount"),
            sourceBytes = if (json.has("sourceBytes")) json.getLong("sourceBytes") else null,
            completedAt = if (json.has("completedAt")) json.getLong("completedAt") else null,
            engine = if (json.has("engine")) JobEngine.valueOf(json.getString("engine")) else null,
            elapsedMillis = json.optLong("elapsedMillis", -1).takeIf { it >= 0 },
            inputId = json.optString("inputId").ifEmpty { null }?.let(UUID::fromString),
            deobfuscationEnabled = json.optBoolean("deobfuscationEnabled"),
            deobfuscationMappingUsed = json.optBoolean("deobfuscationMappingUsed"),
        )
    }

    private fun write(state: JobSnapshot) {
        val json = JSONObject()
        state.job?.let { job ->
            json.put("job", JSONObject().put("id", job.id.toString()).put("inputName", job.inputName)
                .put("inputFormat", job.inputFormat.name).put("engine", job.engine?.name)
                .put("phase", job.phase.name).put("queuedAt", job.queuedAt).apply {
                    if (job.isInspection) {
                        put("kind", "inspection")
                        put("apkPartNames", JSONArray(job.apkPartNames))
                        put("installedPackage", job.installedPackage)
                        if (job.expandedDex) put("expandedDex", true)
                    }
                    if (job.apkCount > 1) put("apkCount", job.apkCount)
                    job.stage?.let { put("stage", it.name) }
                    job.failure?.let { put("failure", it.name) }
                    job.inputId?.let { put("inputId", it.toString()) }
                    job.processedClasses?.let { put("processedClasses", it) }
                    job.totalClasses?.let { put("totalClasses", it) }
                    job.estimatedSecondsRemaining?.let { put("estimatedSecondsRemaining", it) }
                    if (job.deobfuscationEnabled) put("deobfuscationEnabled", true)
                    job.mappingFormat?.let { put("mappingFormat", it.name) }
                })
        }
        json.put("results", JSONArray(state.artifacts.map { result ->
            JSONObject().put("id", result.id.toString()).put("inputName", result.inputName)
                .put("completedAt", result.completedAt).apply {
                    when (result) {
                        is DecompileResult -> put("fileCount", result.fileCount).put("sourceBytes", result.sourceBytes)
                            .put("engine", result.engine?.name).put("elapsedMillis", result.elapsedMillis)
                            .put("inputId", result.inputId?.toString()).apply {
                                if (result.deobfuscationEnabled) put("deobfuscationEnabled", true)
                                if (result.deobfuscationMappingUsed) put("deobfuscationMappingUsed", true)
                            }
                        is InspectionResult -> put("kind", "inspection").put("storageBytes", result.storageBytes)
                            .put("packageName", result.packageName).put("version", result.version).put("reviewCount", result.reviewCount)
                            .put("installedPackage", result.origin?.let { it.installedPackage.orEmpty() })
                    }
                }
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
        const val INSPECTION_REPORT = "inspection.json"
        const val INSPECTION_CANCEL_CHECK_NANOS = 100_000_000L
        const val START_TIMEOUT_MS = 30_000L
        val JOB_DIRECTORY = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val processLock = Any()
        val preparationLock = ReentrantLock()
        // Browsing and export share one channel because a JVM cannot take overlapping file locks.
        val resultLeases = mutableMapOf<Path, ResultLease>()
    }
}
