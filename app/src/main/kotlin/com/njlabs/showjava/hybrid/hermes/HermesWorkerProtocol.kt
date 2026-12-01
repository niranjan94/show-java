package com.njlabs.showjava.hybrid.hermes

import com.njlabs.showjava.hybrid.HYBRID_HERMES_PAGE_SIZE
import com.njlabs.showjava.hybrid.HybridHermesException
import com.njlabs.showjava.hybrid.HybridHermesFailure
import com.njlabs.showjava.hybrid.HybridHermesFunction
import com.njlabs.showjava.hybrid.HybridHermesPage
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream

internal object HermesWorkerProtocol {
    const val INPUT = "input"
    const val OUTPUT = "output"
    const val VERSION = "version"
    const val FUNCTION_PAGE = 1
    const val DISASSEMBLE = 2
    const val MAX_OUTPUT_BYTES = 512 * 1024
    const val MAX_NAME_BYTES = 512
    private const val MAX_CHUNKS = 65_536

    enum class Status(val failure: HybridHermesFailure? = null) {
        SUCCESS,
        UNSUPPORTED(HybridHermesFailure.UNSUPPORTED_FORM),
        MALFORMED(HybridHermesFailure.MALFORMED),
        LIMIT(HybridHermesFailure.LIMIT),
        INTERRUPTED(HybridHermesFailure.INTERRUPTED),
    }

    fun readReply(input: DataInputStream): ByteArray {
        val output = ByteArrayOutputStream()
        var chunks = 0
        while (true) {
            val length = input.readInt()
            if (length == 0) {
                val status = Status.entries.getOrNull(input.readInt()) ?: brokenReply()
                status.failure?.let { throw HybridHermesException(it) }
                return output.toByteArray()
            }
            if (length < 0) brokenReply()
            if (++chunks > MAX_CHUNKS || length > MAX_OUTPUT_BYTES - output.size()) {
                throw HybridHermesException(HybridHermesFailure.LIMIT)
            }
            val buffer = ByteArray(length)
            input.readFully(buffer)
            output.write(buffer)
        }
    }

    fun readPage(bytes: ByteArray, start: Int, inputBytes: Long): HybridHermesPage {
        val input = DataInputStream(bytes.inputStream())
        val total = input.readInt()
        val count = input.readInt()
        if (total < 1 || start !in 0 until total ||
            count != minOf(HYBRID_HERMES_PAGE_SIZE, total - start)
        ) brokenReply()
        val functions = List(count) { index ->
            val id = input.readInt()
            val offset = input.readInt().toLong()
            val size = input.readInt()
            val nameSize = input.readInt()
            if (id != start + index || offset !in 0..inputBytes || size < 0 || size > inputBytes - offset ||
                nameSize !in 0..MAX_NAME_BYTES
            ) brokenReply()
            val name = ByteArray(nameSize).also(input::readFully).toString(Charsets.UTF_8)
            HybridHermesFunction(id, name, offset, size)
        }
        if (input.read() != -1) brokenReply()
        val next = (start + count).takeIf { it < total }
        return HybridHermesPage(functions, total, next)
    }

    fun writePage(total: Int, functions: List<HermesFunction>, write: (ByteArray) -> Unit) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(total)
            output.writeInt(functions.size)
            for (function in functions) {
                val name = function.name.toByteArray(Charsets.UTF_8)
                if (name.size > MAX_NAME_BYTES) throw HybridHermesException(HybridHermesFailure.LIMIT)
                output.writeInt(function.id)
                output.writeInt(function.offset)
                output.writeInt(function.byteLength)
                output.writeInt(name.size)
                output.write(name)
            }
        }
        write(bytes.toByteArray())
    }

    private fun brokenReply(): Nothing = throw IOException("Invalid Hermes worker reply")

    class Reply(output: OutputStream) {
        private val writer = DataOutputStream(output)
        private var bytes = 0
        private var chunks = 0

        fun write(data: ByteArray) {
            if (data.isEmpty()) return
            if (++chunks > MAX_CHUNKS || data.size > MAX_OUTPUT_BYTES - bytes) {
                throw HybridHermesException(HybridHermesFailure.LIMIT)
            }
            bytes += data.size
            writer.writeInt(data.size)
            writer.write(data)
        }

        fun finish(status: Status) {
            writer.writeInt(0)
            writer.writeInt(status.ordinal)
            writer.flush()
        }
    }
}
