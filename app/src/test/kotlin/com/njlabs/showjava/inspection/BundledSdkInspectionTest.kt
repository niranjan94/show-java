package com.njlabs.showjava.inspection

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BundledSdkInspectionTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun savesOneMatchWithExactClassEvidenceAcrossMultipleDexFilesAndSplits() {
        val base = apk("base.apk", entries = mapOf("classes.dex" to dex(type(ADJUST), type("Lfixture/分析\uD83D\uDE00;"))))
        val split = apk("feature.apk", split = "feature", entries = mapOf(
            "classes.dex" to dex(type(ADJUST)),
            "classes2.dex" to dex(type(ADJUST_CONFIG)),
        ))

        val report = inspect(base, split)
        val inventory = checkNotNull(report.bundledSdks)
        assertTrue(inventory.complete)
        assertFalse(report.expandedDex)
        assertEquals(
            BundledSdkMatch("adjust", "Adjust", "Adjust", BundledSdkPurpose.ATTRIBUTION, listOf(
                BundledSdkEvidence(0, "classes.dex", ADJUST),
                BundledSdkEvidence(1, "classes2.dex", ADJUST_CONFIG),
            )),
            inventory.matches.single(),
        )
        assertEquals(inventory, InspectionJson.decode(InspectionJson.encode(report)).bundledSdks)
    }

    @Test
    fun ignoresNamespaceLookalikesTypeReferencesAndNonPackagedDexEntries() {
        val markers = dex(type(ADJUST), type(ADJUST_CONFIG))
        val file = apk("lookalikes.apk", entries = mapOf(
            "classes.dex" to dex(type(ADJUST), type("Lcom/adjust/sdk/AdjustConfigWrapper;", ADJUST_CONFIG)),
            "classes1.dex" to markers,
            "classes02.dex" to markers,
            "assets/classes2.dex" to markers,
        ))

        val inventory = checkNotNull(inspect(file).bundledSdks)
        assertTrue(inventory.complete)
        assertTrue(inventory.matches.isEmpty())
    }

    @Test
    fun rejectsAnExactDescriptorPrefixWithAFalseDexStringLength() {
        val actualDescriptor = ADJUST_CONFIG.dropLast(1) + "X;"
        val bytes = dex(type(ADJUST), type(actualDescriptor))
        val start = bytes.descriptorOffset(actualDescriptor)
        bytes[start - 1] = ADJUST_CONFIG.length.toByte()
        bytes[start + ADJUST_CONFIG.lastIndex] = ';'.code.toByte()
        val file = apk("prefix.apk", entries = mapOf("classes.dex" to bytes))

        val inventory = checkNotNull(inspect(file).bundledSdks)
        assertTrue(inventory.matches.isEmpty())
        assertFalse(inventory.complete)
    }

    @Test
    fun marksDexWithAnEmptyClassNameSegmentAsIncomplete() {
        val descriptor = "Lfixture/XInvalid;"
        val bytes = dex(type(ADJUST), type(ADJUST_CONFIG), type(descriptor))
        bytes[bytes.descriptorOffset(descriptor) + descriptor.indexOf('X')] = '/'.code.toByte()
        val file = apk("invalid-name.apk", entries = mapOf("classes.dex" to bytes))

        val inventory = checkNotNull(inspect(file).bundledSdks)
        assertTrue(inventory.matches.isEmpty())
        assertFalse(inventory.complete)
    }

    @Test
    fun retainsMatchesWhenOneDexIsMalformedAndAnotherPartIsMissing() {
        val file = apk("partial.apk", entries = mapOf(
            "classes.dex" to dex(type(ADJUST), type(ADJUST_CONFIG)),
            "classes2.dex" to byteArrayOf(0x00),
        ))

        val report = inspect(file, null)
        val inventory = checkNotNull(report.bundledSdks)
        assertFalse(inventory.complete)
        assertEquals("adjust", inventory.matches.single().id)
        assertTrue(inventory.coverage.any { "classes2.dex" in it.message })
        assertTrue(report.parts.any { it.status == PartStatus.MISSING })
    }

    @Test
    fun keepsTheInventoryPartialWhenARequiredSplitIsMissing() {
        val feature = apk("feature.apk", split = "feature", entries = mapOf("classes.dex" to dex(type(ADJUST))))

        val inventory = checkNotNull(inspect(feature).bundledSdks)
        assertFalse(inventory.complete)
        assertTrue(inventory.matches.isEmpty())
    }

    @Test
    fun doesNotCombineClassDefinitionsFromDifferentPackages() {
        val base = apk("base.apk", entries = mapOf("classes.dex" to dex(type(ADJUST))))
        val foreign = apk("foreign.apk", split = "feature", packageName = "test.fixture.foreign",
            entries = mapOf("classes.dex" to dex(type(ADJUST_CONFIG))))

        val inventory = checkNotNull(inspect(base, foreign).bundledSdks)
        assertFalse(inventory.complete)
        assertTrue(inventory.matches.isEmpty())
    }

    @Test
    fun reportsAnEntryLimitWithoutDroppingEarlierMatches() {
        val markers = dex(type(ADJUST), type(ADJUST_CONFIG))
        val entries = (2..65).associate { "classes$it.dex" to markers } + ("classes.dex" to markers)
        val file = apk("many-dex.apk", entries = entries)

        val inventory = checkNotNull(inspect(file).bundledSdks)
        assertFalse(inventory.complete)
        assertEquals("adjust", inventory.matches.single().id)
        assertTrue(inventory.coverage.any { "limit" in it.message })
    }

    @Test
    fun anOlderReportOpensWithoutClaimingAnSdkScan() {
        val report = inspect(apk("old.apk"))
        val json = JSONObject(InspectionJson.encode(report).decodeToString())
        json.remove("bundledSdks")

        assertNull(InspectionJson.decode(json.toString().encodeToByteArray()).bundledSdks)
    }

    private fun inspect(vararg files: File?): InspectionReport = inspectApk(InspectionInput(
        "sdk-fixture", "SDK fixture", null,
        files.mapIndexed { ordinal, file -> InspectionInputPart(ordinal, file?.name ?: "missing.apk", file) },
    ))

    private fun apk(
        name: String,
        split: String? = null,
        packageName: String = "test.fixture.sdk",
        entries: Map<String, ByteArray> = emptyMap(),
    ): File = directory.newFile(name).also { file ->
        val splitAttribute = if (split == null) "" else " split=\"$split\""
        val manifest = """<manifest package="$packageName"$splitAttribute><application/></manifest>"""
        ZipOutputStream(file.outputStream()).use { archive ->
            for ((path, bytes) in entries + (MANIFEST_PATH to manifest.encodeToByteArray())) {
                archive.putNextEntry(ZipEntry(path))
                archive.write(bytes)
                archive.closeEntry()
            }
        }
    }

    private fun type(descriptor: String, superclass: String = "Ljava/lang/Object;") =
        ImmutableClassDef(descriptor, 1, superclass, emptyList(), null, emptyList(), emptyList(), emptyList())

    private fun ByteArray.descriptorOffset(descriptor: String): Int = indices.first { index ->
        index + descriptor.length < size && decodeToString(index, index + descriptor.length) == descriptor
    }

    private fun dex(vararg classes: ImmutableClassDef): ByteArray {
        val pool = DexPool(Opcodes.forApi(29))
        classes.forEach(pool::internClass)
        val storage = MemoryDataStore()
        pool.writeTo(storage)
        return storage.data
    }

    private companion object {
        const val ADJUST = "Lcom/adjust/sdk/Adjust;"
        const val ADJUST_CONFIG = "Lcom/adjust/sdk/AdjustConfig;"
    }
}
