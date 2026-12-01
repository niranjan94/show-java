package com.njlabs.showjava.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class InstalledApkStagingTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun stagesAndRestoresEachPartInBaseFirstOrder() = runBlocking {
        val input = listOf(apk("base.apk"), apk("feature.apk"), apk("config.apk"))
        val root = directory.newFolder()
        val selected = StagedInputStore({ root }).stageInstalledApp {
            InstalledApkSet("Fixture.apk", input, "test.fixture") {}
        }

        val restored = requireNotNull(StagedInputStore({ root }).load())
        assertEquals(selected, restored)
        assertEquals(3, restored.apkCount)
        assertEquals(InputFormat.APK, restored.format)
        assertEquals(input.sumOf(File::length), restored.sizeBytes)
        assertEquals("test.fixture", restored.packageName)
        assertEquals(input.map { it.name }, restored.apkPartNames)
        assertEquals(listOf("base.apk", "split-1.apk", "split-2.apk"), restored.files.map { it.name })
        input.zip(restored.files).forEach { (original, staged) ->
            assertArrayEquals(original.readBytes(), staged.readBytes())
        }
    }

    @Test
    fun preservesExistingSelectionWhenSplitSetExceedsCombinedLimitOrPackageChanges() = runBlocking {
        val base = apk("base.apk")
        val feature = apk("feature.apk")
        val root = directory.newFolder()
        val store = StagedInputStore({ root }, maxBytes = base.length() + feature.length() - 1)
        val selected = store.stage { InputDocument("base.apk", { null }, base::inputStream) }

        assertImportFailure(InputImportException.Reason.TOO_LARGE) {
            store.stageInstalledApp { InstalledApkSet("Fixture.apk", listOf(base, feature)) {} }
        }
        assertEquals(selected, store.load())

        assertImportFailure(InputImportException.Reason.PACKAGE_CHANGED) {
            store.stageInstalledApp {
                InstalledApkSet("Fixture.apk", listOf(base)) {
                    throw InputImportException(InputImportException.Reason.PACKAGE_CHANGED)
                }
            }
        }
        assertEquals(selected, store.load())
        assertEquals(setOf("selection", selected.file.name), root.list().orEmpty().toSet())
    }

    @Test
    fun refusesKnownSizeImportsBeforeCopyingWhenThereIsNotEnoughSpace() = runBlocking {
        val base = apk("base.apk")
        val feature = apk("feature.apk")
        val root = directory.newFolder()
        val selected = StagedInputStore({ root }).stage { InputDocument("base.apk", { null }, base::inputStream) }
        val store = StagedInputStore({ root }, usableBytes = { base.length() })

        assertImportFailure(InputImportException.Reason.LOW_STORAGE) {
            store.stageInstalledApp { InstalledApkSet("Fixture.apk", listOf(base, feature)) {} }
        }
        assertImportFailure(InputImportException.Reason.LOW_STORAGE) {
            store.stage {
                InputDocument("file.apk", { null }, { error("Provider opened before preflight") }, base.length() + 1)
            }
        }

        assertEquals(selected, store.load())
        assertEquals(setOf("selection", selected.file.name), root.list().orEmpty().toSet())
    }

    @Test
    fun preservesSelectionWhenStreamingRunsOutOfSpace() = runBlocking {
        val base = apk("base.apk")
        val root = directory.newFolder()
        val store = StagedInputStore({ root })
        val selected = store.stage { InputDocument("base.apk", { null }, base::inputStream) }
        val diskFull = IOException("write failed: ENOSPC (No space left on device)")
        val failingStream = object : InputStream() {
            private var firstRead = true

            override fun read(): Int {
                if (!firstRead) throw diskFull
                firstRead = false
                return 0
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                buffer[offset] = read().toByte()
                return 1
            }
        }

        val failure = assertImportFailure(InputImportException.Reason.LOW_STORAGE) {
            store.stage { InputDocument("other.apk", { null }, { failingStream }) }
        }

        assertEquals(diskFull, failure.cause)
        assertEquals(selected, store.load())
        assertEquals(setOf("selection", selected.file.name), root.list().orEmpty().toSet())
    }

    @Test
    fun reportsAnApkThatDisappearsDuringStagingAsChanged() = runBlocking {
        val base = apk("base.apk")
        val feature = apk("feature.apk")
        val root = directory.newFolder()
        val selected = StagedInputStore({ root }).stage { InputDocument("base.apk", { null }, base::inputStream) }
        val store = StagedInputStore({ root }, usableBytes = {
            check(feature.delete())
            Long.MAX_VALUE
        })

        assertImportFailure(InputImportException.Reason.PACKAGE_CHANGED) {
            store.stageInstalledApp { InstalledApkSet("Fixture.apk", listOf(base, feature)) {} }
        }

        assertEquals(selected, store.load())
        assertEquals(setOf("selection", selected.file.name), root.list().orEmpty().toSet())
    }

    private suspend fun assertImportFailure(
        reason: InputImportException.Reason,
        stage: suspend () -> StagedInput,
    ): InputImportException {
        val error = try {
            stage()
            throw AssertionError("Expected import failure: $reason")
        } catch (error: InputImportException) {
            error
        }
        assertEquals(reason, error.reason)
        return error
    }

    private fun apk(name: String): File = directory.newFile(name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(name.toByteArray())
            zip.closeEntry()
        }
    }
}
