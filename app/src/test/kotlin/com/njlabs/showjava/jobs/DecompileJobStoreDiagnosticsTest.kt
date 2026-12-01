package com.njlabs.showjava.jobs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class DecompileJobStoreDiagnosticsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun missingRetainedInputPreservesPriorResult() {
        val fixture = prepareJob()
        fixture.store.run(fixture.jobId) { _, _, _, _ -> error("Missing input reached the engine") }

        assertFailure(fixture, JobStage.STARTING, JobFailure.INPUT_UNREADABLE)
    }

    @Test
    fun failedPublicationPreservesPriorResult() {
        val fixture = prepareJob()
        fixture.directory.resolve("input.jar").writeBytes(byteArrayOf(1))
        val blockedDestination = fixture.directory.resolve("sources").apply { mkdir() }
        blockedDestination.resolve("blocking-entry").createNewFile()
        fixture.store.run(fixture.jobId) { _, _, pending, _ ->
            pending.resolve("Candidate.java").writeText("class Candidate {}")
            1
        }

        assertFailure(fixture, JobStage.SAVING, JobFailure.OUTPUT)
    }

    @Test
    fun classProgressStoresAnEstimateOnlyWhileClassesRemain() {
        val fixture = prepareJob()
        fixture.directory.resolve("input.jar").writeBytes(byteArrayOf(1))
        val state = fixture.root.resolve("state.json")
        fixture.store.run(fixture.jobId) { _, _, pending, _ ->
            fixture.store.recordClassProgress(fixture.jobId, 0, 10, 0)
            assertFalse(JSONObject(state.readText()).getJSONObject("job").has("estimatedSecondsRemaining"))

            fixture.store.recordClassProgress(fixture.jobId, 4, 10, 1_100)
            assertEquals(2L, JSONObject(state.readText()).getJSONObject("job").getLong("estimatedSecondsRemaining"))

            fixture.store.recordClassProgress(fixture.jobId, 10, 10, 2_000)
            assertFalse(JSONObject(state.readText()).getJSONObject("job").has("estimatedSecondsRemaining"))
            pending.resolve("Candidate.java").writeText("class Candidate {}")
            1
        }

        assertNull(fixture.store.snapshot().job?.estimatedSecondsRemaining)
    }

    @Test
    fun unknownDiagnosticsKeepHistoryReadableAndAbandonedPreparationIsRemoved() {
        val fixture = prepareJob(phase = JobPhase.FAILED)
        val record = fixture.root.resolve("state.json")
        val state = JSONObject(record.readText())
        state.getJSONObject("job").put("stage", "FUTURE_STEP").put("failure", "FUTURE_ERROR")
        record.writeText(state.toString())
        val abandoned = fixture.root.resolve("input.part").apply { mkdir() }
        abandoned.resolve("copied-bytes").writeText("partial copy")

        val snapshot = fixture.store.snapshot()

        assertNull(snapshot.job?.stage)
        assertNull(snapshot.job?.failure)
        assertNull(snapshot.job?.estimatedSecondsRemaining)
        assertEquals(fixture.priorId, snapshot.result?.id)
        assertFalse(abandoned.exists())
    }

    private fun assertFailure(fixture: Fixture, stage: JobStage, reason: JobFailure) {
        val snapshot = fixture.store.snapshot()
        assertEquals(JobPhase.FAILED, snapshot.job?.phase)
        assertEquals(stage, snapshot.job?.stage)
        assertEquals(reason, snapshot.job?.failure)
        assertEquals(listOf(fixture.priorId), snapshot.results.map { it.id })
        assertEquals("class Prior {}", fixture.priorSource.readText())
        assertFalse(fixture.directory.resolve("sources.part").exists())
    }

    private fun prepareJob(phase: JobPhase = JobPhase.QUEUED): Fixture {
        val root = temporary.newFolder()
        val jobId = UUID.randomUUID()
        val priorId = UUID.randomUUID()
        val priorSource = root.resolve("$priorId/sources/Prior.java").apply {
            parentFile.mkdirs()
            writeText("class Prior {}")
        }
        val job = JSONObject().put("id", jobId.toString()).put("inputName", "candidate.jar")
            .put("inputFormat", "JAR").put("engine", "CFR").put("phase", phase.name).put("queuedAt", 0)
        val prior = JSONObject().put("id", priorId.toString()).put("inputName", "prior.jar").put("fileCount", 1)
        val state = JSONObject().put("job", job).put("results", JSONArray(listOf(prior)))
        root.resolve("state.json").writeText(state.toString())
        return Fixture(root, jobId, priorId, priorSource)
    }

    private class Fixture(val root: File, val jobId: UUID, val priorId: UUID, val priorSource: File) {
        val directory = root.resolve(jobId.toString()).apply { mkdir() }
        val store = DecompileJobStore(root)
    }
}
