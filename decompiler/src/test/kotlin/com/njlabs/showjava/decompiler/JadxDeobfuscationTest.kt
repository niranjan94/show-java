package com.njlabs.showjava.decompiler

import com.googlecode.d2j.DexConstants.ACC_PUBLIC
import com.googlecode.d2j.DexConstants.ACC_STATIC
import com.googlecode.d2j.Field
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.writer.DexFileWriter
import com.googlecode.d2j.reader.Op
import com.googlecode.d2j.visitors.DexClassVisitor
import com.googlecode.d2j.visitors.DexCodeVisitor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JadxDeobfuscationTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun regeneratesPackageMemberAndCaseAliasesAcrossForcedReopens() {
        val request = request()
        val original = request.input.readBytes()
        val rawSources = export(request)
        assertTrue("fixture/a.java" in rawSources)
        assertTrue(rawSources.getValue("zzz/Caller.java").contains(".b("))

        val options = DeobfuscationOptions(enabled = true)
        val full = export(request, options)
        val reopened = export(request, options, forceReopen = true)

        assertEquals(full, reopened)
        assertFalse("fixture/a.java" in reopened)
        assertTrue(reopened.keys.any { it.startsWith("parent/p") && it.endsWith("/child/Target.java") })
        assertEquals(reopened.size, reopened.keys.map(String::lowercase).toSet().size)
        assertTrue(reopened.getValue("zzz/Caller.java").contains("C000"))
        assertFalse(reopened.getValue("zzz/Caller.java").contains(".b("))
        assertArrayEquals(original, request.input.readBytes())
    }

    @Test
    fun appliesNativeJobfWithoutAutomaticRenaming() {
        val request = request()
        val mapping = folder.newFile("names.jobf").apply {
            writeText(
                """
                p fixture = restored
                c fixture.a = Widget
                f fixture.a.f:I = count
                m fixture.a.b(Z)I = amount
                """.trimIndent(),
            )
        }
        val options = DeobfuscationOptions(mappingFile = mapping)
        val original = mapping.readBytes()
        val sources = export(request, options, forceReopen = true)

        val widget = sources.getValue("restored/Widget.java")
        assertTrue(widget.contains("int count;"))
        assertTrue(widget.contains("int amount(boolean"))
        assertTrue(widget.contains("String b(String"))
        assertTrue(sources.getValue("zzz/Caller.java").contains(".amount("))
        assertArrayEquals(original, mapping.readBytes())
    }

    @Test
    fun restoresRangedOverloadsAndResidualSignaturesWithoutApplyingInlinedAliases() {
        val request = request()
        val mapping = folder.newFile("mapping.txt").apply {
            writeText(
                """
                # {"id":"com.android.tools.r8.mapping","version":"2.2"}
                com.example.Widget -> fixture.a:
                    int count -> f
                    int com.example.Other.moved -> g
                    # {'id':'com.android.tools.r8.residualsignature',signature:'I'}
                    1:2:int trap(int):92:93 -> b
                    1:2:int amount(int):5 -> b
                    # {'id':'com.android.tools.r8.residualsignature',signature:'(Z)I'}
                    1:2:java.lang.String suffix(java.lang.String):8:9 -> b
                    3:4:int amount(int):6:7 -> b
                """.trimIndent(),
            )
        }
        val options = DeobfuscationOptions(enabled = true, mappingFile = mapping)
        val sources = export(request, options, forceReopen = true)

        assertEquals(export(request, options), sources)
        val widget = sources.getValue("com/example/Widget.java")
        assertTrue(widget.contains("int count;"))
        assertTrue(widget.contains("int amount(boolean"))
        assertTrue(widget.contains("String suffix(String"))
        assertFalse(widget.contains("trap("))
        assertTrue(sources.getValue("zzz/Caller.java").contains(".amount("))
    }

    @Test
    fun verifiesAliasesBeforeWritingFromAReopenedSession() {
        val request = request()
        val mapping = folder.newFile("changes.jobf").apply { writeText("c fixture.a = First") }
        val job = request.copy(
            deobfuscation = DeobfuscationOptions(mappingFile = mapping),
            onClassProgress = { processed, _ -> if (processed == 32) mapping.writeText("c fixture.a = Second") },
        )

        val error = assertThrows(IllegalStateException::class.java) { JadxAdapter(29) { true }.decompile(job) }

        assertEquals("JADX aliases changed between export sessions", error.message)
        assertEquals(32, request.sourceDirectory.walkTopDown().count { it.isFile })
    }

    @Test
    fun rejectsMalformedAndUnrelatedMappingsBeforeWritingSources() {
        val request = request()
        for ((name, content) in listOf(
            "bad.txt" to "com.example.Widget -> fixture.a:\n    malformed.member",
            "bad.jobf" to "c fixture.a = Widget\nc fixture.a = Conflicting",
            "unrelated.txt" to "com.example.Widget -> fixture.missing:",
        )) {
            val mapping = folder.newFile(name).apply { writeText(content) }
            assertThrows(InvalidDeobfuscationMappingException::class.java) {
                JadxAdapter(29).decompile(request.copy(deobfuscation = DeobfuscationOptions(mappingFile = mapping)))
            }
            assertTrue(request.sourceDirectory.listFiles()!!.isEmpty())
        }
    }

    private fun request(): DecompilerRequest {
        val dex = DexFileWriter()
        val widget = "Lfixture/a;"
        val target = "Lparent/a/child/Target;"
        val amount = Method(widget, "b", arrayOf("Z"), "I")
        dex.visit(ACC_PUBLIC, widget, "Ljava/lang/Object;", null).apply {
            visitField(ACC_PUBLIC, Field(widget, "f", "I"), null).visitEnd()
            method(amount, registers = 3) {
                visitConstStmt(Op.CONST_16, 0, 42)
                visitStmt1R(Op.RETURN, 0)
            }
            method(Method(widget, "b", arrayOf("Ljava/lang/String;"), "Ljava/lang/String;"), registers = 2) {
                visitStmt1R(Op.RETURN_OBJECT, 1)
            }
            visitEnd()
        }
        dex.visit(ACC_PUBLIC, "Lzzz/Caller;", "Ljava/lang/Object;", null).apply {
            method(Method("Lzzz/Caller;", "read", arrayOf(widget, target), "I"), registers = 4, static = true) {
                visitConstStmt(Op.CONST_4, 0, 1)
                visitMethodStmt(Op.INVOKE_VIRTUAL, intArrayOf(2, 0), amount)
                visitStmt1R(Op.MOVE_RESULT, 1)
                visitStmt1R(Op.RETURN, 1)
            }
            visitEnd()
        }
        for (type in listOf(
            "Lfixture/CaseSample;",
            "Lfixture/caseSample;",
            "Lfixture/Bad-Name;",
            target,
            "Lparent/A/Child/target;",
        ) + (1..34).map { "Lfixture/Filler$it;" }) {
            dex.visit(ACC_PUBLIC, type, "Ljava/lang/Object;", null).visitEnd()
        }
        dex.visitEnd()
        val input = folder.newFile("fixture.dex").apply { writeBytes(dex.toByteArray()) }
        return DecompilerRequest(input, InputFormat.DEX, folder.newFolder(), folder.newFolder())
    }

    private fun export(
        request: DecompilerRequest,
        options: DeobfuscationOptions = DeobfuscationOptions(),
        forceReopen: Boolean = false,
    ): Map<String, String> {
        var sampled = 0
        val sources = folder.newFolder()
        val adapter = JadxAdapter(29) { sampled++; forceReopen }
        val written = adapter.decompile(request.copy(sourceDirectory = sources, deobfuscation = options))
        if (forceReopen) assertTrue(sampled >= 2)
        val files = sources.walkTopDown().filter { it.isFile }.associate { it.relativeTo(sources).invariantSeparatorsPath to it.readText() }
        assertEquals(written, files.size)
        return files
    }

    private fun DexClassVisitor.method(
        method: Method,
        registers: Int,
        static: Boolean = false,
        statements: DexCodeVisitor.() -> Unit,
    ) {
        val visitor = visitMethod(ACC_PUBLIC or (if (static) ACC_STATIC else 0), method)
        visitor.visitCode().apply {
            visitRegister(registers)
            statements()
            visitEnd()
        }
        visitor.visitEnd()
    }
}
