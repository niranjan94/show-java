package com.njlabs.showjava.decompiler

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider

class JvmDeobfuscationTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun cfrRenamesFieldsAndIllegalMembersWithMatchingReferences() {
        val input = jar("Caller" to caller(), "a" to shortNames())
        val original = input.readBytes()
        val raw = decompile(CfrEngine, input)
        val renamed = decompile(CfrEngine, input, enabled = true)

        assertTrue(raw.getValue("fixture/a.java").contains("public static int a;"))
        assertTrue(raw.getValue("fixture/a.java").contains("int bad-name()"))
        val declaration = renamed.getValue("fixture/a.java")
        val caller = renamed.getValue("fixture/Caller.java")
        assertTrue(declaration.contains("int var_int_a;"))
        assertTrue(declaration.contains("int var_int_shared;"))
        assertTrue(declaration.contains("long var_long_shared;"))
        assertTrue(declaration.contains("int a(int "))
        val method = Regex("public static int (cfr_renamed_\\d+)\\(\\)").find(declaration)!!.groupValues[1]
        assertTrue(caller.contains("a.$method()"))
        assertTrue(caller.contains("a.var_int_a"))
        assertTrue(caller.contains("a.var_long_shared"))
        assertArrayEquals(original, input.readBytes())
    }

    @Test
    fun cfrUsesJobAliasesInFilesAndKeepsExistingClassNames() {
        val input = jar(
            "Caller" to caller(classNames = listOf("Not-Legal", "class")),
            "a" to shortNames(),
            "Not-Legal" to simpleClass("Not-Legal", 70),
            "class" to simpleClass("class", 71),
            "_class" to simpleClass("_class", 72),
            "CfrRenamed0" to simpleClass("CfrRenamed0", 73),
            "package-info" to clazz("package-info", ACC_INTERFACE or ACC_ABSTRACT or ACC_SYNTHETIC) {},
        )
        val renamed = decompile(CfrEngine, input, enabled = true)
        val caller = renamed.getValue("fixture/Caller.java")

        assertTrue(renamed.getValue("fixture/CfrRenamed0.java").contains("return 73;"))
        assertTrue(renamed.getValue("fixture/_class.java").contains("return 72;"))
        assertTrue(renamed.getValue("fixture/package-info.java").contains("package fixture;"))
        for (value in listOf(70, 71)) {
            val (path, source) = renamed.entries.single { it.value.contains("return $value;") }
            val alias = path.substringAfterLast('/').removeSuffix(".java")
            assertTrue(alias.matches(Regex("CfrRenamed[1-9]\\d*")))
            assertTrue(source.contains("public class $alias"))
            assertTrue(caller.contains("$alias.value()"))
        }
        assertFalse(renamed.containsKey("fixture/Not-Legal.java"))
        assertFalse(renamed.containsKey("fixture/class.java"))
        assertEquals(renamed, decompile(CfrEngine, input, enabled = true))
    }

    @Test
    fun cfrKeepsEnumReferencesConsistentWhenCallerPrecedesEnum() {
        val directory = folder.newFolder()
        val source = directory.resolve("Flag.java").apply {
            writeText(
                """
                package fixture;
                enum Flag { FIRST, SECOND }
                class AccessFlag { static Flag first() { return Flag.FIRST; } }
                """.trimIndent(),
            )
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "8", "-d", directory.path, source.path))
        val input = jar(
            "AccessFlag" to obfuscateEnumField(directory.resolve("fixture/AccessFlag.class")),
            "Flag" to obfuscateEnumField(directory.resolve("fixture/Flag.class")),
        )
        val renamed = decompile(CfrEngine, input, enabled = true)

        assertTrue(renamed.getValue("fixture/Flag.java").contains("obfuscated,"))
        assertTrue(renamed.getValue("fixture/AccessFlag.java").contains("return Flag.obfuscated;"))
    }

    @Test
    fun vineflowerRenamesShortClassesAndOverloadsWithMatchingOutputPaths() {
        val raw = decompile(VineflowerEngine, jar("Caller" to caller(), "a" to shortNames()))
        val input = jar("Caller" to caller(listOf("A")), "a" to shortNames(), "A" to simpleClass("A", 80))
        val original = input.readBytes()
        val renamed = decompile(VineflowerEngine, input, enabled = true)

        assertTrue(raw.getValue("fixture/a.java").contains("public static int a;"))
        assertFalse(renamed.containsKey("fixture/a.java"))
        assertFalse(renamed.containsKey("fixture/A.java"))
        assertEquals(renamed.size, renamed.keys.map { it.lowercase(Locale.ROOT) }.toSet().size)
        val (path, source) = renamed.entries.single { it.value.contains("return 40;") }
        val alias = path.substringAfterLast('/').removeSuffix(".java")
        assertTrue(alias.matches(Regex("class_\\d+")))
        assertTrue(source.contains("public class $alias"))
        assertEquals(3, Regex("public static int method_\\d+\\(").findAll(source).count())
        val method = Regex("public static int (method_\\d+)\\(int ").find(source)!!.groupValues[1]
        val field = Regex("public static int (field_\\d+);").find(source)!!.groupValues[1]
        assertTrue(renamed.getValue("fixture/Caller.java").contains("$alias.$method($alias.$field)"))
        assertArrayEquals(original, input.readBytes())
    }

    private fun decompile(engine: DecompilerEngine, input: File, enabled: Boolean = false): Map<String, String> {
        val sources = folder.newFolder()
        val work = folder.newFolder()
        val request = DecompilerRequest(input, InputFormat.JAR, sources, work, deobfuscation = DeobfuscationOptions(enabled))
        val count = engine.decompile(request)
        val output = sources.walkTopDown().filter(File::isFile).associate { file ->
            file.relativeTo(sources).invariantSeparatorsPath to file.readText()
        }
        assertEquals(count, output.size)
        assertTrue(work.listFiles()!!.isEmpty())
        return output
    }

    private fun jar(vararg classes: Pair<String, ByteArray>): File = folder.newFile().also { archive ->
        ZipOutputStream(archive.outputStream()).use { zip ->
            for ((name, bytes) in classes) {
                zip.putNextEntry(ZipEntry("fixture/$name.class"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun shortNames(): ByteArray = clazz("a") {
        visitField(ACC_PUBLIC or ACC_STATIC, "a", "I", null, null).visitEnd()
        visitField(ACC_PUBLIC or ACC_STATIC, "shared", "I", null, null).visitEnd()
        visitField(ACC_PUBLIC or ACC_STATIC, "shared", "J", null, null).visitEnd()
        integerMethod("a", "()I", 40)
        integerMethod("a", "(I)I", 41)
        integerMethod("bad-name", "()I", 42)
    }

    private fun simpleClass(name: String, value: Int): ByteArray = clazz(name) {
        integerMethod("value", "()I", value)
    }

    private fun caller(classNames: List<String> = emptyList()): ByteArray = clazz("Caller") {
        val method = visitMethod(ACC_PUBLIC or ACC_STATIC, "value", "()J", null, null)
        method.visitCode()
        method.visitFieldInsn(GETSTATIC, "fixture/a", "a", "I")
        method.visitMethodInsn(INVOKESTATIC, "fixture/a", "a", "(I)I", false)
        method.visitMethodInsn(INVOKESTATIC, "fixture/a", "bad-name", "()I", false)
        method.visitInsn(IADD)
        method.visitInsn(I2L)
        method.visitFieldInsn(GETSTATIC, "fixture/a", "shared", "J")
        method.visitInsn(LADD)
        for (name in classNames) {
            method.visitMethodInsn(INVOKESTATIC, "fixture/$name", "value", "()I", false)
            method.visitInsn(I2L)
            method.visitInsn(LADD)
        }
        method.visitInsn(LRETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
    }

    private fun clazz(name: String, access: Int = ACC_PUBLIC, members: ClassWriter.() -> Unit): ByteArray = ClassWriter(ClassWriter.COMPUTE_MAXS).run {
        visit(V1_8, access, "fixture/$name", null, "java/lang/Object", null)
        members()
        visitEnd()
        toByteArray()
    }

    private fun ClassWriter.integerMethod(name: String, descriptor: String, value: Int) {
        val method = visitMethod(ACC_PUBLIC or ACC_STATIC, name, descriptor, null, null)
        method.visitCode()
        method.visitIntInsn(BIPUSH, value)
        method.visitInsn(IRETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
    }

    private fun obfuscateEnumField(file: File): ByteArray {
        val writer = ClassWriter(0)
        val visitor = object : ClassVisitor(ASM9, writer) {
            override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?) =
                super.visitField(access, renameEnumField(name), descriptor, signature, value)

            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?) =
                object : MethodVisitor(ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                        super.visitFieldInsn(opcode, owner, if (owner == "fixture/Flag") renameEnumField(name) else name, descriptor)
                    }
                }
        }
        ClassReader(file.readBytes()).accept(visitor, 0)
        return writer.toByteArray()
    }

    private fun renameEnumField(name: String): String = if (name == "FIRST") "obfuscated" else name
}
