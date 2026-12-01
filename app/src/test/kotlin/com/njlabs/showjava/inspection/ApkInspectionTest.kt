package com.njlabs.showjava.inspection

import com.njlabs.showjava.storage.InputDocument
import com.njlabs.showjava.storage.InstalledApkSet
import com.njlabs.showjava.storage.StagedInputStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkInspectionTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun scansSignedStagedSplitsAndReopensEvidenceAfterTheStagingChanges() = runBlocking {
        val base = directory.copyInspectionFixture("base")
        val feature = directory.copyInspectionFixture("feature")
        val staging = StagedInputStore({ directory.root.resolve("staging") })
        val staged = staging.stageInstalledApp { InstalledApkSet("Inspection fixture", listOf(base, feature), PACKAGE) {} }
        val input = InspectionInput(
            staged.id.toString(), staged.displayName, staged.packageName,
            staged.files.mapIndexed { index, file -> InspectionInputPart(index, staged.apkPartNames[index], file) },
        )
        val completed = mutableListOf<Pair<Int, Int>>()
        val report = inspectApk(input, progress = { scanned, total -> completed += scanned to total }, permissionType = {
            when (it) {
                "android.permission.CAMERA" -> "Runtime"
                "android.permission.INTERNET" -> "Install time"
                else -> null
            }
        })

        assertEquals(PACKAGE, report.packageName)
        assertEquals(29, report.minSdk)
        assertEquals(30, report.targetSdk)
        assertEquals(listOf(1 to 2, 2 to 2), completed)
        assertEquals(2, report.expectedPartCount)
        assertEquals(listOf(PartStatus.SCANNED, PartStatus.SCANNED), report.parts.map { it.status })
        assertEquals(listOf(null, "feature"), report.parts.map { it.splitName })
        assertEquals(listOf("classes.dex"), report.parts.first().dex)
        assertTrue(report.parts.all { it.sha256?.matches(Regex("[a-f0-9]{64}")) == true })
        val signers = report.parts.map { requireNotNull(it.signing) }
        assertTrue(signers.all { it.status == SigningStatus.VERIFIED && it.provenance.contains("v3") })
        assertEquals(signers.first().fingerprints, signers.last().fingerprints)

        val launcher = report.findings.single { it.ruleId == "component.exported" && it.observed.orEmpty().contains("Launcher") }
        assertEquals(FindingState.INFO, launcher.state)
        val service = report.findings.single { it.ruleId == "component.unguarded" && it.observed.orEmpty().contains("Unguarded") }
        assertEquals(FindingState.REVIEW, service.state)
        assertEquals(MANIFEST_PATH, service.evidence.single().entryPath)
        assertTrue(service.evidence.single().reconstructed)
        assertTrue(report.findings.none { it.ruleId == "component.unguarded" && it.observed.orEmpty().contains("Inherited") })
        val inheritedService = report.facts.single { it.kind == FactKind.COMPONENT && it.value == "$PACKAGE.Inherited" }
        assertTrue(inheritedService.detail.orEmpty().contains("$PACKAGE.GUARD (inherited from application)"))
        val provider = report.facts.single { it.kind == FactKind.COMPONENT && it.value == "$PACKAGE.Provider" }
        assertTrue(provider.detail.orEmpty().contains("Read: $PACKAGE.READ · Write: $PACKAGE.WRITE"))
        val uriGrants = report.findings.single { it.ruleId == "component.uri-grants" }
        assertTrue(uriGrants.evidence.any { it.snippet.contains("android:pathPrefix=\"/share/\"") })
        assertTrue(report.facts.any { it.partOrdinal == 1 && it.kind == FactKind.COMPONENT && it.applicability.orEmpty().contains("30") })
        val camera = report.facts.single { it.kind == FactKind.PERMISSION && it.badge == FactBadge.RUNTIME }
        assertTrue(camera.applicability.orEmpty().contains("32"))
        assertTrue(report.facts.any { it.kind == FactKind.PERMISSION && it.badge == FactBadge.INSTALL_TIME })
        assertTrue(report.facts.any { it.badge == FactBadge.APP_LINK_CONFIGURED })
        assertTrue(report.facts.none { it.badge == FactBadge.APP_LINK_VERIFIED })

        val cleartext = report.findings.first { it.ruleId == "network.cleartext" && it.state == FindingState.REVIEW }
        assertEquals(listOf(MANIFEST_PATH, "res/xml/network_security.xml"), cleartext.evidence.map { it.entryPath }.distinct())
        assertTrue(cleartext.evidence.all { it.partOrdinal == 0 && it.reconstructed })
        val inheritedDomain = report.facts.single { it.title == "Domain network policy" && it.value.startsWith("sub.fixture.example") }
        assertTrue(inheritedDomain.value.contains("Cleartext allowed"))
        assertTrue(inheritedDomain.detail.orEmpty().contains("Inherited"))

        val published = InspectionJson.encode(report)
        staging.stage { InputDocument("replacement.apk", { null }, base::inputStream) }
        assertFalse(staged.file.exists())
        val reopened = InspectionJson.decode(published)
        assertEquals(cleartext, reopened.findings.first { it.evidenceId == cleartext.evidenceId })
        assertFalse(published.decodeToString().contains("fixture-secret-test-value"))
    }

    @Test
    fun explainsBackgroundDeclarationsWithManifestEvidenceAndDeviceSettingsGuidance() {
        val report = scanManifest(
            "background.apk",
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PACKAGE">
                <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
                <application>
                    <receiver android:name=".OnBoot" android:enabled="false" android:directBootAware="true">
                        <intent-filter>
                            <action android:name="android.intent.action.BOOT_COMPLETED" />
                            <action android:name="android.intent.action.LOCKED_BOOT_COMPLETED" />
                        </intent-filter>
                    </receiver>
                    <service android:name=".Notifications" android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
                        <intent-filter>
                            <action android:name="android.service.notification.NotificationListenerService" />
                        </intent-filter>
                    </service>
                    <service android:name=".Accessibility" android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
                        <intent-filter>
                            <action android:name="android.accessibilityservice.AccessibilityService" />
                        </intent-filter>
                    </service>
                    <service android:name=".Unrelated" android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
                        <intent-filter>
                            <action android:name="android.intent.action.BOOT_COMPLETED" />
                        </intent-filter>
                    </service>
                </application>
            </manifest>
            """,
        )
        val reopened = InspectionJson.decode(InspectionJson.encode(report))
        val findings = reopened.findings.filter { it.ruleId.startsWith("background.") }.associateBy { it.ruleId }

        assertEquals(3, findings.size)
        assertTrue(findings.values.all { it.state == FindingState.INFO && it.partOrdinal == 0 })
        assertTrue(findings.values.all {
            it.why.contains("Current enablement and actual activity were not checked.") &&
                it.evidence.all { evidence -> evidence.entryPath == MANIFEST_PATH && evidence.partOrdinal == 0 }
        })
        val boot = findings.getValue("background.boot-receiver")
        assertEquals("$PACKAGE.OnBoot", boot.observed)
        assertTrue(boot.why.contains("disabled in the manifest"))
        assertTrue(boot.why.contains("before the first unlock"))
        assertTrue(boot.why.contains("opts into Direct Boot"))
        assertTrue(boot.why.contains("base manifest requests permission"))
        assertTrue(boot.check.orEmpty().contains("Battery usage"))
        assertTrue(boot.evidence.any { it.snippet.contains("android:enabled=\"false\"") })
        assertTrue(boot.evidence.any { it.snippet.contains("android:directBootAware=\"true\"") })
        assertTrue(boot.evidence.any { it.snippet.contains("\"android.permission.RECEIVE_BOOT_COMPLETED\"") })
        assertTrue(boot.evidence.any { it.snippet.contains("\"android.intent.action.BOOT_COMPLETED\"") })
        assertTrue(boot.evidence.any { it.snippet.contains("\"android.intent.action.LOCKED_BOOT_COMPLETED\"") })
        val notifications = findings.getValue("background.notification-listener")
        assertEquals("$PACKAGE.Notifications", notifications.observed)
        assertTrue(notifications.check.orEmpty().contains("Notification access"))
        assertTrue(notifications.evidence.any { it.snippet.contains("android.service.notification.NotificationListenerService") })
        val accessibility = findings.getValue("background.accessibility-service")
        assertEquals("$PACKAGE.Accessibility", accessibility.observed)
        assertTrue(accessibility.check.orEmpty().contains("Accessibility"))
        assertTrue(accessibility.evidence.any { it.snippet.contains("android.accessibilityservice.AccessibilityService") })
    }

    @Test
    fun reportsReceiverAndApplicationDirectBootDeclarationsSeparately() {
        val report = scanManifest(
            "locked-boot.apk",
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PACKAGE">
                <application android:directBootAware="true">
                    <receiver android:name=".OnBoot">
                        <intent-filter><action android:name="android.intent.action.LOCKED_BOOT_COMPLETED" /></intent-filter>
                    </receiver>
                </application>
            </manifest>
            """,
        )
        val boot = report.findings.single { it.ruleId == "background.boot-receiver" }
        assertTrue(boot.why.contains("receiver declaration has no Direct Boot flag"))
        assertTrue(boot.why.contains("Android can apply that setting to system apps."))
        assertTrue(boot.why.contains("No startup permission request was found in the base manifest."))
        assertTrue(boot.evidence.any { it.snippet.startsWith("<application") && it.snippet.contains("android:directBootAware=\"true\"") })
        assertEquals("Android API 24+", boot.applies)
    }

    @Test
    fun keepsQualifiedNetworkResourceVisibleAsAnAlternative() {
        val report = inspect("base-qualified", "feature")
        val policies = report.facts.filter { it.title == "Domain network policy" && it.value.startsWith("fixture.example") }
        val default = policies.single { it.evidence.any { evidence -> evidence.entryPath == "res/xml/network_security.xml" } }
        val qualified = policies.single { it.evidence.any { evidence -> evidence.entryPath == "res/xml-v31/network_security.xml" } }
        assertTrue(default.value.contains("Cleartext allowed") && default.applicability.orEmpty().contains("API 29–30"))
        assertTrue(qualified.value.contains("Cleartext disallowed") && qualified.applicability.orEmpty().contains("API 31+"))
    }

    @Test
    fun keepsAReviewWhenItsSupersededResourceVariantHasTheSameValue() {
        val policy = """<network-security-config><base-config cleartextTrafficPermitted="true" /></network-security-config>"""
        val report = scanManifest(
            "sdk-qualified.apk",
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PACKAGE">
                <uses-sdk android:minSdkVersion="31" android:targetSdkVersion="31" />
                <application android:networkSecurityConfig="@xml/network_security" />
            </manifest>
            """,
            mapOf("res/xml/network_security.xml" to policy, "res/xml-v31/network_security.xml" to policy),
        )
        val findings = report.findings.filter { it.title == "Base network policy" }

        assertEquals(listOf(FindingState.INFO, FindingState.REVIEW), findings.map { it.state })
        assertEquals(2, findings.map { it.evidenceId }.distinct().size)
        assertTrue(findings.last().evidence.any { it.entryPath == "res/xml-v31/network_security.xml" })
    }

    @Test
    fun scopesDefaultCleartextPolicyToPrePieAndLaterAndroidVersions() {
        val policy = "<network-security-config />"
        val manifest = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PACKAGE">
                <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="30" />
                <application %s android:allowBackup="false" android:debuggable="true" />
            </manifest>
        """.trimIndent()
        val manifestReport = scanManifest("default-manifest.apk", manifest.format(""))
        val resourceReport = scanManifest(
            "default-resource.apk",
            manifest.format("android:networkSecurityConfig=\"@xml/network_security\""),
            mapOf("res/xml/network_security.xml" to policy),
        )

        for (report in listOf(manifestReport, resourceReport)) {
            val findings = report.findings.filter { it.ruleId == "network.cleartext" }
            assertEquals(listOf(FindingState.REVIEW, FindingState.INFO), findings.map { it.state })
            assertTrue(findings[0].applies.orEmpty().contains("API 24–27"))
            assertTrue(findings[1].applies.orEmpty().contains("API 28+"))
            assertEquals(FindingState.REVIEW, report.facts.single { it.title == "Debuggable" }.state)
            assertEquals(FindingState.INFO, report.facts.single { it.title == "Allow backup" }.state)
        }
    }

    @Test
    fun pairsEveryIntentDataValueWithItsOwnManifestElement() {
        val hosts = listOf("zulu", "echo", "delta", "alpha", "charlie", "bravo")
        val data = hosts.joinToString("\n") { """<data android:scheme="https" android:host="$it.example" />""" }
        val report = scanManifest(
            "app-links.apk",
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PACKAGE">
                <application>
                    <activity android:name=".Launcher" android:exported="true">
                        <intent-filter android:autoVerify="true">
                            <action android:name="android.intent.action.VIEW" />
                            <category android:name="android.intent.category.DEFAULT" />
                            <category android:name="android.intent.category.BROWSABLE" />
                            $data
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
            """,
        )
        val facts = report.facts.filter { it.kind == FactKind.DEEP_LINK }
        val appLink = report.findings.single { it.ruleId == "component.app-link" }

        assertEquals(2, facts.size)
        assertEquals("scheme=https · host=zulu.example", facts.last().value)
        assertTrue(facts.last().evidence.single().snippet.contains("zulu.example"))
        assertTrue(appLink.evidence.drop(1).all { evidence ->
            hosts.any { host -> "$host.example" in evidence.snippet && "$host.example" in appLink.observed.orEmpty() }
        })
    }

    @Test
    fun masksBasicAuthorizationAndQuotedValuesBeforeRenderingManifestEvidence() {
        val report = scanManifest(
            "credential-label.apk",
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PACKAGE"
                android:versionName="Authorization: Basic Zm9vOmJhcg==; password: &quot;private second word&quot;" />
            """,
        )
        val json = InspectionJson.encode(report).decodeToString()

        assertEquals("Authorization: [redacted]; password: \"[redacted]\"", report.version)
        assertFalse(json.contains("Zm9vOmJhcg"))
        assertFalse(json.contains("second word"))
    }

    @Test
    fun identifiesAStandaloneSplitAndDoesNotClaimItsExpectedCount() {
        val report = inspect("feature")

        assertNull(report.expectedPartCount)
        assertTrue(report.parts.any { it.role == PartRole.BASE && it.status == PartStatus.MISSING && it.sha256 == null })
        assertTrue(report.parts.any { it.role == PartRole.SPLIT && it.status == PartStatus.SCANNED })
        assertTrue(report.coverage.any { it.checkId == "package.base" })
    }

    @Test
    fun aMissingExportDeclarationOnApi31RemainsUnresolved() {
        val fixture = directory.newFile("missing-export.apk")
        val manifest = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PACKAGE">
                <uses-sdk android:minSdkVersion="31" android:targetSdkVersion="31" />
                <application>
                    <receiver android:name=".Receiver">
                        <intent-filter><action android:name="$PACKAGE.ACTION" /></intent-filter>
                    </receiver>
                </application>
            </manifest>
        """.trimIndent()
        ZipOutputStream(fixture.outputStream()).use { archive ->
            archive.putNextEntry(ZipEntry(MANIFEST_PATH))
            archive.write(manifest.encodeToByteArray())
            archive.closeEntry()
        }

        val report = inspectApk(input(fixture))

        assertTrue(report.findings.none { it.ruleId == "component.exported" || it.ruleId == "component.unguarded" })
        assertEquals(FindingState.NOT_CHECKED, report.findings.single { it.ruleId == "component.export-default" }.state)
    }

    @Test
    fun reportsARealSignerMismatchAcrossParts() {
        val report = inspect("base", "feature-mismatch")
        val mismatch = report.findings.single { it.ruleId == "signing.mismatch" }

        assertEquals(FindingState.REVIEW, mismatch.state)
        assertNotEquals(report.parts.first().signing?.fingerprints, report.parts.last().signing?.fingerprints)
        assertTrue(report.parts.all { it.signing?.status == SigningStatus.VERIFIED })
    }

    @Test
    fun leavesMalformedAndMissingPartsVisibleInCoverage() {
        val broken = directory.newFile("bad.apk").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val report = inspectApk(input(directory.copyInspectionFixture("base"), broken, null))

        assertEquals(listOf(PartStatus.SCANNED, PartStatus.UNREADABLE, PartStatus.MISSING), report.parts.map { it.status })
        assertTrue(report.coverage.any { it.partOrdinal == 1 })
        assertTrue(report.coverage.any { it.partOrdinal == 2 })
    }

    @Test
    fun rejectsAmbiguousManifestEntryPaths() {
        val duplicate = directory.newFile("duplicate.apk")
        val manifest = "<manifest package=\"$PACKAGE\"/>".encodeToByteArray()
        ZipOutputStream(duplicate.outputStream()).use { archive ->
            for (path in listOf(MANIFEST_PATH, "AndroidManifesx.xml")) {
                archive.putNextEntry(ZipEntry(path))
                archive.write(manifest)
                archive.closeEntry()
            }
        }
        val archive = duplicate.readBytes()
        val placeholder = "AndroidManifesx.xml".encodeToByteArray()
        for (index in 0..archive.size - placeholder.size) {
            if (placeholder.indices.all { archive[index + it] == placeholder[it] }) {
                MANIFEST_PATH.encodeToByteArray().copyInto(archive, index)
            }
        }
        duplicate.writeBytes(archive)

        val report = inspectApk(input(duplicate))

        assertEquals(PartStatus.UNREADABLE, report.parts.single().status)
        assertTrue(report.coverage.any { it.checkId == "package.duplicates" })
        assertTrue(report.facts.none { it.id == "package.name" })
    }

    @Test
    fun stopsAtTheManifestInputLimit() {
        val oversized = directory.newFile("oversized.apk")
        ZipOutputStream(oversized.outputStream()).use { archive ->
            archive.putNextEntry(ZipEntry(MANIFEST_PATH))
            val chunk = ByteArray(64 * 1024)
            repeat(32) { archive.write(chunk) }
            archive.closeEntry()
        }

        assertThrows(InspectionLimitException::class.java) { inspectApk(input(oversized)) }
    }

    @Test
    fun serializesMaskedObservedValuesAndEvidence() {
        val report = inspect("base")
        val original = report.findings.first { it.evidence.isNotEmpty() }
        val fixture = original.copy(
            observed = "https://fixture-user:fixture-password@fixture.example/?access_token=fixture-token",
            evidence = original.evidence.map {
                it.copy(snippet = """<meta-data android:name="api_key" android:value="fixture-credential" />""")
            },
        )

        val restored = InspectionJson.decode(InspectionJson.encode(report.copy(findings = listOf(fixture)))).findings.single()

        assertEquals("https://[redacted]@fixture.example/?access_token=[redacted]", restored.observed)
        assertEquals("""<meta-data android:name="api_key" android:value="[redacted]" />""", restored.evidence.first().snippet)
    }

    private fun inspect(vararg names: String): InspectionReport =
        inspectApk(input(*names.map(directory::copyInspectionFixture).toTypedArray()))

    private fun scanManifest(name: String, manifest: String, resources: Map<String, String> = emptyMap()): InspectionReport {
        val apk = directory.newFile(name)
        ZipOutputStream(apk.outputStream()).use { archive ->
            for ((path, content) in resources + (MANIFEST_PATH to manifest.trimIndent())) {
                archive.putNextEntry(ZipEntry(path))
                archive.write(content.encodeToByteArray())
                archive.closeEntry()
            }
        }
        return inspectApk(input(apk))
    }

    private fun input(vararg files: File?): InspectionInput = InspectionInput(
        "fixture", "Inspection fixture", null,
        files.mapIndexed { index, file -> InspectionInputPart(index, file?.name ?: "missing-$index.apk", file) },
    )

    private companion object {
        const val PACKAGE = "test.fixture.inspection"
    }
}
