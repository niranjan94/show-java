package com.njlabs.showjava.hybrid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CancellationException

class HybridSourceMapsTest {
    @Test
    fun preservesEmbeddedSourceIdentityAndAvailability() {
        val parsed = parse(
            """
            {
              "version": 3,
              "file": "bundle.js",
              "sourceRoot": "https://example.invalid/src/",
              "sources": ["../../shared/App.tsx", "../../shared/App.tsx", "webpack:///index.ts", "missing.ts", null],
              "sourcesContent": ["export const App = () => <main />;", null, ""],
              "mappings": "AAAA;AACA"
            }
            """.trimIndent(),
        )

        assertEquals("bundle.js", parsed.generatedFile)
        assertEquals((0..4).toList(), parsed.sources.map { it.ordinal })
        assertEquals(
            listOf("../../shared/App.tsx", "../../shared/App.tsx", "webpack:///index.ts", "missing.ts", null),
            parsed.sources.map { it.name },
        )
        assertEquals(
            listOf("export const App = () => <main />;", null, "", null, null),
            parsed.sources.map { it.text },
        )
        assertEquals(setOf("https://example.invalid/src/"), parsed.sources.map { it.sourceRoot }.toSet())
        assertEquals(listOf(emptyList<Int>()), parsed.sources.map { it.sectionOrdinals }.distinct())
        assertNull(parse("""{"version":3,"sources":["original.ts"],"mappings":""}""").sources.single().text)
    }

    @Test
    fun resolvesOnlyRelativePackagedMapReferences() {
        val bundle = "assets/public/scripts/bundle.js"
        assertEquals("assets/public/scripts/maps/bundle.map", HybridSourceMaps.packagedPath(bundle, "./maps/bundle.map"))
        assertEquals("assets/public/maps/a b.map", HybridSourceMaps.packagedPath(bundle, "../maps/a%20b.map"))
        assertEquals("bundle.map", HybridSourceMaps.packagedPath(bundle, "../../../bundle.map"))
        assertNull(HybridSourceMaps.packagedPath("assets/bundle.js", "."))
        for (reference in listOf(
            "../../../../outside.map", "/absolute.map", "//cdn.example.invalid/a.map",
            "https://example.invalid/a.map", "file:./a.map", "data:application/json,{}",
            "m%2Fap.map", "..\\outside.map", "m%5Cap.map", "%2e%2E/a.map", "a.map?query", "a.map#part",
            "a%00.map", "a%FF.map", "a//b.map",
        )) {
            assertNull(reference, HybridSourceMaps.packagedPath(bundle, reference))
        }
    }

    @Test
    fun extractsAnnotationsAndDecodesBoundedInlineMaps() {
        val bytes = """{"version":3,"sources":["original+.ts"],"mappings":""}""".encodeToByteArray()
        val base64 = Base64.getEncoder().encodeToString(bytes)
        val script = "console.log(1);\r\n//# sourceMappingURL=data:application/json;charset=UTF-8;base64,$base64\r\n// License\r\n"
        val reference = checkNotNull(HybridSourceMaps.reference(script))
        assertArrayEquals(bytes, HybridSourceMaps.inlineBytes(reference))
        val percentEncoded = "data:application/json,%7B%22version%22%3A3%2C%22sources%22%3A%5B%22original+.ts%22%5D%2C%22mappings%22%3A%22%22%7D"
        assertArrayEquals(bytes, HybridSourceMaps.inlineBytes(percentEncoded))
        assertEquals("bundle.css.map", HybridSourceMaps.reference("body{}/*# sourceMappingURL=bundle.css.map */"))
        assertEquals("bundle.map", HybridSourceMaps.reference("body();\u2028 //@ sourceMappingURL=bundle.map"))
        assertNull(HybridSourceMaps.reference("const comment = '// # sourceMappingURL=evil.map';"))
        assertNull(HybridSourceMaps.reference("//# sourceMappingURL=early.map\nnewStatement();"))
        assertNull(HybridSourceMaps.reference("/*/"))
        assertNull(HybridSourceMaps.inlineBytes("https://example.invalid/a.map"))
        assertNull(HybridSourceMaps.inlineBytes("data:text/html;base64,$base64"))
        assertFailure(HybridMapFailure.MALFORMED) { HybridSourceMaps.inlineBytes("data:application/json,%xz") }
        assertFailure(HybridMapFailure.MALFORMED) { HybridSourceMaps.inlineBytes("data:application/json;base64,!!!") }
        assertFailure(HybridMapFailure.LIMIT) {
            HybridSourceMaps.inlineBytes("data:application/json," + "a".repeat(HYBRID_MAP_TAIL_BYTES))
        }
    }

