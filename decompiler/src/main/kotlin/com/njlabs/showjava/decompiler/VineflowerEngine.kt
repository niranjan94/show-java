package com.njlabs.showjava.decompiler

import org.jetbrains.java.decompiler.main.Fernflower
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences
import org.jetbrains.java.decompiler.main.extern.IResultSaver
import java.io.IOException
import java.io.UncheckedIOException
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.Manifest

object VineflowerEngine : DecompilerEngine {
    override val version = "1.12.0"
    override val supportedFormats = setOf(InputFormat.JAR, InputFormat.APK)

    override fun decompile(request: DecompilerRequest): Int {
        val output = SourceOutput(request, this)
        request.withClassJar { input ->
            val logger = ErrorLogger()
            val options = mutableMapOf<String, Any>(
                IFernflowerPreferences.THREADS to "1",
                IFernflowerPreferences.SKIP_EXTRA_FILES to "1",
                IFernflowerPreferences.DUMP_BYTECODE_ON_ERROR to "0",
            )
            if (request.deobfuscation.enabled) options[IFernflowerPreferences.RENAME_ENTITIES] = "1"
            val engine = Fernflower(SourceSaver(output), options, logger)
            try {
                engine.addSource(input.absoluteFile)
                engine.decompileContext()
            } catch (error: UncheckedIOException) {
                throw error.cause ?: error
            } finally {
                engine.clearContext()
            }
            logger.failure.get()?.let { throw it }
        }
        return output.finish()
    }

    private class SourceSaver(private val output: SourceOutput) : IResultSaver {
        override fun saveClassFile(path: String, qualifiedName: String, entryName: String, content: String, mapping: IntArray?) =
            write(qualifiedName, content)

        override fun saveClassEntry(path: String, archiveName: String, qualifiedName: String, entryName: String, content: String) =
            write(qualifiedName, content)

        override fun saveFolder(path: String) = Unit
        override fun copyFile(source: String, path: String, entryName: String) = Unit
        override fun createArchive(path: String, archiveName: String, manifest: Manifest?) = Unit
        override fun saveDirEntry(path: String, archiveName: String, entryName: String) = Unit
        override fun copyEntry(source: String, path: String, archiveName: String, entry: String) = Unit
        override fun closeArchive(path: String, archiveName: String) = Unit

        private fun write(qualifiedName: String, content: String) {
            val packageName = qualifiedName.substringBeforeLast('/', "").replace('/', '.')
            val className = qualifiedName.substringAfterLast('/')
            try {
                output.write(packageName, className, content)
            } catch (error: IOException) {
                throw UncheckedIOException(error)
            }
        }
    }

    private class ErrorLogger : IFernflowerLogger() {
        val failure = AtomicReference<IOException>()

        override fun writeMessage(message: String, severity: Severity) {
            if (severity == Severity.ERROR) failure.compareAndSet(null, IOException(message))
        }

        override fun writeMessage(message: String, severity: Severity, cause: Throwable) {
            // Vineflower reports method failures as warnings, even when the VM cannot continue.
            if (cause is VirtualMachineError) throw cause
            if (severity == Severity.ERROR) failure.compareAndSet(null, IOException(message, cause))
        }
    }
}
