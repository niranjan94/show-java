package com.njlabs.showjava.decompiler

import jadx.api.JadxArgs
import jadx.api.JadxDecompiler
import jadx.api.impl.NoOpCodeCache
import jadx.api.impl.SimpleCodeWriter
import jadx.api.plugins.JadxPlugin
import jadx.api.plugins.loader.JadxPluginLoader
import jadx.core.plugins.files.IJadxFilesGetter
import jadx.plugins.input.dex.DexInputPlugin
import jadx.plugins.input.java.JavaInputPlugin
import java.nio.file.Files
import java.nio.file.Path

object JadxEngine : DecompilerEngine {
    override val version = "1.5.7"
    override val supportedFormats = setOf(InputFormat.APK, InputFormat.DEX, InputFormat.JAR)

    // JADX changes its process-wide temporary directory on load and close.
    private val lifecycleLock = Any()

    override fun decompile(request: DecompilerRequest): Int = synchronized(lifecycleLock) {
        val output = SourceOutput(request, this)
        val temp = Files.createTempDirectory(request.workDirectory.toPath(), "jadx-").toAbsolutePath()
        val args = JadxArgs().apply {
            setInputFile(request.input.absoluteFile)
            setRootDir(temp.toFile())
            outDirSrc = request.sourceDirectory
            threadsCount = 1
            isSkipResources = true
            isSkipFilesSave = true
            codeCache = NoOpCodeCache.INSTANCE
            setCodeWriterProvider { SimpleCodeWriter(it) }
            filesGetter = WorkFiles(temp)
            pluginLoader = DirectInputLoader(request.format)
        }

        JadxDecompiler(args).use { jadx ->
            jadx.load()
            for (javaClass in jadx.classes) {
                output.write(javaClass.`package`, javaClass.name, javaClass.code)
            }
        }
        output.finish()
    }

    private class WorkFiles(private val temp: Path) : IJadxFilesGetter {
        override fun getConfigDir(): Path = temp.resolve("config")
        override fun getCacheDir(): Path = temp.resolve("cache")
        override fun getTempDir(): Path = temp
    }

    private class DirectInputLoader(private val format: InputFormat) : JadxPluginLoader {
        override fun load(): List<JadxPlugin> = listOf(
            when (format) {
                InputFormat.APK, InputFormat.DEX -> DexInputPlugin()
                InputFormat.JAR -> JavaInputPlugin()
            },
        )

        override fun close() = Unit
    }
}
