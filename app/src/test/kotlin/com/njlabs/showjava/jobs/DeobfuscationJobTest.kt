package com.njlabs.showjava.jobs

import com.njlabs.showjava.decompiler.DEOBFUSCATION_MAPPING_LIMIT_BYTES
import com.njlabs.showjava.decompiler.InvalidDeobfuscationMappingException
import com.njlabs.showjava.storage.InputDocument
import com.njlabs.showjava.storage.InputFormat
import com.njlabs.showjava.storage.InputImportException
import com.njlabs.showjava.storage.MappingFormat
import com.njlabs.showjava.storage.StagedInput
import com.njlabs.showjava.storage.StagedInputStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.util.UUID

class DeobfuscationJobTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun mappingIsSnapshottedAndOnlySuccessfulJobsPublishMetadata() = runBlocking {
        val staging = StagedInputStore({ temporary.root.resolve("staged") })
        val original = temporary.newFile("chosen.JOBF").apply { writeText("c a.a = Original") }
        val mapping = staging.stageMapping { InputDocument(original.name, { null }, original::inputStream) }
        original.writeText("c a.a = Changed!")
        val inputFile = temporary.newFile("input.jar").apply { writeBytes(byteArrayOf(1)) }
        val input = StagedInput(UUID.randomUUID(), inputFile, inputFile.name, InputFormat.JAR, 1)
        val root = temporary.newFolder()
        val store = DecompileJobStore(root) { 100 }
        val first = checkNotNull(store.enqueue(input, JobEngine.JADX, mapping = mapping))
        staging.discardMapping(mapping)

        store.run(first) { job, _, sources, work ->
            assertFalse(job.deobfuscationEnabled)
            assertEquals(MappingFormat.JOBF, job.mappingFormat)
            assertEquals("c a.a = Original", MappingFormat.JOBF.retainedFile(work).readText())
            sources.resolve("Original.java").writeText("class Original {}")
            1
        }
        val baseline = store.snapshot().result
        assertEquals(first, baseline?.id)
        assertFalse(checkNotNull(baseline).deobfuscationEnabled)
        assertTrue(baseline.deobfuscationMappingUsed)
        assertFalse(root.resolve("$first/work").exists())

        val replacement = staging.stageMapping { InputDocument(original.name, { null }, original::inputStream) }
        val broken = checkNotNull(store.enqueue(input, JobEngine.JADX, deobfuscationEnabled = true, mapping = replacement))
        store.run(broken) { _, _, _, _ -> throw InvalidDeobfuscationMappingException() }
        assertEquals(JobFailure.MAPPING, store.snapshot().job?.failure)
        assertFalse(root.resolve("$broken/work").exists())

        val cancelling = checkNotNull(store.enqueue(input, JobEngine.JADX, deobfuscationEnabled = true, mapping = replacement))
        store.run(cancelling) { _, _, sources, _ ->
            store.cancel(cancelling)
            sources.resolve("Incomplete.java").writeText("class Incomplete {}")
            1
        }
        val recovered = store.snapshot()
        assertEquals(JobPhase.CANCELLED, recovered.job?.phase)
        assertFalse(root.resolve("$cancelling/work").exists())
        assertEquals(listOf(baseline), recovered.results)

        val exhausting = checkNotNull(store.enqueue(input, JobEngine.JADX, deobfuscationEnabled = true, mapping = replacement))
        assertThrows(OutOfMemoryError::class.java) {
            store.run(exhausting) { _, _, sources, _ ->
                sources.resolve("Partial.java").writeText("class Partial {}")
                throw OutOfMemoryError("Simulated engine memory failure")
            }
        }
        val exhausted = store.snapshot()
        assertEquals(JobPhase.OUT_OF_MEMORY, exhausted.job?.phase)
        assertFalse(root.resolve(exhausting.toString()).exists())
        assertEquals(listOf(baseline), exhausted.results)
        assertEquals("class Original {}", root.resolve("$first/sources/Original.java").readText())
    }

    @Test
    fun rejectsOverLimitStreamWhenProviderDoesNotReportItsSize() {
        val root = temporary.newFolder()
        val store = StagedInputStore({ root })
        val error = assertThrows(InputImportException::class.java) {
            runBlocking {
                store.stageMapping {
                    InputDocument("mapping.txt", { null }, {
                        object : InputStream() {
                            override fun read() = 0
                            override fun read(buffer: ByteArray, offset: Int, length: Int) = length
                        }
                    })
                }
            }
        }
        assertEquals(InputImportException.Reason.TOO_LARGE, error.reason)
        assertTrue(root.resolve("mappings").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun rejectsOversizeProviderMetadataBeforeOpeningContent() {
        val store = StagedInputStore({ temporary.root })
        val error = assertThrows(InputImportException::class.java) {
            runBlocking {
                store.stageMapping {
                    InputDocument("mapping.txt", { null }, { error("Oversize stream was opened") }, DEOBFUSCATION_MAPPING_LIMIT_BYTES + 1)
                }
            }
        }
        assertEquals(InputImportException.Reason.TOO_LARGE, error.reason)
    }
}
