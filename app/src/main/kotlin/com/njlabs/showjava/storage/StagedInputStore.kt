package com.njlabs.showjava.storage

import com.njlabs.showjava.decompiler.DEOBFUSCATION_MAPPING_LIMIT_BYTES
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.UTFDataFormatException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal const val STAGED_INPUT_LIMIT_BYTES = 2L * 1024 * 1024 * 1024
internal const val MAX_APK_PARTS = 1024

internal data class StagedInput(
    val id: UUID,
    val file: File,
    val displayName: String,
    val format: InputFormat,
    val sizeBytes: Long,
    val apkCount: Int = 1,
    val packageName: String? = null,
    val apkPartNames: List<String> = emptyList(),
) {
    val files: List<File> get() = if (apkCount == 1) listOf(file) else apkParts(file, apkCount)
}

internal fun apkParts(directory: File, count: Int): List<File> =
    List(count) { index -> directory.resolve(if (index == 0) "base.apk" else "split-$index.apk") }

internal data class InputDocument(
    val displayName: String?,
    val mimeType: () -> String?,
    val open: () -> InputStream,
    val sizeBytes: Long? = null,
)

internal enum class MappingFormat(val extension: String) {
    JOBF("jobf"), PROGUARD("txt");

    fun retainedFile(work: File): File = work.resolve("mapping.$extension")
}

internal data class StagedMapping(
    val file: File,
    val displayName: String,
    val format: MappingFormat,
    val sizeBytes: Long,
)

internal data class InstalledApkSet(
    val displayName: String,
    val files: List<File>,
    val packageName: String? = null,
    val verifyUnchanged: () -> Unit,
)

internal class InputImportException(val reason: Reason, cause: Throwable? = null) : IOException(cause) {
    enum class Reason { UNSUPPORTED, MALFORMED, TOO_LARGE, UNREADABLE, LOW_STORAGE, PACKAGE_CHANGED }
}

