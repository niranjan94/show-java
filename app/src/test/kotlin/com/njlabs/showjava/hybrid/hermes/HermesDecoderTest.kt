package com.njlabs.showjava.hybrid.hermes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class HermesDecoderTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun decodesVerifiedProfilesWithDifferentFunctionLayouts() {
        fixture(98).inputStream().channel.use { channel ->
            val decoder = HermesDecoder.open(channel)
            assertEquals(98, decoder.version)
            assertEquals(6, decoder.functionCount)
            assertEquals(
                listOf(
                    HermesFunction(0, "global", 716, 130),
                    HermesFunction(1, "describe", 846, 67),
                    HermesFunction(2, "makeFormatter", 913, 17),
                    HermesFunction(3, "selectLabel", 930, 95),
                    HermesFunction(4, "selectDirection", 1072, 75),
                    HermesFunction(5, "format", 1228, 77),
                ),
                decoder.functions(0, HERMES_FUNCTION_PAGE),
            )
            assertEquals(decoder.functions(3, 4), decoder.functions(0, 6).drop(3))
            val describe = buildList { decoder.disassemble(1, ::add) }
            assertTrue(describe.contains("0x19  JGreater @0xf, r3, r0"))
            assertTrue(describe.contains("0x33  GetByIdShort r4, r3, 0x1, str#34 \"concat\""))
            val direction = buildList { decoder.disassemble(4, ::add) }
            assertEquals(10, direction.count { it.startsWith("    case str#") })
            assertTrue(direction.contains("    case str#4 \"north\" -> @0x42"))
            val format = buildList { decoder.disassemble(5, ::add) }
            assertTrue(format.contains("0x16  LoadConstDouble r2, 2.75 (0x4006000000000000)"))
            assertTrue(format.contains("    catch 0x0..0x2c -> @0x2e"))
        }

        fixture(96).inputStream().channel.use { channel ->
            val decoder = HermesDecoder.open(channel)
            assertEquals(96, decoder.version)
            assertEquals(6, decoder.functionCount)
            assertEquals(HermesFunction(5, "selectDirection", 1172, 140), decoder.functions(5, 1).single())
            val label = buildList { decoder.disassemble(4, ::add) }
            assertEquals(11, label.count { it.startsWith("    case ") })
            assertTrue(label.contains("    case 12 -> @0x15"))
        }
        assertEquals(192, hermesOpcodes(96)?.size)
        assertEquals(219, hermesOpcodes(98)?.size)
        assertFalse(HermesDecoder.supports(97))
    }

    @Test
    fun separatesUnsupportedFormsFromMalformedAndOverLimitInputs() {
        assertFailure(HermesDecodeFailure.UNSUPPORTED, mutated(98) { bytes -> bytes.putInt(8, 97) })
        assertFailure(HermesDecodeFailure.UNSUPPORTED, mutated(98) { bytes -> bytes.putLong(0, bytes.getLong(0).inv()) })
        assertFailure(HermesDecodeFailure.MALFORMED, mutated(98, validChecksum = false) { bytes -> bytes.put(716, 0) })
        assertFailure(HermesDecodeFailure.MALFORMED, mutated(98) { bytes -> bytes.putInt(52, 1) })
        assertFailure(HermesDecodeFailure.MALFORMED, mutated(98) { bytes -> bytes.putInt(128, 1) })
        assertFailure(HermesDecodeFailure.LIMIT, mutated(98) { bytes -> bytes.putInt(40, 200_001) })
        val sparse = temporary.newFile()
        RandomAccessFile(sparse, "rw").use { it.setLength(HERMES_INPUT_BYTES + 1) }
        assertFailure(HermesDecodeFailure.LIMIT, sparse)
    }

    @Test
    fun validatesOperandsAndTargetsWithAnIntactContainerChecksum() {
        assertFailure(HermesDecodeFailure.MALFORMED, mutated(98) { bytes -> bytes.put(846 + 0x0c, 1) }, function = 1)
        assertFailure(HermesDecodeFailure.MALFORMED, mutated(98) { bytes -> bytes.putInt(716 + 1, Int.MAX_VALUE) }, function = 0)
        assertFailure(HermesDecodeFailure.MALFORMED, mutated(98) { bytes -> bytes.putInt(930 + 3 + 2, 0) }, function = 3)
        assertFailure(HermesDecodeFailure.UNSUPPORTED, mutated(96) { bytes -> bytes.put(740, 192.toByte()) }, function = 0)
    }

    @Test
    fun checksCancellationBeforePublishingFunctionOutput() {
        var cancelled = false
        fixture(98).inputStream().channel.use { channel ->
            val decoder = HermesDecoder.open(channel) { if (cancelled) throw InterruptedException() }
            cancelled = true
            assertThrows(InterruptedException::class.java) { decoder.disassemble(0) { error("Unexpected output") } }
        }
    }

    private fun fixture(version: Int): File {
        val release = if (version == 98) "0.84" else "0.75.5"
        val path = "tools/hermes-parity/fixtures/react-native-$release.hbc.fixture"
        return listOf(File(path), File("..", path)).first(File::isFile)
    }

    private fun mutated(
        version: Int,
        validChecksum: Boolean = true,
        change: (ByteBuffer) -> Unit,
    ): File {
        val bytes = fixture(version).readBytes()
        change(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
        if (validChecksum) {
            val footer = bytes.size - 20
            val sha1 = MessageDigest.getInstance("SHA-1")
            sha1.update(bytes, 0, footer)
            sha1.digest().copyInto(bytes, footer)
        }
        return temporary.newFile().apply { writeBytes(bytes) }
    }

    private fun assertFailure(kind: HermesDecodeFailure, input: File, function: Int? = null) {
        input.inputStream().channel.use { channel ->
            val error = assertThrows(HermesDecodeException::class.java) {
                val decoder = HermesDecoder.open(channel)
                if (function != null) decoder.disassemble(function) {}
            }
            assertEquals(kind, error.kind)
        }
    }
}
