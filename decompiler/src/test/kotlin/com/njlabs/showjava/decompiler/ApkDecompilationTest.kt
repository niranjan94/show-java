package com.njlabs.showjava.decompiler

import com.googlecode.d2j.DexConstants.ACC_PUBLIC
import com.googlecode.d2j.DexConstants.ACC_STATIC
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.writer.DexFileWriter
import com.googlecode.d2j.reader.Op
import com.googlecode.d2j.visitors.DexCodeVisitor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ApkDecompilationTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun decompilesMultidexBaseAndSplitApksTogether() {
        val base = apk(
            "base.apk",
            "classes.dex" to dex("Base", 42),
            "classes2.dex" to dex("Secondary", 43),
        )
        val feature = apk(
            "feature.apk",
            "assets/feature.bin" to dex("Feature", 44),
            "classes.dex" to dex("Base", 45),
        )
        val resources = apk("resources.apk", "res/values.bin" to byteArrayOf(1, 2, 3))
        val expected = mapOf("Base" to 42, "Secondary" to 43, "Feature" to 44)

        for (engine in listOf(CfrEngine, VineflowerEngine)) {
            val sources = folder.newFolder()
            val work = folder.newFolder()
            val request = DecompilerRequest(base, InputFormat.APK, sources, work, listOf(feature, resources))

            assertEquals(expected.size, engine.decompile(request))
            for ((name, value) in expected) {
                assertTrue(sources.resolve("fixture/$name.java").readText().contains("return $value;"))
            }
            assertTrue(work.listFiles()!!.isEmpty())
        }
    }

    @Test
    fun rejectsAnApkWithoutClassesAndCleansUpItsArchive() {
        val base = apk("resources.apk", "res/values.bin" to byteArrayOf(1, 2, 3))
        val sources = folder.newFolder()
        val work = folder.newFolder()
        val request = DecompilerRequest(base, InputFormat.APK, sources, work)

        assertThrows(IOException::class.java) { CfrEngine.decompile(request) }
        assertTrue(sources.listFiles()!!.isEmpty())
        assertTrue(work.listFiles()!!.isEmpty())
    }

    @Test
    fun preservesDistinctDexClassNames() {
        val base = apk(
            "base.apk",
            "classes.dex" to dex("Name-WithDash", 42),
            "classes2.dex" to dex("Name_WithDash", 43),
        )
        val request = DecompilerRequest(base, InputFormat.APK, folder.newFolder(), folder.newFolder())

        request.withClassJar { jar ->
            ZipFile(jar).use { zip ->
                assertEquals(
                    setOf("fixture/Name-WithDash.class", "fixture/Name_WithDash.class"),
                    zip.entries().asSequence().map { it.name }.toSet(),
                )
            }
        }
    }

    @Test
    fun includesTheDecoderForLargeArrayConstants() {
        assertNotNull(javaClass.getResource(DEX2JAR_DECODER_RESOURCE))
        val data = ByteArray(600) { it.toByte() }
        val bytes = dex("LargeArray", "[B") {
            visitConstStmt(Op.CONST_16, 0, data.size)
            visitTypeStmt(Op.NEW_ARRAY, 0, 0, "[B")
            visitFillArrayDataStmt(Op.FILL_ARRAY_DATA, 0, data)
            visitStmt1R(Op.RETURN_OBJECT, 0)
        }
        val base = apk("base.apk", "classes.dex" to bytes)
        val request = DecompilerRequest(base, InputFormat.APK, folder.newFolder(), folder.newFolder())

        request.withClassJar { jar ->
            URLClassLoader(arrayOf(jar.toURI().toURL())).use { loader ->
                val translated = loader.loadClass("fixture.LargeArray")
                assertTrue(translated.declaredMethods.any { it.name.endsWith("\$decode_B") })
                assertArrayEquals(data, translated.getMethod("value").invoke(null) as ByteArray)
            }
        }
    }

    private fun apk(name: String, vararg entries: Pair<String, ByteArray>): File =
        folder.newFile(name).also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((path, bytes) in entries) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }

    private fun dex(name: String, value: Int): ByteArray = dex(name, "I") {
        visitConstStmt(Op.CONST_16, 0, value)
        visitStmt1R(Op.RETURN, 0)
    }

    private fun dex(name: String, returnType: String, writeCode: DexCodeVisitor.() -> Unit): ByteArray {
        val writer = DexFileWriter()
        val type = "Lfixture/$name;"
        val clazz = writer.visit(ACC_PUBLIC, type, "Ljava/lang/Object;", null)
        val method = clazz.visitMethod(ACC_PUBLIC or ACC_STATIC, Method(type, "value", emptyArray(), returnType))
        val code = method.visitCode()
        code.visitRegister(1)
        code.writeCode()
        code.visitEnd()
        method.visitEnd()
        clazz.visitEnd()
        writer.visitEnd()
        return writer.toByteArray()
    }
}
