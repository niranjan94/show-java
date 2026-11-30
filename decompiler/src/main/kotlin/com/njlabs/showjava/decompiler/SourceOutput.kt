package com.njlabs.showjava.decompiler

import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

internal class SourceOutput(request: DecompilerRequest, engine: DecompilerEngine) {
    private val root = request.sourceDirectory.toPath().toAbsolutePath().normalize()
    private var filesWritten = 0
    private var bytesWritten = 0L

    init {
        require(request.format in engine.supportedFormats) { "Unsupported input format: ${request.format}" }
        require(request.input.isFile) { "Input must be a file" }
        require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "Source directory must exist" }
        require(Files.newDirectoryStream(root).use { !it.iterator().hasNext() }) { "Source directory must be empty" }
        val work = request.workDirectory.toPath().toRealPath()
        require(Files.isDirectory(work) && !work.startsWith(root.toRealPath())) {
            "Work directory must exist outside the source directory"
        }
    }

    fun write(packageName: String, className: String, source: String, runtimeVersion: Int = 0) {
        if (source.isEmpty()) return
        if (filesWritten >= MAX_FILES) throw IOException("Java source file count exceeds $MAX_FILES")

        val byteLimit = minOf(MAX_FILE_BYTES, MAX_TOTAL_BYTES - bytesWritten)
        if (source.length.toLong() > byteLimit) throw IOException("Java source size exceeds $byteLimit remaining bytes")

        checkPathSegment(className)
        val packages = if (packageName.isEmpty()) emptyList() else packageName.split('.')
        packages.forEach(::checkPathSegment)

        val versionPath = if (runtimeVersion > 0) listOf("META-INF", "versions", runtimeVersion.toString()) else emptyList()
        var outputDirectory = root
        for (segment in versionPath + packages) {
            outputDirectory = outputDirectory.resolve(segment)
            createPackageDirectory(outputDirectory)
        }
        val path = outputDirectory.resolve("$className.java")
        val sink = LimitedSourceStream(Files.newOutputStream(path, CREATE_NEW, WRITE), byteLimit)
        try {
            sink.bufferedWriter(Charsets.UTF_8).use { writer ->
                var offset = 0
                while (offset < source.length) {
                    val length = minOf(8 * 1024, source.length - offset)
                    writer.write(source, offset, length)
                    offset += length
                }
            }
        } catch (error: IOException) {
            try {
                Files.deleteIfExists(path)
            } catch (cleanup: IOException) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
        filesWritten++
        bytesWritten += sink.bytesWritten
    }

    fun finish(): Int {
        if (filesWritten == 0) throw IOException("Decompiler produced no Java sources")
        return filesWritten
    }

    private fun createPackageDirectory(path: Path) {
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
    }

    private fun checkPathSegment(segment: String) {
        if (segment.isEmpty() || segment == "." || segment == ".." || segment.any { it in "/\\:" || it.isISOControl() }) {
            throw IOException("Invalid Java source path segment")
        }
    }

    private companion object {
        const val MAX_FILES = 100_000
        const val MAX_FILE_BYTES = 16L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
    }
}

private class LimitedSourceStream(output: OutputStream, private val limit: Long) : FilterOutputStream(output) {
    var bytesWritten = 0L
        private set

    override fun write(value: Int) {
        checkLength(1)
        out.write(value)
        bytesWritten++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        checkLength(length)
        out.write(bytes, offset, length)
        bytesWritten += length
    }

    private fun checkLength(length: Int) {
        if (length > limit - bytesWritten) throw IOException("Java source size exceeds $limit remaining bytes")
    }
}
