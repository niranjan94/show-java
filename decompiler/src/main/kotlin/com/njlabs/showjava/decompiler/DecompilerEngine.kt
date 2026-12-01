package com.njlabs.showjava.decompiler

import java.io.File

enum class InputFormat {
    APK,
    DEX,
    JAR,
}

/** A source-only job with an empty staging directory and a separate caller-owned work directory. */
data class DecompilerRequest(
    val input: File,
    val format: InputFormat,
    val sourceDirectory: File,
    val workDirectory: File,
    val splitApks: List<File> = emptyList(),
    val onClassProgress: ((processed: Int, total: Int) -> Unit)? = null,
) {
    init {
        require(splitApks.isEmpty() || format == InputFormat.APK) { "Only APK inputs can have splits" }
    }
}

interface DecompilerEngine {
    val version: String
    val supportedFormats: Set<InputFormat>

    /** Returns the number of Java files staged, or throws if none could be written. */
    fun decompile(request: DecompilerRequest): Int
}
