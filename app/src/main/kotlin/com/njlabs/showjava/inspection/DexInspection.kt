package com.njlabs.showjava.inspection

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.instruction.formats.UnknownInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.util.Utf8Utils
import java.io.IOException
import java.util.concurrent.CancellationException

private const val MAX_DEX_ENTRY_BYTES = 16 * 1024 * 1024
private const val MAX_DEX_TOTAL_BYTES = 48 * 1024 * 1024
private const val MAX_DEX_ENTRIES = 32
private const val MAX_DEX_INSTRUCTIONS = 2_000_000
private const val MAX_DEX_FINDINGS = 100
private const val MAX_DEX_TIME_NANOS = 5_000_000_000L
private const val MAX_DESCRIPTOR_CHARS = 1000
private const val DEX_HEADER_BYTES = 112
private const val DEX_CHECK = "bytecode.patterns"

internal fun inspectDex(
    input: InspectionInput,
    report: InspectionReport,
    checkpoint: () -> Unit = {},
): InspectionReport {
    require(report.snapshotId == input.snapshotId)
    return DexScan(checkpoint).run(input, report)
}

private class DexScan(private val checkpoint: () -> Unit) {
    private val started = System.nanoTime()
    private val archiveBudget = ApkArchiveBudget(inflatedLimit = MAX_DEX_TOTAL_BYTES.toLong())
    private val findings = mutableListOf<InspectionFinding>()
    private val coverage = mutableListOf<InspectionCoverage>()
    private var entries = 0
    private var instructions = 0

    fun run(input: InspectionInput, report: InspectionReport): InspectionReport {
        val sources = input.parts.associateBy(InspectionInputPart::ordinal)
        try {
            for (part in report.parts) {
                checkTime()
                if (part.status != PartStatus.SCANNED) {
                    gap(part.ordinal, "DEX entries could not be inventoried for this part.")
                    continue
                }
                if (part.dex.isEmpty()) continue
                val source = sources[part.ordinal]?.file
                if (source == null) {
                    gap(part.ordinal, "The APK part is unavailable for bytecode inspection.")
                    continue
                }
                try {
                    BoundedApk.open(source, archiveBudget, ::checkTime).use { archive ->
                        for (path in part.dex) scanEntry(archive, part.ordinal, path)
                    }
                } catch (error: IOException) {
                    if (error is DexScanLimit) throw error
                    gap(part.ordinal, "This APK part could not be opened within the bytecode scan limits.")
                }
            }
        } catch (error: DexScanLimit) {
            gap(error.partOrdinal, checkNotNull(error.message))
        }

        return report.copy(
            findings = report.findings.filterNot { it.area == InspectionArea.BYTECODE } + findings + coverage.map { gap ->
                InspectionFinding(
                    DEX_CHECK, sha256("${gap.partOrdinal}\n${gap.message}".encodeToByteArray()).take(24), FindingState.NOT_CHECKED,
                    InspectionArea.BYTECODE, "Bytecode patterns not fully checked", null, null, null, gap.message, null,
                    emptyList(), null, partOrdinal = gap.partOrdinal,
                )
            },
            coverage = report.coverage.filterNot { it.area == InspectionArea.BYTECODE } + coverage,
            expandedDex = true,
        )
    }

    private fun scanEntry(archive: BoundedApk, part: Int, path: String) {
        if (++entries > MAX_DEX_ENTRIES) throw DexScanLimit("Bytecode entry scan limit reached.", part)
        try {
            val bytes = archive.read(path, MAX_DEX_ENTRY_BYTES) ?: throw IOException("DEX entry is missing")
            validateDex(bytes, ::checkTime)
            val startingFindings = findings.size
            try {
                scanCode(DexBackedDexFile(null, bytes), part, path)
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                findings.subList(startingFindings, findings.size).clear()
                throw IOException("Invalid DEX code", error)
            }
        } catch (error: InspectionLimitException) {
            gap(part, "${redactInspectionText(path)} exceeded the bytecode entry scan limits.")
        } catch (error: IOException) {
            if (error is DexScanLimit) throw error
            gap(part, "${redactInspectionText(path)} is malformed, unsupported, or ambiguous.")
        }
    }

    private fun scanCode(dex: DexBackedDexFile, part: Int, path: String) {
        for (type in dex.classes) {
            checkTime()
            for (method in type.methods) {
                checkTime()
                val body = method.implementation ?: continue
                val size = body.instructionsSize
                var address = 0
                var previous: Instruction? = null
                for (instruction in body.instructions) {
                    if (++instructions > MAX_DEX_INSTRUCTIONS) {
                        throw DexScanLimit("Bytecode instruction scan limit reached.", part)
                    }
                    if (instructions % 256 == 0) checkTime()
                    val width = instruction.codeUnits
                    require(instruction !is UnknownInstruction && width in 1..(size - address))
                    val signal = instruction.signal(method, previous)
                    if (signal != null) record(part, path, method, address, signal)
                    previous = instruction
                    address += width
                }
                require(address == size)
            }
        }
    }

