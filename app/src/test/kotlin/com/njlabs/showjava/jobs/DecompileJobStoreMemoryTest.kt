package com.njlabs.showjava.jobs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

class DecompileJobStoreMemoryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun memoryFailureKeepsPriorSourcesAndDiscardsPendingSources() {
        val root = temporary.newFolder()
        val priorId = UUID.randomUUID()
        val jobId = UUID.randomUUID()
        val priorDirectory = root.resolve("$priorId/sources").apply { mkdirs() }
        val priorSource = priorDirectory.resolve("Prior.java")
        priorSource.writeText("class Prior {}")
        val jobDirectory = root.resolve(jobId.toString()).apply { mkdir() }
        jobDirectory.resolve("input.jar").writeBytes(byteArrayOf(1))
        val prior = JSONObject().put("id", priorId.toString()).put("inputName", "prior.jar")
            .put("fileCount", 1)
        val queued = JSONObject().put("id", jobId.toString()).put("inputName", "large.jar")
            .put("inputFormat", "JAR").put("engine", "VINEFLOWER").put("phase", "QUEUED").put("queuedAt", 0)
        root.resolve("state.json").writeText(JSONObject().put("job", queued).put("results", JSONArray(listOf(prior))).toString())

        val store = DecompileJobStore(root)
        val failure = OutOfMemoryError("Simulated engine memory failure")
        val thrown = assertThrows(OutOfMemoryError::class.java) {
            store.run(jobId) { _, _, sources, _ ->
                sources.resolve("Partial.java").writeText("class Partial {}")
                throw failure
            }
        }

        assertSame(failure, thrown)
        assertFalse(jobDirectory.exists())
        val snapshot = store.snapshot()
        assertEquals(JobPhase.OUT_OF_MEMORY, snapshot.job?.phase)
        assertEquals(JobStage.DECOMPILING, snapshot.job?.stage)
        assertEquals(listOf(priorId), snapshot.results.map { it.id })
        assertEquals("class Prior {}", priorSource.readText())
    }
}
