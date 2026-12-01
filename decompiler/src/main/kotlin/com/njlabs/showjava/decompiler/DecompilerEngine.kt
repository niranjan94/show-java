package com.njlabs.showjava.decompiler

import java.io.File
import java.io.IOException

enum class InputFormat {
    APK,
    DEX,
    JAR,
}

const val DEOBFUSCATION_MAPPING_LIMIT_BYTES = 16L * 1024 * 1024

data class DeobfuscationOptions(val enabled: Boolean = false, val mappingFile: File? = null)

class InvalidDeobfuscationMappingException(cause: Throwable? = null) :
    IOException("Could not apply the deobfuscation mapping", cause)

/** A source-only job with an empty staging directory and a separate caller-owned work directory. */
data class DecompilerRequest(
    val input: File,
    val format: InputFormat,
    val sourceDirectory: File,
    val workDirectory: File,
    val splitApks: List<File> = emptyList(),
    val deobfuscation: DeobfuscationOptions = DeobfuscationOptions(),
    val onClassProgress: ((processed: Int, total: Int) -> Unit)? = null,
) {
    init {
        require(splitApks.isEmpty() || format == InputFormat.APK) { "Only APK inputs can have splits" }
    }
}

data class DecompilerWorkerRequest(val engine: String, val androidSdk: Int, val request: DecompilerRequest) {
    fun encode(): List<String> = (listOf(
        VERSION,
        engine,
        request.format.name,
        androidSdk.toString(),
        request.sourceDirectory.absolutePath,
        request.workDirectory.absolutePath,
        request.deobfuscation.enabled.toString(),
        request.deobfuscation.mappingFile?.absolutePath.orEmpty(),
        request.input.absolutePath,
    ) + request.splitApks.map(File::getAbsolutePath)).also { lines ->
        require(lines.none { '\n' in it || '\r' in it }) { "Worker request contains a line break" }
    }

    companion object {
        private const val VERSION = "SHOWJAVA/3"

        fun decode(lines: List<String>): DecompilerWorkerRequest {
            require(lines.size >= 9 && lines.first() == VERSION) { "Invalid worker request" }
            val engine = lines[1]
            val mapping = lines[7].takeIf(String::isNotEmpty)?.let(::absoluteFile)
            require(mapping == null || engine == "JADX") { "Only JADX supports symbol mappings" }
            val request = DecompilerRequest(
                input = absoluteFile(lines[8]),
                format = InputFormat.valueOf(lines[2]),
                sourceDirectory = absoluteFile(lines[4]),
                workDirectory = absoluteFile(lines[5]),
                splitApks = lines.drop(9).map(::absoluteFile),
                deobfuscation = DeobfuscationOptions(lines[6].toBooleanStrict(), mapping),
            )
            return DecompilerWorkerRequest(engine, lines[3].toInt(), request)
        }

        private fun absoluteFile(value: String): File = File(value).also {
            require(it.isAbsolute) { "Worker paths must be absolute" }
        }
    }
}

interface DecompilerEngine {
    val version: String
    val supportedFormats: Set<InputFormat>

    /** Returns the number of Java files staged, or throws if none could be written. */
    fun decompile(request: DecompilerRequest): Int
}
