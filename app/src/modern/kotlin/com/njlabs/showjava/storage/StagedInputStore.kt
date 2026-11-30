package com.njlabs.showjava.storage

import kotlinx.coroutines.Dispatchers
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
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

internal const val STAGED_INPUT_LIMIT_BYTES = 2L * 1024 * 1024 * 1024

internal data class StagedInput(
    val id: UUID,
    val file: File,
    val displayName: String,
    val format: InputFormat,
    val sizeBytes: Long,
)

internal data class InputDocument(
    val displayName: String?,
    val mimeType: () -> String?,
    val open: () -> InputStream,
)

internal class InputImportException(val reason: Reason) : IOException() {
    enum class Reason { UNSUPPORTED, MALFORMED, TOO_LARGE, UNREADABLE }
}

internal class StagedInputStore(
    private val directory: () -> File,
    private val maxBytes: Long = STAGED_INPUT_LIMIT_BYTES,
) {
    suspend fun load(): StagedInput? = access { root ->
        val current = readSelection(root)
        prune(root, current?.file)
        current
    }

    suspend fun stage(document: () -> InputDocument): StagedInput = access { root ->
        val previous = readSelection(root)
        prune(root, previous?.file)

        val source = document()
        val name = safeDisplayName(source.displayName)
        val namedFormat = InputFormat.fromName(name)
        val format = namedFormat ?: InputFormat.fromMimeType(source.mimeType())
            ?: throw InputImportException(InputImportException.Reason.UNSUPPORTED)
        val id = UUID.randomUUID()
        val target = root.resolve("$id.${format.extension}")
        val pending = root.resolve(PENDING_PAYLOAD)
        val pendingSelection = root.resolve(PENDING_SELECTION)
        var published = false

        try {
            val size = copy(source, pending)
            if (!format.matches(pending)) {
                throw InputImportException(InputImportException.Reason.MALFORMED)
            }

            val displayName = if (namedFormat != null) {
                val extension = name.takeLast(format.extension.length + 1)
                name.dropLast(extension.length).limitLength(MAX_NAME_LENGTH - extension.length) + extension
            } else {
                name.limitLength(MAX_NAME_LENGTH).ifEmpty { "input.${format.extension}" }
            }
            val staged = StagedInput(id, target, displayName, format, size)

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
            deleteIfPossible(if (published) previous?.file else target)
        }
    }

    private suspend fun <T> access(block: suspend (File) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val root = directory()
            Files.createDirectories(root.toPath())
            block(root)
        }
    }

    private suspend fun copy(source: InputDocument, target: File): Long {
        val context = currentCoroutineContext()
        context.ensureActive()
        return source.open().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    context.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw InputImportException(InputImportException.Reason.UNREADABLE)
                    size += count
                    if (size > maxBytes) throw InputImportException(InputImportException.Reason.TOO_LARGE)
                    output.write(buffer, 0, count)
                }
                context.ensureActive()
                output.fd.sync()
                size
            }
        }
    }

    private fun readSelection(root: File): StagedInput? {
        val record = root.resolve(SELECTION).toPath()
        return try {
            DataInputStream(Files.newInputStream(record)).use { input ->
                val id = UUID(input.readLong(), input.readLong())
                val extension = input.readUTF()
                val format = InputFormat.entries.firstOrNull { it.extension == extension } ?: return null
                val displayName = input.readUTF()
                val file = root.resolve("$id.${format.extension}")
                if (Files.notExists(file.toPath())) return null
                StagedInput(id, file, displayName, format, Files.size(file.toPath()))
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
                writeUTF(input.format.extension)
                writeUTF(input.displayName)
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
                    Files.deleteIfExists(path)
                }
            }
        }
    } catch (error: DirectoryIteratorException) {
        throw error.cause ?: error
    }

    private fun deleteIfPossible(file: File?) {
        if (file == null) return
        try {
            Files.deleteIfExists(file.toPath())
        } catch (_: IOException) {
            // The next access retries cleanup before allocating another payload.
        }
    }

    companion object {
        private const val SELECTION = "selection"
        private const val PENDING_SELECTION = "selection.part"
        private const val PENDING_PAYLOAD = "payload.part"
        private const val MAX_NAME_LENGTH = 200
        private val lock = Mutex()
        private val ownedPayload = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(apk|jar|dex|odex)")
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
