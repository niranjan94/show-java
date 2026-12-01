package com.njlabs.showjava.hybrid.hermes

import java.io.IOException
import java.nio.channels.FileChannel
import java.util.BitSet

internal const val HERMES_INPUT_BYTES = 64L * 1024 * 1024
internal const val HERMES_FUNCTION_PAGE = 128

private const val MAX_FUNCTION_BYTES = 1024 * 1024
private const val MAX_SWITCH_CASES = 16_384
private const val MAX_EXCEPTION_HANDLERS = 16_384
private const val MAX_NAME_BYTES = 512
private const val MAX_LITERAL_UNITS = 96
private val NON_PRINTABLE_NAME_CATEGORIES = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

internal enum class HermesDecodeFailure { UNSUPPORTED, MALFORMED, LIMIT }

internal class HermesDecodeException(val kind: HermesDecodeFailure, message: String) : IOException(message)

internal fun malformedHermes(message: String): Nothing = throw HermesDecodeException(HermesDecodeFailure.MALFORMED, message)
internal fun limitHermes(message: String): Nothing = throw HermesDecodeException(HermesDecodeFailure.LIMIT, message)
internal fun unsupportedHermes(message: String): Nothing = throw HermesDecodeException(HermesDecodeFailure.UNSUPPORTED, message)

internal data class HermesFunction(val id: Int, val name: String, val offset: Int, val byteLength: Int)