    private fun record(part: Int, path: String, method: MethodReference, address: Int, signal: DexSignal) {
        if (findings.size >= MAX_DEX_FINDINGS) throw DexScanLimit("Bytecode finding limit reached.", part)
        val descriptor = method.descriptor()
        val position = "$descriptor @ 0x${address.toString(16)}"
        val displayPosition = safeDisplay(position)
        val id = sha256("${signal.ruleId}\n$part\n$path\n$position".encodeToByteArray()).take(24)
        findings += InspectionFinding(
            ruleId = signal.ruleId,
            evidenceId = id,
            state = FindingState.REVIEW,
            area = InspectionArea.BYTECODE,
            title = signal.title,
            observed = signal.observed,
            guard = null,
            applies = "Packaged DEX. Runtime reachability is unknown.",
            why = signal.why,
            check = signal.check,
            evidence = listOf(
                InspectionEvidence(
                    part, path, displayPosition, "$displayPosition\n${signal.instruction}",
                    highlight = signal.instruction,
                    reconstructed = true,
                ),
            ),
            referenceUrl = signal.reference,
        )
    }

    private fun checkTime() {
        checkpoint()
        if (System.nanoTime() - started > MAX_DEX_TIME_NANOS) throw DexScanLimit("Bytecode time limit reached.")
    }

    private fun gap(part: Int?, message: String) {
        coverage += InspectionCoverage(DEX_CHECK, InspectionArea.BYTECODE, message, part)
    }
}

private class DexScanLimit(message: String, val partOrdinal: Int? = null) : IOException(message)

private enum class DexSignal(
    val ruleId: String,
    val title: String,
    val observed: String,
    val instruction: String,
    val why: String,
    val check: String,
    val reference: String,
) {
    WEBVIEW_DEBUGGING(
        "bytecode.webview.debugging", "WebView debugging may be enabled", "Adjacent encoded argument: true",
        "WebView.setWebContentsDebuggingEnabled(Z)V",
        "WebView debugging can expose page content to a connected debugger.",
        "Confirm the argument along reachable paths and restrict debugging to development builds.",
        "https://developer.android.com/reference/android/webkit/WebView#setWebContentsDebuggingEnabled(boolean)",
    ),
    WEBVIEW_TLS(
        "bytecode.webview.tls-error", "WebView TLS error handler calls proceed", "SslErrorHandler.proceed()",
        "SslErrorHandler.proceed()V",
        "Proceeding after a TLS error can expose content from an unauthenticated connection.",
        "Trace the handler and confirm that certificate errors cancel the request.",
        "https://developer.android.com/reference/android/webkit/WebViewClient#onReceivedSslError(android.webkit.WebView,android.webkit.SslErrorHandler,android.net.http.SslError)",
    ),
}

