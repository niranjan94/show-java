package com.njlabs.showjava.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstalledAppSizeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun sizeIncludesAllApkPartsAndOmitsIncompleteTotals() {
        val base = temporary.newFile("base.apk").apply { writeBytes(ByteArray(900)) }
        val split = temporary.newFile("feature.apk").apply { writeBytes(ByteArray(200)) }

        assertEquals(900L, installedApkSizeBytes(listOf(base)))
        assertEquals(1_100L, installedApkSizeBytes(listOf(base, split)))
        assertNull(installedApkSizeBytes(listOf(base, temporary.root.resolve("missing.apk"))))
    }
}
