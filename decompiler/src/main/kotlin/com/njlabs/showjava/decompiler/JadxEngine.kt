package com.njlabs.showjava.decompiler

import android.os.Build
import jadx.api.JadxArgs
import jadx.api.JadxDecompiler
import jadx.api.impl.NoOpCodeCache
import jadx.api.impl.SimpleCodeWriter
import jadx.api.plugins.JadxPlugin
import jadx.api.plugins.JadxPluginContext
import jadx.api.plugins.loader.JadxPluginLoader
import jadx.api.security.IJadxSecurity
import jadx.core.plugins.files.IJadxFilesGetter
import jadx.plugins.input.dex.DexInputPlugin
import jadx.plugins.input.dex.sections.DexConsts
import jadx.plugins.input.java.JavaInputPlugin
import jadx.zip.IZipEntry
import jadx.zip.IZipParser
import jadx.zip.ZipContent
import jadx.zip.ZipReader
import jadx.zip.ZipReaderOptions
import jadx.zip.fallback.FallbackZipParser
import org.w3c.dom.Document
import org.xml.sax.SAXException
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

object JadxEngine : DecompilerEngine {
    override val version = "1.5.6"
    override val supportedFormats = setOf(InputFormat.APK, InputFormat.DEX, InputFormat.JAR)

    // JADX changes its process-wide temporary directory on load and close.
    private val lifecycleLock = Any()

    override fun decompile(request: DecompilerRequest): Int = synchronized(lifecycleLock) {
        val output = SourceOutput(request, this)
        require(request.splitApks.all(File::isFile)) { "APK splits must be files" }
        val temp = Files.createTempDirectory(request.workDirectory.toPath(), "jadx-").toAbsolutePath()
        val args = JadxArgs().apply {
            setInputFiles((listOf(request.input) + request.splitApks).map(File::getAbsoluteFile))
            setRootDir(temp.toFile())
            outDirSrc = request.sourceDirectory
            threadsCount = 1
            isSkipResources = true
            isSkipFilesSave = true
            // Finally extraction uses Collection.toArray(IntFunction), added in API 33.
            if (Build.VERSION.SDK_INT < 33) isExtractFinally = false
            codeCache = NoOpCodeCache.INSTANCE
            setCodeWriterProvider { SimpleCodeWriter(it) }
            filesGetter = WorkFiles(temp)
            security = AndroidXmlSecurity(security)
            pluginLoader = DirectInputLoader(request.format)
        }

        JadxDecompiler(args).use { jadx ->
            jadx.load()
            val classes = jadx.classes
            request.onClassProgress?.invoke(0, classes.size)
            classes.forEachIndexed { index, javaClass ->
                output.write(javaClass.`package`, javaClass.name, javaClass.code)
                request.onClassProgress?.invoke(index + 1, classes.size)
            }
        }
        output.finish()
    }

    private class WorkFiles(private val temp: Path) : IJadxFilesGetter {
        override fun getConfigDir(): Path = temp.resolve("config")
        override fun getCacheDir(): Path = temp.resolve("cache")
        override fun getTempDir(): Path = temp
    }

    private class AndroidXmlSecurity(delegate: IJadxSecurity) : IJadxSecurity by delegate {
        override fun parseXml(input: InputStream): Document {
            // Android's DOM parser leaves DTDs unprocessed and does not support the Xerces feature flags.
            val builder = DocumentBuilderFactory.newInstance().apply {
                isExpandEntityReferences = false
            }.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> throw SAXException("External XML entities are disabled") }
            val document = builder.parse(input)
            if (document.doctype != null) throw SAXException("XML document types are disabled")
            return document
        }
    }

    private class DirectInputLoader(private val format: InputFormat) : JadxPluginLoader {
        override fun load(): List<JadxPlugin> {
            val plugin = when (format) {
                InputFormat.APK, InputFormat.DEX -> DexInputPlugin()
                InputFormat.JAR -> JavaInputPlugin()
            }
            val legacyZip = Build.VERSION.SDK_INT < 35
            return listOf(if (legacyZip || format == InputFormat.APK) ZipInput(plugin, legacyZip) else plugin)
        }

        override fun close() = Unit
    }

    private class ZipInput(
        private val plugin: JadxPlugin,
        private val legacyZip: Boolean,
    ) : JadxPlugin by plugin {
        override fun init(context: JadxPluginContext) {
            val options = context.zipReader.options
            val zipReader = if (legacyZip) {
                // The default ZIP parser uses Inflater.setInput(ByteBuffer), added in API 35.
                object : ZipReader(options) {
                    override fun open(zipFile: File): ZipContent = FallbackZipParser(zipFile, options).open()
                }
            } else {
                ApkDexZipReader(options)
            }
            plugin.init(object : JadxPluginContext by context {
                override fun getZipReader(): ZipReader = zipReader
            })
        }
    }

    private class ApkDexZipReader(options: ZipReaderOptions) : ZipReader(options) {
        override fun open(zipFile: File): ZipContent {
            val zip = super.open(zipFile)
            val dexCandidates = zip.entries.filter { entry ->
                entry.isDirectory || !entry.preferBytes() || entry.name.endsWith(".dex") ||
                    entry.uncompressedSize < MIN_PROBE_BYTES || entry.mayContainDex()
            }
            if (dexCandidates.size == zip.entries.size) return zip
            return ZipContent(object : IZipParser {
                override fun open(): ZipContent = zip
                override fun close() = zip.close()
            }, dexCandidates)
        }

        private fun IZipEntry.mayContainDex(): Boolean = try {
            val magic = ByteArray(DexConsts.DEX_FILE_MAGIC.size)
            DataInputStream(inputStream).use { it.readFully(magic) }
            magic.contentEquals(DexConsts.DEX_FILE_MAGIC)
        } catch (_: Exception) {
            // Preserve JADX's byte-read fallback if probing the entry fails.
            true
        }

        private companion object {
            const val MIN_PROBE_BYTES = 1024 * 1024L
        }
    }
}
