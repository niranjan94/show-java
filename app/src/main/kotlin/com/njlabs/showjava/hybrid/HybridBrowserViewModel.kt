package com.njlabs.showjava.hybrid

import android.net.Uri
import android.os.CancellationSignal
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.njlabs.showjava.InputUiState
import com.njlabs.showjava.R
import com.njlabs.showjava.hybrid.hermes.HermesWorkerClient
import com.njlabs.showjava.inspection.InspectionLimitException
import com.njlabs.showjava.jobs.DecompileJobStore
import com.njlabs.showjava.results.ZipExportOutcome
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedInputStore
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal enum class HybridBrowserPhase { LOADING, BUSY, SCANNING, READY, MISSING }

internal data class HybridBrowserState(
    val input: StagedInput? = null,
    val phase: HybridBrowserPhase = HybridBrowserPhase.LOADING,
    val scan: HybridScan? = null,
    val replaced: Boolean = false,
)

internal data class HybridExportState(
    val pickerOpen: Boolean = false,
    val exporting: Boolean = false,
    val message: Int? = null,
)

internal class HybridBrowserViewModel(
    private val id: UUID,
    private val store: StagedInputStore,
    private val jobs: DecompileJobStore,
    private val exportRecovery: HybridExportRecovery,
    private val hermesWorker: HermesWorkerClient,
    stagedInput: StateFlow<InputUiState>,
) : ViewModel() {
    private val mutableState = MutableStateFlow(HybridBrowserState())
    val state = mutableState.asStateFlow()
    private val mutableExportState = MutableStateFlow(HybridExportState())
    val exportState = mutableExportState.asStateFlow()
    private val scanCancelled = AtomicBoolean()
    private var scanJob: Job? = null
    private var pendingExport: HybridExportRequest? = null
    private var exportCancellation: CancellationSignal? = null
    @Volatile private var hermesText: HermesText? = null

    init {
        retry()
        viewModelScope.launch {
            var observedSnapshot = false
            stagedInput.collect { selected ->
                if (selected.input?.id == id) observedSnapshot = true
                if (observedSnapshot && !selected.busy && selected.input?.id != id) {
                    markMissing(replaced = selected.input != null)
                }
            }
        }
    }

    fun retry() {
        if (scanJob?.isActive == true || state.value.phase == HybridBrowserPhase.MISSING) return
        scanCancelled.set(false)
        scanJob = viewModelScope.launch {
            try {
                while (true) {
                    val result = store.withInput(id) { input ->
                        if (input.format != InputFormat.APK) throw HybridInputUnavailable()
                        val context = currentCoroutineContext()
                        val initial = HybridScan(
                            HybridOutcome.SCANNING, emptyList(),
                            List(input.apkCount) { HybridPartCoverage(it, input.hybridPartName(it)) }, emptyList(),
                        )
                        if (scanCancelled.get()) return@withInput Result.success(initial.copy(outcome = HybridOutcome.CANCELLED))
                        val scan = jobs.tryWhileIdle {
                            context.ensureActive()
                            publish(input, HybridBrowserPhase.SCANNING, initial)
                            scanHybrid(input, context::ensureActive, scanCancelled::get, onProgress = { progress ->
                                mutableState.update { current ->
                                    if (current.phase == HybridBrowserPhase.MISSING) current else current.copy(scan = progress)
                                }
                            })
                        }
                        if (scan == null) publish(input, HybridBrowserPhase.BUSY, initial)
                        Result.success(scan)
                    } ?: throw HybridInputUnavailable()

                    val scan = result.getOrThrow()
                    if (scan != null) {
                        mutableState.update {
                            if (it.phase == HybridBrowserPhase.MISSING) it else it.copy(phase = HybridBrowserPhase.READY, scan = scan)
                        }
                        return@launch
                    }
                    delay(250)
                }
            } catch (_: HybridInputUnavailable) {
                markMissing()
            } catch (_: IOException) {
                failScan()
            } catch (_: SecurityException) {
                failScan()
            }
        }
    }

    fun cancelScan() {
        scanCancelled.set(true)
    }

    suspend fun preview(artifact: HybridArtifact, segment: Int, formatted: Boolean = false): HybridPreview =
        whileIdle { input, check -> previewHybrid(input, artifact, segment, formatted, check) }

    suspend fun loadSources(artifact: HybridArtifact, selectedMap: HybridArtifact? = null): HybridSources? =
        whileIdle { input, check -> loadHybridSources(input, artifact, selectedMap, state.value.scan?.artifacts.orEmpty(), check) }

    suspend fun previewMapSource(source: HybridMapSource, segment: Int): HybridPreview = whileIdle { _, check ->
        val bytes = source.text?.toByteArray(Charsets.UTF_8) ?: throw HybridInputUnavailable()
        previewHybridText(bytes, segment, check)
    }

    suspend fun loadHermesFunctions(artifact: HybridArtifact, start: Int): HybridHermesPage =
        hermesWhileIdle { input, check -> hermesWorker.functions(input, artifact, start, check) }

    suspend fun previewHermesFunction(artifact: HybridArtifact, functionId: Int, segment: Int): HybridPreview =
        hermesWhileIdle { input, check ->
            previewHybridText(disassembly(input, artifact, functionId, check), segment, check)
        }

    private suspend fun <T> hermesWhileIdle(work: (StagedInput, () -> Unit) -> T): T =
        try {
            whileIdle(work)
        } catch (error: InspectionLimitException) {
            throw HybridHermesException(HybridHermesFailure.LIMIT, error)
        }

    private fun disassembly(input: StagedInput, artifact: HybridArtifact, functionId: Int, check: () -> Unit): ByteArray {
        input.requireArtifact(artifact)
        check()
        hermesText?.takeIf { it.artifact == artifact.id && it.functionId == functionId }?.let { return it.bytes }
        val bytes = hermesWorker.disassemble(input, artifact, functionId, check)
        if (state.value.phase != HybridBrowserPhase.MISSING) hermesText = HermesText(artifact.id, functionId, bytes)
        return bytes
    }

    private suspend fun <T> whileIdle(work: (StagedInput, () -> Unit) -> T): T {
        val result = store.withInput(id) { input ->
            val context = currentCoroutineContext()
            jobs.tryWhileIdle { Result.success(work(input, boundedHybridCheckpoint(context::ensureActive))) }
                ?: throw HybridBusyException()
        } ?: run {
            markMissing()
            throw HybridInputUnavailable()
        }
        return result.getOrThrow()
    }

    fun prepareExport(artifacts: List<HybridArtifact>, raw: Boolean): Boolean {
        val scan = state.value.scan ?: return false
        if (artifacts.isEmpty() || raw && artifacts.size != 1 || artifacts.any { it.id.snapshot != id }) return false
        if (artifacts.sumOf { it.size } > HYBRID_OUTPUT_BYTES) {
            mutableExportState.value = HybridExportState(message = R.string.hybrid_export_limit)
            return false
        }
        return queueExport(HybridExportRequest.Packaged(scan, artifacts.toList(), raw))
    }

    fun prepareMapExport(sources: HybridSources, source: HybridMapSource): Boolean {
        val scan = state.value.scan ?: return false
        if (source.text == null || source !in sources.sources) return false
        return queueExport(HybridExportRequest.MapSource(scan, sources, source))
    }

    fun prepareHermesExport(artifact: HybridArtifact, functionId: Int): Boolean {
        val scan = state.value.scan ?: return false
        if (functionId < 0 || artifact.id.snapshot != id || artifact.kind != HybridKind.HERMES ||
            artifact.hermesForm != HermesForm.EXECUTION || artifact.hermesVersion?.let(::supportsHermes) != true
        ) return false
        return queueExport(HybridExportRequest.HermesDisassembly(scan, artifact, functionId))
    }

    private fun queueExport(request: HybridExportRequest): Boolean {
        if (pendingExport != null || exportCancellation != null || state.value.phase != HybridBrowserPhase.READY) return false
        pendingExport = request
        mutableExportState.value = HybridExportState(pickerOpen = true)
        return true
    }

    fun cancelExportPicker() {
        pendingExport = null
        mutableExportState.value = HybridExportState(message = R.string.result_export_picker_unavailable)
    }

    fun export(uri: Uri?, raw: Boolean) {
        val request = pendingExport
        pendingExport = null
        if (uri == null) {
            mutableExportState.value = HybridExportState(message = R.string.result_export_cancelled)
            return
        }
        val signal = CancellationSignal()
        exportCancellation = signal
        mutableExportState.value = HybridExportState(exporting = true)
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var message: Int? = null
            try {
                val outcome = exportRecovery.export(uri, signal) { output, check ->
                    if (request == null || raw != (request is HybridExportRequest.Packaged && request.raw)) {
                        throw HybridInputUnavailable()
                    }
                    store.withInput(id) { input ->
                        jobs.tryWhileIdle {
                            val checkpoint = boundedHybridCheckpoint(check)
                            writeHybridExport(
                                input, request, output,
                                decode = { artifact, functionId -> disassembly(input, artifact, functionId, checkpoint) },
                                check = checkpoint,
                            )
                        } ?: throw HybridBusyException()
                    } ?: throw HybridInputUnavailable()
                }
                message = when (outcome) {
                    ZipExportOutcome.SAVED -> if (raw) R.string.hybrid_export_raw_saved else R.string.result_export_saved
                    ZipExportOutcome.CANCELLED -> if (raw) R.string.hybrid_export_raw_cancelled else R.string.result_export_cancelled
                    ZipExportOutcome.CANCELLED_WITH_DOCUMENT -> if (raw) R.string.hybrid_export_raw_cancelled_with_document
                        else R.string.result_export_cancelled_with_document
                    ZipExportOutcome.FAILED -> if (raw) R.string.hybrid_export_raw_failed else R.string.result_export_failed
                    ZipExportOutcome.FAILED_WITH_DOCUMENT -> if (raw) R.string.hybrid_export_raw_failed_with_document
                        else R.string.result_export_failed_with_document
                }
            } finally {
                exportCancellation = null
                mutableExportState.value = HybridExportState(message = message)
            }
        }
    }

    fun cancelExport() {
        val signal = exportCancellation ?: return
        viewModelScope.launch(Dispatchers.IO) { signal.cancel() }
    }

    private fun markMissing(replaced: Boolean = false) {
        mutableState.update { HybridBrowserState(phase = HybridBrowserPhase.MISSING, replaced = it.replaced || replaced) }
        hermesText = null
        scanJob?.cancel()
    }

    private fun publish(input: StagedInput, phase: HybridBrowserPhase, scan: HybridScan) {
        mutableState.update { if (it.phase == HybridBrowserPhase.MISSING) it else HybridBrowserState(input, phase, scan) }
    }

    private fun failScan() {
        val current = state.value
        val previous = current.scan
        val failed = if (previous == null) {
            HybridScan(HybridOutcome.FAILED, emptyList(), emptyList(), emptyList())
        } else {
            previous.copy(
                outcome = if (previous.artifacts.isEmpty()) HybridOutcome.FAILED else HybridOutcome.PARTIAL,
                parts = previous.parts.map { if (it.scanned) it else it.copy(gaps = mapOf(HybridGap.UNREADABLE to 1)) },
            )
        }
        mutableState.value = current.copy(phase = HybridBrowserPhase.READY, scan = failed)
    }

    private data class HermesText(val artifact: HybridArtifactId, val functionId: Int, val bytes: ByteArray)
}
