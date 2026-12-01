package com.njlabs.showjava.jobs

import com.njlabs.showjava.inspection.FindingState
import com.njlabs.showjava.inspection.InspectionJson
import com.njlabs.showjava.inspection.InspectionLimitException
import com.njlabs.showjava.inspection.InspectionOrigin
import com.njlabs.showjava.inspection.SigningStatus
import com.njlabs.showjava.inspection.inspectApk
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class InspectionJobStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun publishesSignedSplitReportAndReopensItWithoutRetainedInput() {
        val root = temporary.newFolder()
        val java = addJavaHistory(root)
        val job = queue(root)
        val store = DecompileJobStore(root)
        publish(store, job)

        val restored = DecompileJobStore(root)
        val snapshot = restored.snapshot()
        assertEquals(JobPhase.SUCCEEDED, snapshot.job?.phase)
        assertEquals(2, snapshot.job?.processedClasses)
        assertEquals(2, snapshot.job?.totalClasses)
        assertNull(snapshot.job?.estimatedSecondsRemaining)
        assertEquals(listOf(job, java), snapshot.artifacts.map { it.id })
        assertFalse(root.resolve("$job/input.apks").exists())
        assertFalse(root.resolve("$job/sources").exists())
        assertNull(restored.openResult(job))
        restored.openResult(java).use { assertNotNull(it) }
        checkNotNull(restored.openInspection(job)).use { opened ->
            assertEquals(InspectionOrigin(null), opened.origin)
            assertEquals(2, opened.report.parts.size)
            assertTrue(opened.report.parts.all { it.signing?.status == SigningStatus.VERIFIED })
            assertTrue(opened.report.findings.any { it.state == FindingState.REVIEW })
            assertEquals(opened.report, InspectionJson.decode(InspectionJson.encode(opened.report)))
            assertEquals(DeleteResultOutcome.IN_USE, restored.deleteResult(job))
        }
        assertEquals(DeleteResultOutcome.DELETED, restored.deleteResult(job))
        assertNull(DecompileJobStore(root).openInspection(job))
        assertEquals(listOf(java), restored.snapshot().artifacts.map { it.id })
    }

    @Test
    fun preservesInstalledOriginInHistoryAndLeavesOlderReportsWithoutOrigin() {
        val root = temporary.newFolder()
        val java = addJavaHistory(root, deobfuscated = true)
        val packageName = "test.fixture.inspection"
        val job = queue(root, installedPackage = packageName)
        publish(DecompileJobStore(root), job)

        val restored = DecompileJobStore(root)
        checkNotNull(restored.openInspection(job)).use {
            assertEquals(InspectionOrigin(packageName), it.origin)
        }
        checkNotNull(restored.openResult(java)).use {
            assertTrue(it.result.deobfuscationEnabled)
            assertTrue(it.result.deobfuscationMappingUsed)
        }
        val stateFile = root.resolve("state.json")
        val state = JSONObject(stateFile.readText())
        state.getJSONArray("results").getJSONObject(0).remove("installedPackage")
        stateFile.writeText(state.toString())
        checkNotNull(DecompileJobStore(root).openInspection(job)).use {
            assertNull(it.origin)
            assertEquals(packageName, it.report.packageName)
        }
    }

    @Test
    fun preservesPublishedReportThroughCancellationLimitAndWorkerDeath() {
        val root = temporary.newFolder()
        val published = queue(root)
        val store = DecompileJobStore(root)
        publish(store, published)

        val cancelled = queue(root)
        store.runInspection(cancelled) { _, _, checkpoint, _ ->
            store.cancel(cancelled)
            checkpoint()
            error("Cancelled scan continued")
        }
        assertEquals(JobPhase.CANCELLED, store.snapshot().job?.phase)
        assertFalse(root.resolve("$cancelled/inspection.json").exists())

        val limited = queue(root)
        store.runInspection(limited) { _, _, _, _ -> throw InspectionLimitException("Input limit reached") }
        assertEquals(JobFailure.SCAN_LIMIT, store.snapshot().job?.failure)
        assertFalse(root.resolve("$limited/inspection.json.part").exists())

        val interrupted = queue(root, JobPhase.RUNNING)
        root.resolve("$interrupted/inspection.json.part").writeText("partial")
        val restored = DecompileJobStore(root)
        assertEquals(JobPhase.INTERRUPTED, restored.snapshot().job?.phase)
        assertFalse(root.resolve(interrupted.toString()).exists())
        assertEquals(listOf(published), restored.snapshot().artifacts.map { it.id })
        restored.openInspection(published).use { assertNotNull(it) }
    }

    private fun publish(store: DecompileJobStore, job: UUID) {
        store.runInspection(job) { input, expanded, checkpoint, progress ->
            assertFalse(expanded)
            inspectApk(input, checkpoint, progress)
        }
    }

    private fun addJavaHistory(root: File, deobfuscated: Boolean = false): UUID {
        val id = UUID.randomUUID()
        val source = root.resolve("$id/sources/Existing.java")
        checkNotNull(source.parentFile).mkdirs()
        source.writeText("class Existing {}")
        val previous = JSONObject().put("id", id.toString()).put("inputName", "existing.jar").put("fileCount", 1)
        if (deobfuscated) previous.put("deobfuscationEnabled", true).put("deobfuscationMappingUsed", true)
        root.resolve("state.json").writeText(JSONObject().put("results", JSONArray(listOf(previous))).toString())
        return id
    }

    private fun queue(root: File, phase: JobPhase = JobPhase.QUEUED, installedPackage: String? = null): UUID {
        val id = UUID.randomUUID()
        val input = root.resolve("$id/input.apks")
        input.mkdirs()
        writeApk("base.apk.fixture", input.resolve("base.apk"))
        writeApk("feature.apk.fixture", input.resolve("split-1.apk"))
        val stateFile = root.resolve("state.json")
        val state = if (stateFile.exists()) JSONObject(stateFile.readText()) else JSONObject()
        val job = JSONObject().put("id", id.toString()).put("kind", "inspection").put("inputName", "Fixture")
            .put("inputFormat", "APK").put("apkCount", 2).put("inputId", UUID.randomUUID().toString())
            .put("apkPartNames", JSONArray(listOf("base.apk", "feature.apk"))).put("phase", phase.name).put("queuedAt", 0)
            .put("installedPackage", installedPackage)
        stateFile.writeText(state.put("job", job).toString())
        return id
    }

    private fun writeApk(resource: String, destination: File) {
        checkNotNull(javaClass.getResourceAsStream("/inspection/$resource")).use { source ->
            destination.outputStream().use { source.copyTo(it) }
        }
    }
}
