package com.njlabs.showjava.inspection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyChangelogTest {
    @Test
    fun highlightsNewRequestsBeforeComponentChangesAndReversesDirection() {
        val previous = report(request("android.permission.CAMERA", FactBadge.RUNTIME))
        val current = report(
            request("android.permission.RECORD_AUDIO", FactBadge.RUNTIME),
            request("android.permission.SYSTEM_ALERT_WINDOW", FactBadge.INSTALL_TIME),
            request("android.permission.INTERNET", FactBadge.INSTALL_TIME),
            request("sample.DECLARED", FactBadge.RUNTIME).copy(title = "Declared permission"),
            component("Receiver", "sample.Boot"),
            filter("sample.Boot", "android.intent.action.LOCKED_BOOT_COMPLETED", "receiver"),
            component("Service", "sample.Listener"),
            filter("sample.Listener", "android.service.notification.NotificationListenerService", "service"),
            component("Service", "sample.Accessibility"),
            filter("sample.Accessibility", "android.accessibilityservice.AccessibilityService", "service"),
            component("Provider", "sample.Provider").copy(state = FindingState.REVIEW),
        )

        val forward = compareInspections(previous, current).privacy
        assertFalse(forward.limited)
        assertEquals(listOf(
            change(PrivacyDeclarationKind.PERMISSION, "android.permission.RECORD_AUDIO"),
            change(PrivacyDeclarationKind.PERMISSION, "android.permission.SYSTEM_ALERT_WINDOW"),
            change(PrivacyDeclarationKind.BOOT_RECEIVER, "sample.Boot"),
            change(PrivacyDeclarationKind.ACCESSIBILITY_SERVICE, "sample.Accessibility"),
            change(PrivacyDeclarationKind.NOTIFICATION_LISTENER, "sample.Listener"),
            change(PrivacyDeclarationKind.EXPOSED_PROVIDER, "sample.Provider"),
            change(PrivacyDeclarationKind.PERMISSION, "android.permission.CAMERA", added = false),
        ), forward.changes)
        val reverse = compareInspections(current, previous).privacy
        assertEquals(forward.changes.map { it.copy(added = !it.added) }.toSet(), reverse.changes.toSet())
        assertTrue(reverse.changes.first().added)
    }

    @Test
    fun withholdsOnlyTheComponentChangesThatDependOnTruncatedActions() {
        val receiver = component("Receiver", "sample.Boot")
        val boot = "android.intent.action.BOOT_COMPLETED"
        val truncatedBoot = filter("sample.Boot", "a.${"x".repeat(INSPECTION_TEXT_LIMIT)}, $boot", "receiver")
            .let { it.copy(detail = safeDisplay(requireNotNull(it.detail))) }
        val previous = report(receiver, truncatedBoot)
        val current = report(receiver, filter("sample.Boot", boot, "receiver"),
            request("android.permission.RECORD_AUDIO", FactBadge.RUNTIME))

        val forward = compareInspections(previous, current).privacy
        val reverse = compareInspections(current, previous).privacy
        val microphone = change(PrivacyDeclarationKind.PERMISSION, "android.permission.RECORD_AUDIO")
        assertEquals(PrivacyChangelog(listOf(microphone), limited = true), forward)
        assertEquals(PrivacyChangelog(listOf(microphone.copy(added = false)), limited = true), reverse)

        val completeBoot = filter("sample.Boot", "$boot, z.${"x".repeat(INSPECTION_TEXT_LIMIT)}", "receiver")
            .let { it.copy(detail = safeDisplay(requireNotNull(it.detail))) }
        assertEquals(PrivacyChangelog(listOf(change(PrivacyDeclarationKind.BOOT_RECEIVER, "sample.Boot")), limited = false),
            compareInspections(report(), report(receiver, completeBoot)).privacy)
    }

    @Test
    fun recognisesUncertainActionsWhenRedactionShortenedTheSavedDetail() {
        val receiver = component("Receiver", "sample.Boot")
        val boot = "android.intent.action.BOOT_COMPLETED"
        val bootFilter = filter("sample.Boot", "a.token=${"x".repeat(9000)}, $boot", "receiver")
        val saved = safeDisplay(requireNotNull(bootFilter.detail))
        assertTrue(saved.length < INSPECTION_TEXT_LIMIT && "[redacted]" in saved && boot !in saved)
        val truncated = report(receiver, bootFilter.copy(detail = saved))
        val complete = report(receiver, filter("sample.Boot", boot, "receiver"))

        assertEquals(PrivacyChangelog(emptyList(), limited = true), compareInspections(truncated, complete).privacy)
        assertEquals(PrivacyChangelog(emptyList(), limited = true), compareInspections(complete, truncated).privacy)
    }

    @Test
    fun withholdsActionChangesWhenSanitizationLeavesNoTruncationMarker() {
        val receiver = component("Receiver", "sample.Boot")
        val boot = "android.intent.action.BOOT_COMPLETED"
        val bootFilter = filter("sample.Boot", "a.app${"\u202E".repeat(9000)}, $boot", "receiver")
        val saved = safeDisplay(requireNotNull(bootFilter.detail))
        assertEquals("sample.Boot · Actions: a.app", saved)
        val uncertain = report(receiver, bootFilter.copy(detail = saved))
        val complete = report(receiver, filter("sample.Boot", boot, "receiver"))

        assertEquals(PrivacyChangelog(emptyList(), limited = true), compareInspections(uncertain, complete).privacy)
        assertEquals(PrivacyChangelog(emptyList(), limited = true), compareInspections(complete, uncertain).privacy)

        val otherAction = filter("sample.Boot", "a.app", "receiver").copy(detail = "$saved · Categories: a.category")
        assertEquals(PrivacyChangelog(listOf(change(PrivacyDeclarationKind.BOOT_RECEIVER, "sample.Boot")), limited = false),
            compareInspections(report(receiver, otherAction), complete).privacy)
    }

    @Test
    fun confirmedDeclarationResolvesUncertaintyFromAnotherFilter() {
        val receiver = component("Receiver", "sample.Boot")
        val boot = filter("sample.Boot", "android.intent.action.BOOT_COMPLETED", "receiver")
        val longFilter = filter("sample.Boot", "a.${"x".repeat(INSPECTION_TEXT_LIMIT)}", "receiver")
            .let { it.copy(detail = safeDisplay(requireNotNull(it.detail))) }

        assertEquals(PrivacyChangelog(emptyList(), limited = false),
            compareInspections(report(receiver, boot), report(receiver, boot, longFilter)).privacy)
    }

    @Test
    fun usesManifestFilterOwnerWhenComponentNamesCoincide() {
        val receiver = component("Receiver", "sample.Shared")
        val alias = component("Activity alias", "sample.Shared")
        val link = filter("sample.Shared", "android.intent.action.BOOT_COMPLETED", "activity-alias")
            .copy(kind = FactKind.DEEP_LINK, title = "Deep link")
        val previous = report(receiver, alias)

        assertEquals(PrivacyChangelog(emptyList(), limited = false), compareInspections(previous, report(receiver, alias, link)).privacy)
        assertEquals(PrivacyChangelog(emptyList(), limited = true),
            compareInspections(previous, report(receiver, alias, link.copy(evidence = emptyList()))).privacy)
    }

    @Test
    fun distinguishesExposureOfDifferentComponentTypesWithTheSameClassName() {
        val receiver = component("Receiver", "sample.Component").copy(state = FindingState.REVIEW)
        val service = receiver.copy(title = "Service")

        val privacy = compareInspections(report(receiver), report(service)).privacy
        assertEquals(PrivacyChangelog(listOf(
            change(PrivacyDeclarationKind.EXPOSED_SERVICE, "sample.Component"),
            change(PrivacyDeclarationKind.EXPOSED_RECEIVER, "sample.Component", added = false),
        ), limited = false), privacy)
    }

    @Test
    fun ignoresDuplicateRequestsAndChangesInPlacementOrClassification() {
        val request = request("android.permission.RECORD_AUDIO", null)
        val previous = report(request)
        val moved = request.copy(id = "request-in-split", partOrdinal = 1, badge = FactBadge.RUNTIME)
        val current = report(moved, moved.copy(id = "second-request"))

        val comparison = compareInspections(previous, current)
        assertTrue(comparison.privacy.changes.isEmpty())
        assertTrue(comparison.changes.isNotEmpty())
    }

    @Test
    fun canHighlightAComponentWhenAnUnrelatedPermissionNameIsUnresolved() {
        val current = report(
            request("android.permission.RECORD_AUDIO", FactBadge.RUNTIME),
            component("Receiver", "sample.Boot"),
            filter("sample.Boot", "android.intent.action.BOOT_COMPLETED", "receiver"),
        )
        val previous = report().copy(coverage = listOf(InspectionCoverage("permission.name", InspectionArea.PERMISSIONS, "Unknown permission name")))

        val privacy = compareInspections(previous, current).privacy
        assertEquals(PrivacyChangelog(listOf(change(PrivacyDeclarationKind.BOOT_RECEIVER, "sample.Boot")), limited = true), privacy)
    }

    @Test
    fun withholdsClaimsAboutAbsenceWhenPartsOrReportRulesDiffer() {
        val full = report(request("android.permission.RECORD_AUDIO", FactBadge.RUNTIME))
        val empty = report()
        for (limited in listOf(
            empty.copy(expectedPartCount = null),
            empty.copy(parts = listOf(empty.parts.single().copy(status = PartStatus.UNREADABLE))),
            empty.copy(schemaVersion = empty.schemaVersion + 1),
            empty.copy(rulesetVersion = empty.rulesetVersion + 1),
            empty.copy(coverage = listOf(InspectionCoverage("package.identity", InspectionArea.PACKAGE, "Wrong package"))),
            empty.copy(coverage = listOf(InspectionCoverage("unknown.check", InspectionArea.PERMISSIONS, "Unknown coverage"))),
        )) {
            assertEquals(PrivacyChangelog(emptyList(), limited = true), compareInspections(limited, full).privacy)
            assertEquals(PrivacyChangelog(emptyList(), limited = true), compareInspections(full, limited).privacy)
        }
    }

    private fun report(vararg facts: InspectionFact) = InspectionReport(
        snapshotId = "snapshot",
        displayName = "Sample app",
        packageName = "sample",
        version = "1.0",
        minSdk = 29,
        targetSdk = 35,
        parts = listOf(InspectionPart(0, "base.apk", null, PartRole.BASE, PartStatus.SCANNED)),
        facts = facts.toList(),
        findings = emptyList(),
        coverage = emptyList(),
    )

    private fun request(name: String, badge: FactBadge?) = InspectionFact(
        name, InspectionArea.PERMISSIONS, "Requested permission", name, partOrdinal = 0, kind = FactKind.PERMISSION, badge = badge,
    )

    private fun component(title: String, name: String) = InspectionFact(
        name, InspectionArea.PERMISSIONS, title, name, partOrdinal = 0, kind = FactKind.COMPONENT,
    )

    private fun filter(name: String, action: String, owner: String) = InspectionFact(
        action, InspectionArea.PERMISSIONS, "Intent filter", action, partOrdinal = 0, detail = "$name · Actions: $action",
        evidence = listOf(InspectionEvidence(0, MANIFEST_PATH, "/manifest[1]/application[1]/$owner[1]/intent-filter[1]", "<intent-filter>")),
        kind = FactKind.COMPONENT,
    )

    private fun change(kind: PrivacyDeclarationKind, name: String, added: Boolean = true) =
        PrivacyChange(PrivacyDeclaration(kind, name), added)
}
