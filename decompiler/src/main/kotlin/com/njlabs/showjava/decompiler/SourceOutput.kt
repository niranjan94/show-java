package com.njlabs.showjava.decompiler

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW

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
        val data = source.toByteArray(Charsets.UTF_8)
        if (data.size.toLong() > byteLimit) throw IOException("Java source size exceeds $byteLimit remaining bytes")

        checkPathSegment(className)
        val packages = if (packageName.isEmpty()) emptyList() else packageName.split('.')
        packages.forEach(::checkPathSegment)

        val versionPath = if (runtimeVersion > 0) listOf("META-INF", "versions", runtimeVersion.toString()) else emptyList()
        var outputDirectory = root
        for (segment in versionPath + packages) {
            outputDirectory = outputDirectory.resolve(segment)
            createPackageDirectory(outputDirectory)
        }
        Files.write(outputDirectory.resolve("$className.java"), data, CREATE_NEW)
        filesWritten++
        bytesWritten += data.size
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