internal class StagedInputStore(
    private val directory: () -> File,
    private val maxBytes: Long = STAGED_INPUT_LIMIT_BYTES,
    private val usableBytes: (File) -> Long = File::getUsableSpace,
) {
    suspend fun load(): StagedInput? = access { root ->
        val current = readSelection(root)
        prune(root, current?.file)
        deleteIfPossible(root.resolve(MAPPINGS))
        current
    }

    suspend fun stageMapping(document: () -> InputDocument): StagedMapping = access { root ->
        val source = document()
        val name = safeDisplayName(source.displayName)
        val extension = name.substringAfterLast('.', "")
        val format = MappingFormat.entries.firstOrNull { it.extension.equals(extension, ignoreCase = true) }
            ?: throw InputImportException(InputImportException.Reason.UNSUPPORTED)
        val directory = root.resolve(MAPPINGS)
        Files.createDirectories(directory.toPath())
        source.sizeBytes?.let { size ->
            if (size > DEOBFUSCATION_MAPPING_LIMIT_BYTES) throw InputImportException(InputImportException.Reason.TOO_LARGE)
            requireStorageSpace(directory, size, usableBytes)
        }
        val target = Files.createTempFile(directory.toPath(), "mapping-", ".${format.extension}").toFile()
        var staged = false
        try {
            val size = copy(source.open, target, DEOBFUSCATION_MAPPING_LIMIT_BYTES)
            if (size == 0L) throw InputImportException(InputImportException.Reason.MALFORMED)
            if (!target.setReadOnly()) throw IOException("Could not make the staged mapping read-only")
            val suffix = ".$extension"
            val displayName = name.dropLast(suffix.length).limitLength(MAX_NAME_LENGTH - suffix.length) + suffix
            staged = true
            StagedMapping(target, displayName, format, size)
        } finally {
            if (!staged) deleteIfPossible(target)
        }
    }

    fun discardMapping(mapping: StagedMapping) = deleteIfPossible(mapping.file)

    suspend fun <T> withInput(id: UUID, action: suspend (StagedInput) -> T): T? = withContext(Dispatchers.IO) {
        val input = lock.withLock {
            val staged = readSelection(directory())?.takeIf { it.id == id } ?: return@withContext null
            leases[staged.file] = leases.getOrDefault(staged.file, 0) + 1
            staged
        }
        try {
            action(input)
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    val readers = checkNotNull(leases[input.file])
                    if (readers > 1) {
                        leases[input.file] = readers - 1
                    } else {
                        leases.remove(input.file)
                        if (retired.remove(input.file)) deleteIfPossible(input.file)
                    }
                }
            }
        }
    }

    suspend fun stage(document: () -> InputDocument): StagedInput = access { root ->
        val source = document()
        val name = safeDisplayName(source.displayName)
        val namedFormat = InputFormat.fromName(name)
        val format = namedFormat ?: InputFormat.fromMimeType(source.mimeType())
            ?: throw InputImportException(InputImportException.Reason.UNSUPPORTED)
        val displayName = if (namedFormat != null) {
            val extension = name.takeLast(format.extension.length + 1)
            name.dropLast(extension.length).limitLength(MAX_NAME_LENGTH - extension.length) + extension
        } else {
            name.limitLength(MAX_NAME_LENGTH).ifEmpty { "input.${format.extension}" }
        }
        publish(root, displayName, format) { pending ->
            source.sizeBytes?.let { expected ->
                if (expected > maxBytes) throw InputImportException(InputImportException.Reason.TOO_LARGE)
                requireStorageSpace(root, expected, usableBytes)
            }
            val size = copy(source.open, pending, maxBytes)
            validatePayload(pending, format)
            size
        }
    }

    suspend fun stageInstalledApp(document: () -> InstalledApkSet): StagedInput = access { root ->
        val source = document()
        val count = source.files.size
        if (count !in 1..MAX_APK_PARTS) throw InputImportException(InputImportException.Reason.UNREADABLE)
        val format = InputFormat.APK
        val name = safeDisplayName(source.displayName).removeSuffix(".apk").limitLength(MAX_NAME_LENGTH - 4)
        val partNames = source.files.mapIndexed { index, file ->
            safeDisplayName(file.name).limitLength(MAX_NAME_LENGTH).ifEmpty {
                if (index == 0) "base.apk" else "split-$index.apk"
            }
        }
        publish(root, "${name.ifEmpty { "input" }}.apk", format, count, source.packageName, partNames) { pending ->
            var remaining = maxBytes
            val sizes = source.files.map { file ->
                val size = installedSize(file.toPath())
                if (size > remaining) throw InputImportException(InputImportException.Reason.TOO_LARGE)
                remaining -= size
                size
            }
            val total = maxBytes - remaining
            requireStorageSpace(root, total, usableBytes)
            val targets = if (count == 1) {
                listOf(pending)
            } else {
                Files.createDirectory(pending.toPath())
                apkParts(pending, count)
            }
            source.files.forEachIndexed { index, file ->
                val path = file.toPath()
                val size = sizes[index]
                val target = targets[index]
                val copied = copy(
                    { readInstalledApk { Files.newInputStream(path) } }, target, size,
                    InputImportException.Reason.PACKAGE_CHANGED,
                )
                if (copied != size || installedSize(path) != size) {
                    throw InputImportException(InputImportException.Reason.PACKAGE_CHANGED)
                }
                validatePayload(target, format)
            }
            source.verifyUnchanged()
            total
        }
    }

    private suspend fun publish(
        root: File,
        displayName: String,
        format: InputFormat,
        apkCount: Int = 1,
        packageName: String? = null,
        apkPartNames: List<String> = emptyList(),
        prepare: suspend (File) -> Long,
    ): StagedInput {
        val previous = readSelection(root)
        prune(root, previous?.file)
        val id = UUID.randomUUID()
        val extension = if (apkCount > 1) APK_SET_EXTENSION else format.extension
        val target = root.resolve("$id.$extension")
        val pending = root.resolve(PENDING_PAYLOAD)
        val pendingSelection = root.resolve(PENDING_SELECTION)
        var published = false

        return try {
            val staged = StagedInput(id, target, displayName, format, prepare(pending), apkCount, packageName, apkPartNames)
            // The selection record commits only after its payload and metadata are complete.
            writeSelection(pendingSelection, staged)
            currentCoroutineContext().ensureActive()
            Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE)
            Files.move(pendingSelection.toPath(), root.resolve(SELECTION).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            published = true
            staged
        } finally {
            deleteIfPossible(pending)
            deleteIfPossible(pendingSelection)
            val obsolete = if (published) previous?.file else target
            if (obsolete != null && obsolete in leases) retired.add(obsolete) else deleteIfPossible(obsolete)
        }
    }

    private suspend fun <T> access(block: suspend (File) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                val root = directory()
                Files.createDirectories(root.toPath())
                block(root)
            } catch (error: IOException) {
                if (error !is InputImportException && error.isInsufficientStorage()) {
                    throw InputImportException(InputImportException.Reason.LOW_STORAGE, error)
                }
                throw error
            }
        }
    }

    private suspend fun copy(
        open: () -> InputStream,
        target: File,
        limit: Long,
        limitReason: InputImportException.Reason = InputImportException.Reason.TOO_LARGE,
    ): Long {
        val context = currentCoroutineContext()
        context.ensureActive()
        return open().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    context.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw InputImportException(InputImportException.Reason.UNREADABLE)
                    size += count
                    if (size > limit) throw InputImportException(limitReason)
                    output.write(buffer, 0, count)
                }
                context.ensureActive()
                output.fd.sync()
                size
            }
        }
    }

    private fun validatePayload(file: File, format: InputFormat) {
        if (!format.matches(file)) throw InputImportException(InputImportException.Reason.MALFORMED)
    }

    private fun installedSize(path: Path): Long {
        val attributes = readInstalledApk { Files.readAttributes(path, BasicFileAttributes::class.java) }
        if (!attributes.isRegularFile) throw InputImportException(InputImportException.Reason.UNREADABLE)
        return attributes.size()
    }

    private inline fun <T> readInstalledApk(read: () -> T): T = try {
        read()
    } catch (error: NoSuchFileException) {
        throw InputImportException(InputImportException.Reason.PACKAGE_CHANGED, error)
    } catch (error: IOException) {
        throw InputImportException(InputImportException.Reason.UNREADABLE, error)
    }

    private fun readSelection(root: File): StagedInput? {
        val record = root.resolve(SELECTION).toPath()
        return try {
            DataInputStream(Files.newInputStream(record)).use { input ->
                val id = UUID(input.readLong(), input.readLong())
                val extension = input.readUTF()
                val split = extension == APK_SET_EXTENSION
                val format = if (split) InputFormat.APK else
                    InputFormat.entries.firstOrNull { it.extension == extension } ?: return null
                val displayName = input.readUTF()
                val count = if (split) input.readInt() else 1
                val file = root.resolve("$id.$extension")
                val parts = if (split) {
                    if (count !in 2..MAX_APK_PARTS || !Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) return null
                    apkParts(file, count)
                } else {
                    listOf(file)
                }
                var total = 0L
                for (part in parts) {
                    val attributes = Files.readAttributes(part.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    val size = attributes.size()
                    if (!attributes.isRegularFile || size !in 1..(maxBytes - total)) return null
                    total += size
                }
                val metadata = input.read()
                val packageName = if (metadata == INSTALLED_METADATA) input.readUTF().ifEmpty { null } else null
                val partNames = if (metadata == INSTALLED_METADATA && format == InputFormat.APK) {
                    List(count) { input.readUTF() }
                } else {
                    emptyList()
                }
                StagedInput(id, file, displayName, format, total, count, packageName, partNames)
            }
        } catch (_: NoSuchFileException) {
            null
        } catch (_: EOFException) {
            null
        } catch (_: UTFDataFormatException) {
            null
        }
    }

    private fun writeSelection(file: File, input: StagedInput) {
        file.outputStream().use { output ->
            DataOutputStream(output).apply {
                writeLong(input.id.mostSignificantBits)
                writeLong(input.id.leastSignificantBits)
                writeUTF(if (input.apkCount > 1) APK_SET_EXTENSION else input.format.extension)
                writeUTF(input.displayName)
                if (input.apkCount > 1) writeInt(input.apkCount)
                if (input.apkPartNames.isNotEmpty()) {
                    writeByte(INSTALLED_METADATA)
                    writeUTF(input.packageName.orEmpty())
                    input.apkPartNames.forEach(::writeUTF)
                }
                flush()
            }
            output.fd.sync()
        }
    }

    private fun prune(root: File, keep: File?) = try {
        Files.newDirectoryStream(root.toPath()).use { paths ->
            for (path in paths) {
                val name = path.fileName.toString()
                if (name != keep?.name &&
                    (name == PENDING_PAYLOAD || name == PENDING_SELECTION || ownedPayload.matches(name))
                ) {
                    val file = path.toFile()
                    if (file in leases) retired.add(file) else deletePayload(path)
                }
            }
        }
    } catch (error: DirectoryIteratorException) {
        throw error.cause ?: error
    }

    private fun deleteIfPossible(file: File?) {
        if (file == null) return
        try {
            deletePayload(file.toPath())
        } catch (_: IOException) {
            // The next access retries cleanup before allocating another payload.
        }
    }

    private fun deletePayload(path: Path) {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { parts ->
                for (part in parts) Files.deleteIfExists(part)
            }
        }
        Files.deleteIfExists(path)
    }

    companion object {
        private const val SELECTION = "selection"
        private const val PENDING_SELECTION = "selection.part"
        private const val PENDING_PAYLOAD = "payload.part"
        private const val MAPPINGS = "mappings"
        private const val APK_SET_EXTENSION = "apks"
        private const val INSTALLED_METADATA = 1
        private const val MAX_NAME_LENGTH = 200
        private val lock = Mutex()
        private val leases = mutableMapOf<File, Int>()
        private val retired = mutableSetOf<File>()
        private val ownedPayload = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(apks?|jar|dex|odex)")
    }
}

private fun safeDisplayName(name: String?): String = name.orEmpty()
    .substringAfterLast('/')
    .substringAfterLast('\\')
    .filterNot { it.isISOControl() || it.category in hiddenNameCharacters }
    .trim()
    .takeUnless { it == "." || it == ".." }
    .orEmpty()

private val hiddenNameCharacters = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

private fun String.limitLength(length: Int): String = take(length).trimEnd { it.isHighSurrogate() }