    @Test
    fun readsBoundedIndexedSectionsAndRejectsOverlapOrExternalSections() {
        val left = """{"version":3,"sources":["same.ts"],"sourcesContent":["left"],"mappings":"AAAA;AACA"}"""
        val right = """{"version":3,"sources":["same.ts"],"sourcesContent":["right"],"mappings":"AAAA"}"""
        val parsed = parse(indexed(section(0, 0, left), section(1, 1, indexed(section(0, 0, right)))))
        assertEquals(listOf("left", "right"), parsed.sources.map { it.text })
        assertEquals(listOf(listOf(0), listOf(1, 0)), parsed.sources.map { it.sectionOrdinals })
        assertFailure(HybridMapFailure.MALFORMED) {
            parse(indexed(section(0, 0, left), section(1, 0, right)))
        }
        assertFailure(HybridMapFailure.MALFORMED) {
            parse(indexed(section(2, 0, left), section(1, 0, right)))
        }
        assertFailure(HybridMapFailure.UNSUPPORTED) {
            parse(indexed("""{"offset":{"line":0,"column":0},"url":"https://example.invalid/section.map"}"""))
        }
        assertFailure(HybridMapFailure.LIMIT) {
            parse((0..4).fold(right) { nested, _ -> indexed(section(0, 0, nested)) })
        }
        assertFailure(HybridMapFailure.LIMIT) {
            parse(indexed(*Array(257) { section(it, 0, right) }))
        }
    }

    @Test
    fun distinguishesMalformedUnsupportedAndOverBudgetMaps() {
        for (malformed in listOf(
            """{"version":3,"sources":[42],"mappings":""}""",
            """{"version":"3","sources":[],"mappings":""}""",
            """{"version":3,"sources":[],"mappings":[]}""",
            """{"version":3,"sources":[],"mappings":"AAA"}""",
            """{"version":3,"sources":[],"mappings":"A,"}""",
            """{"version":3,"sources":[],"mappings":"AAAA;,"}""",
            """{"version":3,"sources":[],"mappings":"gggggggA"}""",
            """{"version":3,"sources":[],"mappings":"","unused":bare}""",
            """{"version":3,"sources":[],"mappings":"","unused":"unterminated}""",
        )) {
            assertFailure(HybridMapFailure.MALFORMED) { parse(malformed) }
        }
        assertFailure(HybridMapFailure.MALFORMED) { HybridSourceMaps.parse(byteArrayOf(0xff.toByte())) }
        assertFailure(HybridMapFailure.UNSUPPORTED) {
            parse("""{"version":4,"sources":[],"mappings":""}""")
        }
        assertFailure(HybridMapFailure.LIMIT) { HybridSourceMaps.parse(ByteArray(HYBRID_MAP_BYTES + 1)) }
        assertFailure(HybridMapFailure.LIMIT) {
            val ignored = "[".repeat(32) + "0" + "]".repeat(32)
            parse("""{"version":3,"sources":[],"mappings":"","unused":$ignored}""")
        }
        assertFailure(HybridMapFailure.LIMIT) {
            val sources = List(10_001) { "null" }.joinToString(",")
            parse("""{"version":3,"sources":[$sources],"mappings":""}""")
        }
    }

    @Test
    fun checksForCancellationInsideLongSourceMapTokens() {
        val embedded = "x".repeat(50_000)
        val bytes = """{"version":3,"sources":["a.ts"],"sourcesContent":["$embedded"],"mappings":""}""".encodeToByteArray()
        var checks = 0
        assertThrows(CancellationException::class.java) {
            HybridSourceMaps.parse(bytes) { if (++checks == 5) throw CancellationException() }
        }
    }

    private fun indexed(vararg sections: String): String =
        """{"version":3,"sections":[${sections.joinToString(",")}]}"""

    private fun section(line: Int, column: Int, map: String): String =
        """{"offset":{"line":$line,"column":$column},"map":$map}"""

    private fun parse(json: String) = HybridSourceMaps.parse(json.encodeToByteArray())

    private fun assertFailure(reason: HybridMapFailure, operation: () -> Unit) {
        assertEquals(reason, assertThrows(HybridMapException::class.java, operation).reason)
    }
}
