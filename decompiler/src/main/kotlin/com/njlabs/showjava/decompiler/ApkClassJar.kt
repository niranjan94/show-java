package com.njlabs.showjava.decompiler

import com.googlecode.d2j.dex.BaseDexExceptionHandler
import com.googlecode.d2j.dex.ExDex2Asm
import com.googlecode.d2j.node.DexFileNode
import com.googlecode.d2j.reader.DexFileReader
import jadx.plugins.input.dex.sections.DexConsts
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal const val DEX2JAR_DECODER_RESOURCE = "/com/njlabs/showjava/decompiler/dex2jar-hex.bin"

internal fun <T> DecompilerRequest.withClassJar(decompile: (File) -> T): T {
    if (format == InputFormat.JAR) return decompile(input)

    val jar = File.createTempFile("apk-classes-", ".jar", workDirectory)
    try {
        val classes = HashSet<String>()
        ZipOutputStream(jar.outputStream().buffered()).use { output ->
            for (apk in listOf(input) + splitApks) {
                ZipFile(apk).use { zip ->
                    for (entry in zip.entries()) {
                        if (entry.isDirectory) continue
                        DataInputStream(zip.getInputStream(entry).buffered(DexConsts.DEX_FILE_MAGIC.size)).use { dex ->
                            if (dex.hasDexMagic()) writeClasses(dex, output, classes)
                        }
                    }
                }
            }
        }
        if (classes.isEmpty()) throw IOException("APK contains no DEX classes")
        return decompile(jar)
    } finally {
        jar.delete()
    }
}

private fun DataInputStream.hasDexMagic(): Boolean {
    val magic = ByteArray(DexConsts.DEX_FILE_MAGIC.size)
    mark(magic.size)
    try {
        readFully(magic)
    } catch (_: EOFException) {
        return false
    }
    reset()
    return magic.contentEquals(DexConsts.DEX_FILE_MAGIC)
}

private fun writeClasses(dex: DataInputStream, output: ZipOutputStream, classes: MutableSet<String>) {
    val nodes = DexFileNode()
    DexFileReader(dex.readBytes()).accept(nodes)
    val converter = object : ExDex2Asm(BaseDexExceptionHandler()) {
        override fun getHexClassAsStream(): InputStream =
            javaClass.getResourceAsStream(DEX2JAR_DECODER_RESOURCE)
                ?: super.getHexClassAsStream()
                ?: throw IOException("Dex2jar array decoder is missing")
    }
    converter.convertDex(nodes) { name ->
        if (name.split('/').any { part ->
                part.isEmpty() || part == "." || part == ".." || part.any { it in "\\:" || it.isISOControl() }
            }) {
            throw IOException("Invalid DEX class name")
        }
        // Keep the first definition if APK parts contain the same class.
        if (!classes.add(name)) return@convertDex null
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitEnd() {
                super.visitEnd()
                output.putNextEntry(ZipEntry("$name.class"))
                output.write(writer.toByteArray())
                output.closeEntry()
            }
        }
    }
}
