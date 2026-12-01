package com.njlabs.showjava.decompiler

import jadx.api.JadxArgs
import jadx.api.JadxDecompiler
import jadx.api.args.GeneratedRenamesMappingFileMode
import jadx.api.impl.NoOpCodeCache
import jadx.api.impl.SimpleCodeWriter
import jadx.api.plugins.JadxPlugin
import jadx.api.plugins.JadxPluginContext
import jadx.api.plugins.loader.JadxPluginLoader
import jadx.api.security.IJadxSecurity
import jadx.api.usage.impl.EmptyUsageInfoCache
import jadx.core.dex.nodes.RootNode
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
import java.security.MessageDigest
import java.util.EnumSet
import javax.xml.parsers.DocumentBuilderFactory

private const val HEAP_SAMPLE_CLASSES = 16
private const val REOPEN_HEAP_PERCENT = 88L

internal class JadxAdapter(
    private val androidSdk: Int,
    private val sampleHeapHigh: (() -> Boolean)? = null,
) : DecompilerEngine {
    override val version = "1.5.6"
    override val supportedFormats = setOf(InputFormat.APK, InputFormat.DEX, InputFormat.JAR)

    // JADX changes its process-wide temporary directory on load and close.
    private val lifecycleLock = Any()

    override fun decompile(request: DecompilerRequest): Int = synchronized(lifecycleLock) {
        val output = SourceOutput(request, this)
        require(request.splitApks.all(File::isFile)) { "APK splits must be files" }
        val inputs = (listOf(request.input) + request.splitApks).map(File::getAbsoluteFile)
        var position = writeSession(request, inputs, output, null)
        while (position.nextClass < position.classNames.size) {
            position = writeSession(request, inputs, output, position)
        }
        output.finish()
    }

    private data class ExportPosition(val classNames: List<String>, val aliases: ByteArray?, val nextClass: Int)

    private fun writeSession(
        request: DecompilerRequest,
        inputs: List<File>,
        output: SourceOutput,
        position: ExportPosition?,
    ): ExportPosition {
        val temp = Files.createTempDirectory(request.workDirectory.toPath(), "jadx-").toAbsolutePath()
        return JadxDecompiler(sessionArgs(request, inputs, temp)).use { jadx ->
            val mapping = request.deobfuscation.mappingFile?.let(::JadxMappingPass)
            mapping?.let(jadx::addCustomPass)
            jadx.load()
            mapping?.checkApplied()
            installStableThrows(jadx)
            val classes = jadx.classes
            val classNames = position?.classNames ?: classes.map { it.rawName }
            val aliases = if (request.deobfuscation.enabled || mapping != null) jadxAliasDigest(jadx.root) else null
            if (position == null) {
                request.onClassProgress?.invoke(0, classes.size)
            } else {
                check(classNames.size == classes.size && classNames.indices.all { classNames[it] == classes[it].rawName }) {
                    "JADX classes changed between export sessions"
                }
                check(aliases.contentEquals(position.aliases)) { "JADX aliases changed between export sessions" }
            }

            val runtime = Runtime.getRuntime()
            val heapThreshold = runtime.maxMemory() / 100 * REOPEN_HEAP_PERCENT
            val firstClass = position?.nextClass ?: 0
            var previousSampleHigh = false
            for (index in firstClass until classes.size) {
                val javaClass = classes[index]
                output.write(javaClass.`package`, javaClass.name, stableJadxDiagnostics(javaClass.code))
                val nextClass = index + 1
                request.onClassProgress?.invoke(nextClass, classes.size)
                if (nextClass < classes.size && (nextClass - firstClass) % HEAP_SAMPLE_CLASSES == 0) {
                    val high = sampleHeapHigh?.invoke()
                        ?: (runtime.totalMemory() - runtime.freeMemory() >= heapThreshold)
                    // A fresh session drops the retained graphs that JADX built for earlier classes.
                    if (high && previousSampleHigh) return@use ExportPosition(classNames, aliases, nextClass)
                    previousSampleHigh = high
                }
            }
            ExportPosition(classNames, aliases, classes.size)
        }
    }

    private fun sessionArgs(request: DecompilerRequest, inputs: List<File>, temp: Path): JadxArgs =
        JadxArgs().apply {
            setInputFiles(inputs)
            setRootDir(temp.toFile())
            outDirSrc = request.sourceDirectory
            threadsCount = 1
            isSkipResources = true
            isSkipFilesSave = true
            if (request.deobfuscation.enabled || request.deobfuscation.mappingFile != null) {
                isDeobfuscationOn = request.deobfuscation.enabled
                deobfuscationMinLength = 3
                deobfuscationMaxLength = 64
                isFsCaseSensitive = false
                renameFlags = EnumSet.allOf(JadxArgs.RenameEnum::class.java)
                // Generated JOBF files omit renamed parent packages, so each session regenerates aliases.
                generatedRenamesMappingFileMode = GeneratedRenamesMappingFileMode.IGNORE
            }
            // Finally extraction uses Collection.toArray(IntFunction), added in API 33.
            if (androidSdk < 33) isExtractFinally = false
            codeCache = NoOpCodeCache.INSTANCE
            // One-pass export uses the live usage graph without retaining a copy for class reloads.
            usageInfoCache = EmptyUsageInfoCache()
            setCodeWriterProvider { SimpleCodeWriter(it) }
            filesGetter = WorkFiles(temp)
            security = AndroidXmlSecurity(security)
            pluginLoader = DirectInputLoader(request.format, androidSdk < 35)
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

    private class DirectInputLoader(
        private val format: InputFormat,
        private val legacyZip: Boolean,
    ) : JadxPluginLoader {
        override fun load(): List<JadxPlugin> {
            val plugin = when (format) {
                InputFormat.APK, InputFormat.DEX -> DexInputPlugin()
                InputFormat.JAR -> JavaInputPlugin()
            }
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

private fun jadxAliasDigest(root: RootNode): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    fun record(kind: Char, rawName: String, alias: String) {
        digest.update(kind.code.toByte())
        for (value in arrayOf(rawName, alias)) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            for (shift in 24 downTo 0 step 8) digest.update((bytes.size ushr shift).toByte())
            digest.update(bytes)
        }
    }
    for (pkg in root.packages) {
        if (pkg.hasAlias() || pkg.hasParentAlias()) record('p', pkg.fullName, pkg.aliasPkgInfo.fullName)
    }
    for (clazz in root.classes) {
        val cls = clazz.classInfo
        if (cls.hasAlias() || cls.hasAliasPkg()) record('c', cls.rawName, cls.aliasFullName)
        for (field in clazz.fields) {
            val info = field.fieldInfo
            if (info.hasAlias()) record('f', info.rawFullId, info.alias)
        }
        for (method in clazz.methods) {
            val info = method.methodInfo
            if (info.hasAlias()) record('m', info.rawFullId, info.alias)
        }
    }
    return digest.digest()
}