private fun Instruction.signal(method: MethodReference, previous: Instruction?): DexSignal? {
    val reference = (this as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    if (opcode == Opcode.INVOKE_STATIC || opcode == Opcode.INVOKE_STATIC_RANGE) {
        if (
            reference.definingClass == "Landroid/webkit/WebView;" &&
            reference.name == "setWebContentsDebuggingEnabled" && reference.returnType == "V" &&
            reference.parameterTypes.contentEqualsTypes("Z") && firstArgumentRegister()?.let { previous?.isOne(it) } == true
        ) return DexSignal.WEBVIEW_DEBUGGING
    }
    if (opcode == Opcode.INVOKE_VIRTUAL || opcode == Opcode.INVOKE_VIRTUAL_RANGE) {
        if (
            reference.definingClass == "Landroid/webkit/SslErrorHandler;" && reference.name == "proceed" &&
            reference.returnType == "V" && reference.parameterTypes.isEmpty() &&
            method.name == "onReceivedSslError" && method.returnType == "V" && method.parameterTypes.contentEqualsTypes(
                "Landroid/webkit/WebView;", "Landroid/webkit/SslErrorHandler;", "Landroid/net/http/SslError;",
            )
        ) return DexSignal.WEBVIEW_TLS
    }
    return null
}

private fun List<CharSequence>.contentEqualsTypes(vararg types: String): Boolean =
    size == types.size && indices.all { index -> this[index].contentEquals(types[index]) }

private fun Instruction.firstArgumentRegister(): Int? = when (this) {
    is Instruction35c -> registerC.takeIf { registerCount == 1 }
    is Instruction3rc -> startRegister.takeIf { registerCount == 1 }
    else -> null
}

private fun Instruction.isOne(register: Int): Boolean =
    (opcode == Opcode.CONST_4 || opcode == Opcode.CONST_16 || opcode == Opcode.CONST) &&
        (this as OneRegisterInstruction).registerA == register && (this as NarrowLiteralInstruction).narrowLiteral == 1

private fun MethodReference.descriptor(): String = buildString {
    append(definingClass)
    append("->")
    append(name)
    append('(')
    for (parameter in parameterTypes) {
        if (parameter.length > MAX_DESCRIPTOR_CHARS - length) throw InspectionLimitException("DEX method descriptor is too long")
        append(parameter)
    }
    append(')')
    append(returnType)
    if (length > MAX_DESCRIPTOR_CHARS) throw InspectionLimitException("DEX method descriptor is too long")
}

private data class DexTables(
    val dataStart: Long,
    val strings: IntRange,
    val types: IntRange,
    val prototypes: IntRange,
    val classes: IntRange,
)

private fun readDexTables(bytes: ByteArray, checkpoint: () -> Unit): DexTables {
    fun invalid() = IOException("Invalid DEX structure")
    if (bytes.size < DEX_HEADER_BYTES || bytes.u32(0) != 0x0a786564L || bytes[7] != 0.toByte() ||
        bytes.u32(32) != bytes.size.toLong() || bytes.u32(36) != DEX_HEADER_BYTES.toLong() ||
        bytes.u32(40) != 0x12345678L
    ) throw invalid()

    val dataStart = bytes.u32(108)
    if (dataStart !in DEX_HEADER_BYTES.toLong()..bytes.size.toLong() || bytes.u32(104) != bytes.size - dataStart) {
        throw invalid()
    }
    fun table(headerOffset: Int, itemBytes: Int, limit: Int): IntRange {
        val count = bytes.u32(headerOffset)
        val start = bytes.u32(headerOffset + 4)
        if (count > limit) throw InspectionLimitException("DEX table exceeds the scan limit")
        if (count == 0L) return IntRange.EMPTY
        if (start < DEX_HEADER_BYTES || start + count * itemBytes > dataStart || start % 4 != 0L) throw invalid()
        return start.toInt()..(start + (count - 1) * itemBytes).toInt()
    }

    val map = bytes.dexDataOffset(bytes.u32(52), 4, dataStart)
    val mapItems = bytes.u32(map)
    if (mapItems !in 1..128 || map + 4 + mapItems * 12 > bytes.size) throw invalid()
    val strings = table(56, 4, 262_144)
    val types = table(64, 4, 65_535)
    val prototypes = table(72, 12, 65_535)
    table(80, 8, 65_535)
    table(88, 8, 65_535)
    val classes = table(96, 32, 65_535)

    for (entry in strings step 4) {
        if ((entry - strings.first) % 1024 == 0) checkpoint()
        val start = bytes.dexDataOffset(bytes.u32(entry), 1, dataStart)
        val length = DexUlebReader(bytes, start).read()
        if (length > 65_536) throw InspectionLimitException("DEX string exceeds the scan limit")
        if (length >= bytes.size - start) throw invalid()
    }
    return DexTables(dataStart, strings, types, prototypes, classes)
}

private fun validateDex(bytes: ByteArray, checkpoint: () -> Unit) {
    val (dataStart, _, _, prototypes, classes) = readDexTables(bytes, checkpoint)
    fun invalid() = IOException("Invalid DEX structure")
    for (entry in prototypes step 12) {
        if ((entry - prototypes.first) % 768 == 0) checkpoint()
        val offset = bytes.u32(entry + 8)
        if (offset == 0L) continue
        val start = bytes.dexDataOffset(offset, 4, dataStart)
        val count = bytes.u32(start)
        if (count > 255 || start + 4 + count * 2 > bytes.size) throw invalid()
    }
    val classDataOffsets = mutableSetOf<Int>()
    for (entry in classes step 32) {
        if ((entry - classes.first) % 2048 == 0) checkpoint()
        val annotations = bytes.u32(entry + 20)
        if (annotations != 0L) {
            val start = bytes.dexDataOffset(annotations, 16, dataStart)
            val count = bytes.u32(start + 4) + bytes.u32(start + 8) + bytes.u32(start + 12)
            if (count > 8192 || start + 16 + count * 8 > bytes.size) throw invalid()
        }
        val offset = bytes.u32(entry + 24)
        if (offset == 0L) continue
        val start = bytes.dexDataOffset(offset, 4, dataStart)
        if (!classDataOffsets.add(start)) throw invalid()
        val classData = DexUlebReader(bytes, start)
        val fields = classData.read() + classData.read()
        val methods = classData.read() + classData.read()
        if (fields > 65_535 || methods > 65_535) throw invalid()
        repeat(fields.toInt()) { index ->
            if (index % 256 == 0) checkpoint()
            classData.read()
            classData.read()
        }
        repeat(methods.toInt()) { index ->
            if (index % 256 == 0) checkpoint()
            classData.read()
            classData.read()
            val code = classData.read()
            if (code != 0L) {
                val startCode = bytes.dexDataOffset(code, 16, dataStart)
                val units = bytes.u32(startCode + 12)
                if (startCode + 16 + units * 2 > bytes.size) throw invalid()
            }
        }
    }
}

internal fun matchDexClassDescriptors(
    bytes: ByteArray,
    descriptors: Set<String>,
    checkpoint: () -> Unit,
): Set<String> {
    val (dataStart, strings, types, _, classes) = readDexTables(bytes, checkpoint)
    val version = bytes.decodeToString(4, 7)
    if (version !in setOf("035", "037", "038", "039", "040")) {
        throw IOException("Unsupported DEX version")
    }
    val seenTypes = mutableSetOf<Long>()
    val byteLength = IntArray(1)
    var remainingDescriptorBytes = bytes.size
    return buildSet {
        for (entry in classes step 32) {
            if ((entry - classes.first) % 8192 == 0) checkpoint()
            val typeIndex = bytes.u32(entry)
            if (!seenTypes.add(typeIndex)) throw IOException("Duplicate DEX class definition")
            val stringIndex = bytes.u32(types.dexIdOffset(typeIndex))
            val start = bytes.dexDataOffset(bytes.u32(strings.dexIdOffset(stringIndex)), 2, dataStart)
            val reader = DexUlebReader(bytes, start)
            val length = reader.read().toInt()
            val offset = reader.offset
            if (length > MAX_DESCRIPTOR_CHARS || length > remainingDescriptorBytes) {
                throw InspectionLimitException("DEX class descriptors exceed the scan limit")
            }
            if (length < 3 || length >= bytes.size - offset || bytes[offset] != 'L'.code.toByte()) {
                throw IOException("Invalid DEX class descriptor")
            }
            val descriptor = try {
                Utf8Utils.utf8BytesWithUtf16LengthToString(bytes, offset, length, byteLength)
            } catch (error: RuntimeException) {
                throw IOException("Invalid DEX class descriptor", error)
            }
            remainingDescriptorBytes -= byteLength[0]
            if (remainingDescriptorBytes < 0) throw InspectionLimitException("DEX class descriptors exceed the scan limit")
            val end = offset + byteLength[0]
            if (end >= bytes.size || bytes[end] != 0.toByte() || !descriptor.isDexClassDescriptor(version == "040")) {
                throw IOException("Invalid DEX class descriptor")
            }
            if (descriptor in descriptors) add(descriptor)
        }
    }
}

private fun String.isDexClassDescriptor(allowsSpaces: Boolean): Boolean {
    if (length < 3 || first() != 'L' || last() != ';') return false
    var offset = 1
    var hasName = false
    while (offset < lastIndex) {
        val character = Character.codePointAt(this, offset)
        if (character == '/'.code) {
            if (!hasName) return false
            hasName = false
        } else {
            if (!isDexNameCharacter(character, allowsSpaces)) return false
            hasName = true
        }
        offset += Character.charCount(character)
    }
    return hasName
}

// SimpleNameChar in https://source.android.com/docs/core/runtime/dex-format#simplename
private fun isDexNameCharacter(character: Int, allowsSpaces: Boolean): Boolean = when (character) {
    in 'A'.code..'Z'.code, in 'a'.code..'z'.code, in '0'.code..'9'.code, '$'.code, '-'.code, '_'.code,
    in 0x00a1..0x1fff, in 0x2010..0x2027, in 0x2030..0xd7ff, in 0xe000..0xffef, in 0x10000..0x10ffff -> true
    ' '.code, 0x00a0, in 0x2000..0x200a, 0x202f -> allowsSpaces
    else -> false
}

private fun IntRange.dexIdOffset(index: Long): Int {
    val offset = first + 4L * index
    if (offset > last) throw IOException("Invalid DEX identifier index")
    return offset.toInt()
}

private fun ByteArray.dexDataOffset(offset: Long, length: Int, dataStart: Long): Int {
    if (offset !in dataStart..(size - length).toLong()) throw IOException("Invalid DEX data offset")
    return offset.toInt()
}

private class DexUlebReader(private val bytes: ByteArray, start: Int) {
    var offset = start
        private set

    fun read(): Long {
        var value = 0L
        for (shift in 0..28 step 7) {
            if (offset >= bytes.size) throw IOException("Truncated DEX data")
            val next = bytes[offset++].toInt() and 0xff
            value = value or ((next.toLong() and 0x7f) shl shift)
            if (next < 128 && value <= 0xffffffffL) return value
        }
        throw IOException("Invalid DEX integer")
    }
}
