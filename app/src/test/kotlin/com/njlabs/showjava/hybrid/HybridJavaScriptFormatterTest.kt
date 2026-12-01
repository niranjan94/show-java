package com.njlabs.showjava.hybrid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class HybridJavaScriptFormatterTest {
    @Test
    fun splitsMinifiedStatementsAndIndentsBlocksWithoutSplittingForHeaders() {
        val js = "(function(){for(let i=0;i<2;i++){print(i);}return {a:1,b:2};})();"
        val expected = """
            (function(){
              for(let i=0;i<2;i++){
                print(i);
              }return {
                a:1,
                b:2
              };
            })();
        """.trimIndent()
        assertEquals(expected, HybridJavaScriptFormatter.format(js))
    }

    @Test
    fun keepsRegexStringsCommentsAndNestedTemplatesWhole() {
        val template = "`raw ; { ${'$'}{fn(`nested ${'$'}{x}`)} }`"
        val js = "const a=';{}';const b=/[{};\\/]/g;const c=9/3;const d=$template;/*{;}*/if(c)/x{2}/.test(a);"
        val formatted = checkNotNull(HybridJavaScriptFormatter.format(js))
        assertTrue("';{}'" in formatted)
        assertTrue("/[{};\\/]/g" in formatted)
        assertTrue("9/3" in formatted)
        assertTrue(template in formatted)
        assertTrue("/*{;}*/" in formatted)
        assertTrue("if(c)/x{2}/.test(a)" in formatted)
    }

    @Test
    fun preservesNewlinesThatParticipateInAutomaticSemicolonInsertion() {
        val formatted = checkNotNull(HybridJavaScriptFormatter.format("function f(){return\n{value:1};}\nconst x=f();"))
        assertTrue("return\n{" in formatted)
        assertTrue("}\nconst x=f();" in formatted)
    }

    @Test
    fun declinesAnIncompleteOrAmbiguousInputAndChecksBudgets() {
        assertNull(HybridJavaScriptFormatter.format("const literal = 'unterminated"))
        assertNull(HybridJavaScriptFormatter.format("if(true){log(1);"))
        assertNull(HybridJavaScriptFormatter.format("if(true){log(1);}/x/.test('x');"))
        assertNull(HybridJavaScriptFormatter.format("const markup=<div/>;"))
        assertNull(HybridJavaScriptFormatter.format("(".repeat(65) + "1" + ")".repeat(65)))
        assertNull(HybridJavaScriptFormatter.format("x".repeat(HYBRID_FORMAT_INPUT_BYTES + 1)))
        assertNull(HybridJavaScriptFormatter.format("é".repeat(HYBRID_FORMAT_INPUT_BYTES / 2 + 1)))
        val expanding = "{".repeat(64) + "a;".repeat(40_000) + "}".repeat(64)
        assertNull(HybridJavaScriptFormatter.format(expanding))
    }

    @Test
    fun cancelsInsideLargeLiterals() {
        var checks = 0
        val js = "const value='" + "x".repeat(12_000) + "';"
        assertThrows(CancellationException::class.java) {
            HybridJavaScriptFormatter.format(js) { if (++checks == 6) throw CancellationException() }
        }
    }
}
