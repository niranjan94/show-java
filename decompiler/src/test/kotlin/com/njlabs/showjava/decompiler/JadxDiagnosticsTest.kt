package com.njlabs.showjava.decompiler

import org.junit.Assert.assertEquals
import org.junit.Test

class JadxDiagnosticsTest {
    @Test
    fun removesRuntimeStackFramesFromWarningsAndErrors() {
        val art = """
            class Example {
                /* JADX WARN: Type inference failed
                    java.lang.IllegalStateException: ART message
                    ${'\t'}at jadx.core.TypeInference.run(TypeInference.java:20)
                    ${'\t'}at dalvik.system.Runtime.call(Runtime.java:8)
                    */
                /*  JADX ERROR: Method not decompiled
                    java.lang.IllegalArgumentException: ART message
                    ${'\t'}at jadx.core.CodeGen.generate(CodeGen.java:88)
                    */
                int value() { return 4; }
            }
        """.trimIndent()
        val hotspot = art.replace("ART message", "HotSpot message")
            .replace("dalvik.system.Runtime.call(Runtime.java:8)", "java.lang.Thread.run(Thread.java:840)")
        val expected = """
            class Example {
                /* JADX WARN: Type inference failed */
                /*  JADX ERROR: Method not decompiled */
                int value() { return 4; }
            }
        """.trimIndent()

        assertEquals(expected, stableJadxDiagnostics(art))
        assertEquals(expected, stableJadxDiagnostics(hotspot))
    }

    @Test
    fun preservesOtherCommentsAndCommentMarkersInsideLiterals() {
        val input = "String dump = \"\"\"\n/* JADX WARN: only text\n\tat p.C.m(C.java:1)\n*/\n\"\"\";\n" +
            "// /* JADX ERROR: another literal marker\n" +
            "/* other comment\n\tat p.C.m(C.java:1)\n*/\n" +
            "/* JADX WARN: Missing source\n  source instructions retained\n*/\n" +
            "/* JADX ERROR: Method not decompiled */\n"

        assertEquals(input, stableJadxDiagnostics(input))
    }
}
