package com.njlabs.showjava.hybrid.hermes

import java.nio.channels.FileChannel
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.READ
import java.util.Base64

fun main(args: Array<String>) {
    FileChannel.open(Paths.get(args.single()), READ).use { channel ->
        val decoder = HermesDecoder.open(channel)
        val opcodes = checkNotNull(hermesOpcodes(decoder.version))
        System.out.bufferedWriter(Charsets.UTF_8).use { output ->
            fun line(value: String) {
                output.append(value).append('\n')
            }

            line("HBC-${decoder.version}")
            opcodes.forEachIndexed { index, opcode ->
                val signature = opcode.operands.joinToString("") { it.code.toString() }
                line("$index\t${opcode.bytes}\t${opcode.name}\t$signature")
            }
            val encode = Base64.getEncoder()
            for (start in 0 until decoder.functionCount step HERMES_FUNCTION_PAGE) {
                for (function in decoder.functions(start, HERMES_FUNCTION_PAGE)) {
                    val name = encode.encodeToString(function.name.toByteArray(Charsets.UTF_8))
                    line("${function.id}\t${function.offset}\t${function.byteLength}\t$name")
                    decoder.disassemble(function.id, ::line)
                }
            }
        }
    }
}