internal class HermesDecoder private constructor(
    private val reader: HermesReader,
    private val format: HermesFormat,
    private val opcodes: List<HermesOpcode>,
) {
    val version: Int get() = format.version
    val functionCount: Int get() = format.functionCount

    private val codeSpans = LongArray(functionCount)
    private var uniqueSpans = 0
    private var infoStart = format.debugStart

    init {
        for (id in 0 until functionCount) {
            if (id % 256 == 0) reader.checkpoint()
            val header = format.function(reader, id)
            if (header.offset < format.codeStart || header.byteLength <= 0 ||
                header.offset + header.byteLength > format.debugStart || header.nameIndex >= format.stringCount
            ) malformedHermes("Invalid function range or name index")
            if (header.infoStart != 0) {
                if (header.infoStart < format.codeStart || header.infoStart >= format.debugStart ||
                    header.infoStart % 4 != 0
                ) malformedHermes("Invalid function metadata")
                infoStart = minOf(infoStart, header.infoStart)
            }
            codeSpans[id] = span(header.offset, header.byteLength)
        }
        codeSpans.sort()
        var previous = -1L
        var end = format.codeStart.toLong()
        for (index in codeSpans.indices) {
            val current = codeSpans[index]
            if (current == previous) continue
            val offset = current ushr 32
            val length = current and 0xffff_ffffL
            if (offset < end || offset + length > infoStart) malformedHermes("Overlapping function bytecode")
            codeSpans[uniqueSpans++] = current
            previous = current
            end = offset + length
        }
    }

    fun functions(start: Int, count: Int): List<HermesFunction> {
        require(start in 0..functionCount && count in 1..HERMES_FUNCTION_PAGE)
        return (start until minOf(start + count, functionCount)).map { id ->
            reader.checkpoint()
            val header = format.function(reader, id)
            HermesFunction(id, readString(header.nameIndex).name(), header.offset.toInt(), header.byteLength.toInt())
        }
    }

    fun disassemble(functionId: Int, writeLine: (String) -> Unit) {
        require(functionId in 0 until functionCount)
        val header = format.function(reader, functionId)
        if (header.byteLength > MAX_FUNCTION_BYTES) limitHermes("Function bytecode exceeds the decoder limit")
        val codeOffset = header.offset.toInt()
        val codeBytes = header.byteLength.toInt()
        val spanIndex = codeSpans.binarySearch(span(header.offset, header.byteLength), 0, uniqueSpans)
        if (spanIndex < 0) malformedHermes("Unknown function range")
        val tablesEnd = if (spanIndex + 1 < uniqueSpans) (codeSpans[spanIndex + 1] ushr 32).toInt() else infoStart
        val instructionStarts = BitSet(codeBytes)
        var position = 0
        while (position < codeBytes) {
            reader.checkpoint()
            instructionStarts.set(position)
            val opcode = opcodeAt(codeOffset + position)
            if (opcode.bytes > codeBytes - position) malformedHermes("Truncated function instruction")
            position += opcode.bytes
        }
        writeLine("Function #$functionId ${readString(header.nameIndex).quoted()} at ${hex(header.offset)} ($codeBytes bytes)")
        var totalSwitchCases = 0L
        val values = LongArray(6)
        position = 0
        while (position < codeBytes) {
            reader.checkpoint()
            val opcode = opcodeAt(codeOffset + position)
            var operandOffset = codeOffset + position + 1
            val line = StringBuilder()
                .append(hex(position.toLong())).append("  ").append(opcode.name)
            for ((index, operand) in opcode.operands.withIndex()) {
                val value = when (operand.bytes) {
                    1 -> reader.byte(operandOffset).toLong()
                    2 -> reader.word(operandOffset).toLong()
                    4 -> reader.uint(operandOffset)
                    else -> reader.long(operandOffset)
                }
                values[index] = value
                operandOffset += operand.bytes
                line.append(if (index == 0) " " else ", ")
                when (operand) {
                    HermesOperand.REG8, HermesOperand.REG32 -> line.append('r').append(value)
                    HermesOperand.JUMP8, HermesOperand.JUMP32 -> {
                        val delta = if (operand == HermesOperand.JUMP8) value.toByte().toLong() else value.toInt().toLong()
                        line.append('@').append(hex(target(position, delta, instructionStarts).toLong()))
                    }
                    HermesOperand.STRING8, HermesOperand.STRING16, HermesOperand.STRING32 -> {
                        line.append("str#").append(value).append(' ').append(readString(value).quoted())
                    }
                    HermesOperand.FUNCTION16, HermesOperand.FUNCTION32 -> {
                        if (value >= functionCount) malformedHermes("Function operand outside the table")
                        line.append("fn#").append(value)
                    }
                    HermesOperand.BIGINT16, HermesOperand.BIGINT32 -> {
                        if (value >= format.bigIntCount) malformedHermes("BigInt operand outside the table")
                        line.append("bigint#").append(value)
                    }
                    HermesOperand.IMM32 -> line.append(value.toInt())
                    HermesOperand.DOUBLE -> line.append(Double.fromBits(value)).append(" (").append(hex(value)).append(')')
                    else -> line.append(hex(value))
                }
            }
            writeLine(line.toString())

            if (opcode.name == "StringSwitchImm" || opcode.name == "UIntSwitchImm" || opcode.name == "SwitchImm") {
                val stringSwitch = opcode.name == "StringSwitchImm"
                val first = if (stringSwitch) 0L else values[3]
                val count = if (stringSwitch) values[4] else values[4] - first + 1
                val delta = if (stringSwitch) values[2] else values[1]
                val stride = if (stringSwitch) 8 else 4
                val start = (codeOffset.toLong() + position + delta + 3) and -4L
                if (count <= 0 || start < codeOffset.toLong() + codeBytes || start + count * stride > tablesEnd ||
                    (stringSwitch && values[1] >= format.stringSwitchCount)
                ) malformedHermes("Switch table outside its function")
                totalSwitchCases += count
                if (totalSwitchCases > MAX_SWITCH_CASES) limitHermes("Switch cases exceed the decoder limit")
                repeat(count.toInt()) { index ->
                    reader.checkpoint()
                    val row = start.toInt() + index * stride
                    val label = if (stringSwitch) {
                        val id = reader.uint(row)
                        "str#$id ${readString(id).quoted()}"
                    } else (first + index).toString()
                    val destination = target(position, reader.int(row + stride - 4).toLong(), instructionStarts)
                    writeLine("    case $label -> @${hex(destination.toLong())}")
                }
            }
            position += opcode.bytes
        }
        readFunctionInfo(header, instructionStarts, writeLine)
    }

    private fun opcodeAt(offset: Int): HermesOpcode {
        val number = reader.byte(offset)
        return opcodes.getOrNull(number) ?: if (version == 96 && number in 192..205) {
            unsupportedHermes("Optional Hermes WebAssembly opcode")
        } else {
            malformedHermes("Unknown Hermes opcode")
        }
    }

    private fun readFunctionInfo(
        header: HermesFunctionHeader,
        instructionStarts: BitSet,
        writeLine: (String) -> Unit,
    ) {
        var position = header.extraStart
        if (header.hasExceptions) {
            if (position.toLong() + 4 > format.debugStart) malformedHermes("Truncated exception table")
            val count = reader.uint(position)
            position += 4
            if (position + count * 12 > format.debugStart) malformedHermes("Exception table outside the payload")
            if (count > MAX_EXCEPTION_HANDLERS) limitHermes("Exception handlers exceed the decoder limit")
            repeat(count.toInt()) {
                reader.checkpoint()
                val start = reader.uint(position)
                val end = reader.uint(position + 4)
                val handler = reader.uint(position + 8)
                if (start >= end || end > header.byteLength || !instructionStarts[start.toInt()] ||
                    (end < header.byteLength && !instructionStarts[end.toInt()])
                ) malformedHermes("Invalid exception range")
                val destination = target(0, handler, instructionStarts)
                writeLine("    catch ${hex(start)}..${hex(end)} -> @${hex(destination.toLong())}")
                position += 12
            }
        }
        if (header.hasDebug) {
            val count = if (version == 98) 1 else 3
            if (position.toLong() + count * 4 > format.debugStart) malformedHermes("Truncated function debug offsets")
            repeat(count) {
                val offset = reader.uint(position + it * 4)
                if (offset != 0xffff_ffffL && offset >= format.debugBytes) malformedHermes("Invalid function debug offset")
            }
        }
    }

    private fun target(instruction: Int, delta: Long, instructionStarts: BitSet): Int {
        val destination = instruction.toLong() + delta
        if (destination !in 0..Int.MAX_VALUE.toLong() || !instructionStarts[destination.toInt()]) {
            malformedHermes("Branch does not target a function instruction")
        }
        return destination.toInt()
    }

    private fun readString(index: Long): StringReference {
        if (index !in 0 until format.stringCount.toLong()) malformedHermes("String index outside the table")
        val entry = reader.uint(format.stringTable + index.toInt() * 4)
        val width = if (entry and 1L == 0L) 1 else 2
        var units = entry ushr 24
        var offset = (entry ushr 1) and 0x7f_ffffL
        if (units == 255L) {
            if (offset >= format.overflowCount) malformedHermes("Invalid overflow string index")
            val overflow = format.overflowTable + offset.toInt() * 8
            offset = reader.uint(overflow)
            units = reader.uint(overflow + 4)
        }
        if (offset + units * width > format.stringStorageBytes) malformedHermes("String outside the storage table")
        return StringReference(format.stringStorage + offset.toInt(), units.toInt(), width)
    }

    private inner class StringReference(private val offset: Int, private val units: Int, private val width: Int) {
        private fun at(index: Int): Char =
            (if (width == 1) reader.byte(offset + index) else reader.word(offset + index * 2)).toChar()

        fun quoted(): String = buildString {
            append('"')
            for (index in 0 until minOf(units, MAX_LITERAL_UNITS)) {
                val char = at(index)
                when (char) {
                    '\\', '"' -> append('\\').append(char)
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    in ' '..'~' -> append(char)
                    else -> appendEscaped(char)
                }
            }
            append('"')
            if (units > MAX_LITERAL_UNITS) append("…")
        }

        fun name(): String = buildString {
            var index = 0
            var bytes = 0
            while (index < units && bytes < MAX_NAME_BYTES) {
                val char = at(index++)
                val followedByLow = char.isHighSurrogate() && index < units && at(index).isLowSurrogate()
                val escape = !followedByLow && (
                    char.isISOControl() || char.isSurrogate() || char.category in NON_PRINTABLE_NAME_CATEGORIES
                )
                val charBytes = when {
                    escape -> 6
                    followedByLow -> 4
                    char.code < 0x80 -> 1
                    char.code < 0x800 -> 2
                    else -> 3
                }
                if (bytes + charBytes > MAX_NAME_BYTES) break
                when {
                    escape -> appendEscaped(char)
                    followedByLow -> append(char).append(at(index++))
                    else -> append(char)
                }
                bytes += charBytes
            }
        }
    }

    companion object {
        fun supports(version: Long): Boolean = version == 96L || version == 98L

        fun open(channel: FileChannel, checkpoint: () -> Unit = {}): HermesDecoder {
            val size = channel.size()
            if (size > HERMES_INPUT_BYTES) limitHermes("Bytecode exceeds the decoder limit")
            val reader = HermesReader(channel, size.toInt(), checkpoint)
            val format = HermesFormat.read(reader)
            val opcodes = hermesOpcodes(format.version) ?: unsupportedHermes("Unsupported Hermes bytecode version")
            return HermesDecoder(reader, format, opcodes)
        }
    }
}

private fun span(offset: Long, length: Long): Long = (offset shl 32) or length

private fun hex(value: Long): String = "0x" + value.toULong().toString(16)

private fun StringBuilder.appendEscaped(char: Char) {
    append("\\u")
    append(char.code.toString(16).padStart(4, '0'))
}

internal data class HermesOpcode(val name: String, val operands: List<HermesOperand>) {
    val bytes = 1 + operands.sumOf(HermesOperand::bytes)
}

internal enum class HermesOperand(val code: Char, val bytes: Int) {
    REG8('r', 1), REG32('R', 4), UINT8('b', 1), UINT16('w', 2), UINT32('i', 4), IMM32('m', 4),
    JUMP8('j', 1), JUMP32('J', 4), DOUBLE('d', 8), STRING8('s', 1), STRING16('S', 2), STRING32('t', 4),
    FUNCTION16('f', 2), FUNCTION32('F', 4), BIGINT16('g', 2), BIGINT32('G', 4),
    ;

    companion object {
        fun forCode(code: Char): HermesOperand = entries.first { it.code == code }
    }
}
