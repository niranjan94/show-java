package com.njlabs.showjava.inspection

internal const val COMPONENT_REFERENCE = "https://developer.android.com/privacy-and-security/risks/android-exported"
private const val PERMISSION_REFERENCE = "https://developer.android.com/guide/topics/permissions/overview"
private const val BACKUP_REFERENCE = "https://developer.android.com/identity/data/autobackup"
private const val DEBUG_REFERENCE = "https://developer.android.com/privacy-and-security/risks/android-debuggable"
private const val LINK_REFERENCE = "https://developer.android.com/training/app-links"
private val permissionRequestElements = setOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")

internal class ManifestSettings(
    private val base: ScannedApk?,
    private val sdk: SdkContext,
    private val sink: InspectionFacts,
    private val permissionType: (String) -> String?,
) {
    private val bootPermissionEvidence = base?.let { apk ->
        apk.manifest?.root?.children?.firstOrNull {
            it.name in permissionRequestElements && it.android("name")?.text == "android.permission.RECEIVE_BOOT_COMPLETED"
        }?.let { apk.evidence(it, "android:name") }
    }

    fun inspect(archive: ScannedApk, checkpoint: () -> Unit) {
        val root = archive.manifest?.root ?: return
        for (node in root.children) {
            checkpoint()
            when (node.name) {
                in permissionRequestElements -> permission(archive, node)
                "permission" -> declaredPermission(archive, node)
            }
        }
        val applications = root.children.filter { it.name == "application" }
        if (applications.size > 1) {
            sink.unresolved("config.application", InspectionArea.CONFIGURATION, "Multiple application declarations are ambiguous.",
                archive.part.ordinal, evidence = listOf(archive.evidence(applications.first())))
        }
        for (app in applications) {
            checkpoint()
            appSettings(archive, app, archive == base && applications.size == 1)
            for (node in app.children) {
                checkpoint()
                if (node.name in componentNames) component(archive, app, node)
            }
        }
    }

    private fun permission(archive: ScannedApk, node: ApkXmlNode) {
        val name = node.android("name")?.takeUnless { it.isReference }?.text?.takeIf(String::isNotBlank)
        val evidence = listOf(archive.evidence(node, "android:name"))
        if (name == null) {
            sink.unresolved("permission.name", InspectionArea.PERMISSIONS, "A requested permission name is unresolved.",
                archive.part.ordinal, evidence, PERMISSION_REFERENCE)
            return
        }
        val own = archive.manifest?.root?.children?.firstOrNull {
            it.name == "permission" && it.android("name")?.text == name
        }
        val baseDeclaration = base?.manifest?.root?.children?.firstOrNull {
            it.name == "permission" && it.android("name")?.text == name
        }
        val classification = (own ?: baseDeclaration)?.let { declaredProtection(it) } ?: permissionType(name)
        if (classification == null) {
            sink.unresolved("permission.protection", InspectionArea.PERMISSIONS, "The permission protection level is unavailable.",
                archive.part.ordinal, evidence, PERMISSION_REFERENCE)
        }
        val badge = when (classification) {
            "Runtime" -> FactBadge.RUNTIME
            "Install time" -> FactBadge.INSTALL_TIME
            else -> null
        }
        val minimum = if (node.name == "uses-permission") sdk.min else maxOf(23, sdk.min ?: 23)
        val max = node.android("maxSdkVersion")
        val upper = max?.integer
        if (max != null && upper == null) {
            sink.unresolved("permission.max-sdk", InspectionArea.PERMISSIONS, "The permission SDK limit could not be resolved.",
                archive.part.ordinal, evidence, PERMISSION_REFERENCE)
        }
        val applies = sdkRange(minimum, upper)
        val notes = listOfNotNull(
            classification ?: "Protection level unavailable",
            "Manifest request",
            node.android("usesPermissionFlags")?.text?.let { "Flags: " + it },
        ).joinToString(" · ")
        val key = semanticId("permission", archive.packageName, archive.rawSplitName, name, node.name)
        sink.fact(key, InspectionArea.PERMISSIONS, "Requested permission", name, archive.part.ordinal,
            applies, notes, evidence, FactKind.PERMISSION, badge)
        sink.finding("permission.requested", InspectionArea.PERMISSIONS, FindingState.INFO, "Requested permission", name,
            classification, applies, "The manifest requests this permission.", null, evidence, PERMISSION_REFERENCE)
    }

    private fun declaredPermission(archive: ScannedApk, node: ApkXmlNode) {
        val name = node.android("name")?.takeUnless { it.isReference }?.text ?: return
        val classification = declaredProtection(node)
        sink.fact(semanticId("declared-permission", archive.packageName, archive.rawSplitName, name),
            InspectionArea.PERMISSIONS, "Declared permission", name, archive.part.ordinal, sdk.display(),
            classification ?: "Protection level unavailable", listOf(archive.evidence(node, "android:protectionLevel")), FactKind.PERMISSION,
            when (classification) {
                "Runtime" -> FactBadge.RUNTIME
                "Install time" -> FactBadge.INSTALL_TIME
                else -> null
            })
    }

    private fun component(archive: ScannedApk, app: ApkXmlNode, node: ApkXmlNode) {
        val evidence = listOf(archive.evidence(node, "android:exported"))
        val shortName = node.android("name")?.takeUnless { it.isReference }?.text?.takeUnless(String::isBlank)
        if (shortName == null) {
            sink.unresolved("component.name", InspectionArea.PERMISSIONS, "A component name is unresolved.", archive.part.ordinal,
                evidence, COMPONENT_REFERENCE)
            return
        }
        val className = qualifiedName(archive.packageName, shortName)
        val filters = node.children.filter { it.name == "intent-filter" }
        val target = sdk.target.takeIf { base?.packageName == archive.packageName }
        val export = exportState(node, filters.isNotEmpty(), target, sdk.min.takeIf { target != null })
        if (export.issue != null) {
            sink.unresolved("component.export-default", InspectionArea.PERMISSIONS, export.issue, archive.part.ordinal,
                evidence, COMPONENT_REFERENCE)
        }
        val applicationDefault = when {
            archive == base -> app.android("permission")
            base?.packageName == archive.packageName -> base?.app?.android("permission")
            else -> null
        }
        val explicit = node.android("permission")
        val hasKnownApplication = (archive == base || base?.packageName == archive.packageName) && base != null
        val inherited = explicit == null && node.name != "activity-alias" && applicationDefault != null
        val guard = if (node.name == "activity-alias") {
            Guard(explicit, false, absenceKnown = true)
        } else {
            Guard(explicit ?: applicationDefault, inherited, absenceKnown = hasKnownApplication || explicit != null)
        }
        val launcher = filters.any { filter ->
            filter.children.any { it.name == "action" && it.android("name")?.text == "android.intent.action.MAIN" } &&
                filter.children.any { it.name == "category" && it.android("name")?.text == "android.intent.category.LAUNCHER" }
        }
        val guards = if (node.name == "provider") {
            val read = node.android("readPermission")?.let { Guard(it, false, true) } ?: guard
            val write = node.android("writePermission")?.let { Guard(it, false, true) } ?: guard
            listOf("Read: " + read.label, "Write: " + write.label).joinToString(" · ") to listOf(read, write)
        } else {
            guard.label to listOf(guard)
        }
        val guardUnresolved = export.value == true && guards.second.any { !it.resolved }
        if (guardUnresolved) {
            sink.unresolved("component.guard", InspectionArea.PERMISSIONS, "An exported component's permission guard is unresolved.",
                archive.part.ordinal, evidence, COMPONENT_REFERENCE)
        }
        val disabled = node.android("enabled")?.boolean == false ||
            (base?.packageName == archive.packageName && base?.app?.android("enabled")?.boolean == false)
        val targetActivity = node.android("targetActivity")?.takeUnless { it.isReference }?.text
        val kind = componentTitles.getValue(node.name)
        val details = listOfNotNull(
            export.label,
            guards.first,
            node.android("authorities")?.text?.let { "Authorities: " + it },
            targetActivity?.let { "Target: " + qualifiedName(archive.packageName, it) },
            "Launcher".takeIf { launcher },
            "Disabled".takeIf { disabled },
        ).joinToString(" · ")
        val componentKey = semanticId("component", archive.packageName, archive.rawSplitName, node.name, className)
        val appGuardEvidence = if (guards.second.any { it.inherited } && base?.app != null) {
            listOf(base.evidence(checkNotNull(base.app), "android:permission"))
        } else emptyList()
        val allEvidence = evidence + appGuardEvidence
        val review = export.value == true && !disabled && !launcher && node.name in reviewEntryPoints &&
            guards.second.any { it.unguarded }
        val state = when {
            review -> FindingState.REVIEW
            export.issue != null || guardUnresolved -> FindingState.NOT_CHECKED
            else -> FindingState.INFO
        }
        sink.fact(componentKey, InspectionArea.PERMISSIONS, kind, className, archive.part.ordinal,
            export.applies ?: sdk.display(), details, allEvidence, FactKind.COMPONENT, state = state)
        if (export.value == true) {
            sink.finding(
                if (review) "component.unguarded" else "component.exported",
                InspectionArea.PERMISSIONS, if (review) FindingState.REVIEW else FindingState.INFO,
                if (review) "Exported " + kind.lowercase() + " without a permission guard" else if (launcher) "Exported launcher" else "Exported " + kind.lowercase(),
                className, guards.first, export.applies ?: sdk.display(),
                if (review) "Other apps may be able to reach this component without a manifest permission." else "The manifest allows external entry to this component.",
                if (review) "Check whether external access is intended and enforce the appropriate permission or caller checks." else null,
                allEvidence, COMPONENT_REFERENCE,
            )
        }
        if (node.name == "provider") provider(archive, node, className, guards.first, componentKey)
        for (filter in filters) intentFilter(archive, filter, className, componentKey, node.name)
        backgroundCapabilities(archive, node, className, filters, guard, appGuardEvidence)
    }

    private fun backgroundCapabilities(
        archive: ScannedApk,
        node: ApkXmlNode,
        className: String,
        filters: List<ApkXmlNode>,
        guard: Guard,
        appGuardEvidence: List<InspectionEvidence>,
    ) {
        if (node.name != "receiver" && node.name != "service") return
        val actions = filters.asSequence().flatMap { it.children.asSequence() }
            .filter { it.name == "action" }.associateBy { it.android("name")?.text }
        val highlight = if (node.name == "receiver" && "android.intent.action.LOCKED_BOOT_COMPLETED" in actions &&
            node.android("directBootAware") != null) "android:directBootAware" else "android:name"
        val matchingBase = base?.takeIf { it.packageName == archive.packageName }
        val disabledApp = matchingBase?.let { apk ->
            apk.app?.takeIf { it.android("enabled")?.boolean == false }?.let { apk.evidence(it, "android:enabled") }
        }
        val disabledNote = when {
            node.android("enabled")?.boolean == false -> "The component is disabled in the manifest."
            disabledApp != null -> "The app is disabled in the base manifest."
            else -> null
        }

        fun add(
            rule: String,
            title: String,
            declarations: List<ApkXmlNode>,
            minimumApi: Int,
            explanation: String,
            reference: String,
            check: String? = null,
            requiredGuard: String? = null,
            additionalEvidence: List<InspectionEvidence> = emptyList(),
        ) {
            val guardNote = requiredGuard?.let {
                when {
                    !guard.resolved -> "The service's binding permission could not be determined."
                    guard.value?.text != it -> "The service is missing the binding permission Android requires."
                    else -> null
                }
            }
            val why = listOfNotNull(
                explanation, disabledNote, guardNote, "Current enablement and actual activity were not checked.",
            ).joinToString(" ")
            val evidence = listOf(archive.evidence(node, highlight)) + appGuardEvidence +
                declarations.map { archive.evidence(it, "android:name") } +
                listOfNotNull(disabledApp) + additionalEvidence
            sink.finding(rule, InspectionArea.PERMISSIONS, FindingState.INFO, title, className, guard.label,
                sdkRange(maxOf(sdk.min ?: minimumApi, minimumApi), null), why, check, evidence, reference)
        }

        if (node.name == "receiver") {
            val unlocked = actions["android.intent.action.BOOT_COMPLETED"]
            val locked = actions["android.intent.action.LOCKED_BOOT_COMPLETED"]
            val declarations = listOfNotNull(unlocked, locked)
            if (declarations.isEmpty()) return
            val permission = bootPermissionEvidence.takeIf { matchingBase != null }
            val permissionNote = when {
                permission != null -> "The base manifest requests permission to receive startup broadcasts."
                matchingBase != null -> "No startup permission request was found in the base manifest."
                else -> "The matching base manifest was unavailable, so its startup permission request is unknown."
            }
            val directBootNote = locked?.let {
                val flag = node.android("directBootAware")
                val requirement = "Receiving a startup signal before the first unlock requires Direct Boot."
                when (flag?.boolean) {
                    true -> "$requirement The receiver opts into Direct Boot."
                    false -> "$requirement The receiver's Direct Boot flag is set to false."
                    null -> if (flag == null) "$requirement The receiver declaration has no Direct Boot flag."
                        else "$requirement The receiver's Direct Boot flag could not be resolved."
                }
            }
            val baseApp = matchingBase?.app?.takeIf { locked != null }
            val appDirectBootFlag = baseApp?.android("directBootAware")
            val appDirectBootNote = appDirectBootFlag?.let {
                when (it.boolean) {
                    true -> "The base manifest requests Direct Boot for the entire app. Android can apply that setting to system apps."
                    false -> "The base manifest sets app-wide Direct Boot to off."
                    null -> "The base manifest's app-wide Direct Boot setting could not be resolved."
                }
            }
            val appDirectBootEvidence = if (matchingBase != null && baseApp != null && appDirectBootFlag != null) {
                matchingBase.evidence(baseApp, "android:directBootAware")
            } else null
            val explanation = listOfNotNull(
                "The receiver asks Android for a startup signal after the user unlocks the device.".takeIf { unlocked != null },
                directBootNote,
                appDirectBootNote,
                "A startup signal can let the app begin work in the background. Android requires the app to request startup permission.",
                permissionNote,
            ).joinToString(" ")
            add("background.boot-receiver", "Boot receiver declared", declarations, if (unlocked != null) 1 else 24,
                explanation, "https://developer.android.com/privacy-and-security/direct-boot",
                "Android has no standard switch for individual boot receivers. Open the app's Battery usage page in Android Settings. On Android 13 or later, a Restricted setting can delay startup signals for apps targeting those versions until the app starts another way.",
                additionalEvidence = listOfNotNull(permission, appDirectBootEvidence))
            return
        }
        actions["android.service.notification.NotificationListenerService"]?.let {
            add("background.notification-listener", "Notification listener declared", listOf(it), 18,
                "If Android grants notification access, this service can read notifications from other apps as they appear or are removed.",
                "https://developer.android.com/reference/android/service/notification/NotificationListenerService",
                "Search Android Settings for Notification access to see whether this app is allowed.",
                "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE")
        }
        actions["android.accessibilityservice.AccessibilityService"]?.let {
            add("background.accessibility-service", "Accessibility service declared", listOf(it), 4,
                "If enabled in Android Settings, this service can receive updates about what happens on screen. Depending on its configuration, it may also read screen content or perform actions.",
                "https://developer.android.com/reference/android/accessibilityservice/AccessibilityService",
                "Open Accessibility in Android Settings and look for the app in the list of installed services.",
                "android.permission.BIND_ACCESSIBILITY_SERVICE")
        }
    }

    private fun provider(archive: ScannedApk, node: ApkXmlNode, name: String, guard: String, componentKey: String) {
        val grants = node.children.filter { it.name == "grant-uri-permission" }
        val grantAny = node.android("grantUriPermissions")
        val paths = node.children.filter { it.name == "path-permission" }
        for (path in paths) {
            val qualifiers = pathValues(path)
            val value = qualifiers.ifBlank { "Path unspecified" }
            val detail = listOfNotNull(path.android("permission")?.text, path.android("readPermission")?.text?.let { "Read: " + it },
                path.android("writePermission")?.text?.let { "Write: " + it }).joinToString(" · ")
            sink.fact(semanticId(componentKey, "path-permission", value), InspectionArea.PERMISSIONS, "Provider path permissions",
                value, archive.part.ordinal, sdk.display(), detail, listOf(archive.evidence(path)), FactKind.COMPONENT)
        }
        if (grantAny?.boolean == true || grants.isNotEmpty()) {
            val evidence = listOf(archive.evidence(node, "android:grantUriPermissions")) + grants.take(5).map { archive.evidence(it) }
            val scope = if (grantAny?.boolean == true) "Any provider URI" else "Declared URI paths"
            sink.fact(semanticId(componentKey, "uri-grants"), InspectionArea.PERMISSIONS, "Provider URI grants",
                scope, archive.part.ordinal, sdk.display(), name, evidence, FactKind.COMPONENT)
            for (grant in grants) {
                val qualifiers = pathValues(grant)
                sink.fact(semanticId(componentKey, "uri-grant-path", qualifiers), InspectionArea.PERMISSIONS, "URI grant path",
                    qualifiers.ifBlank { "Path unspecified" }, archive.part.ordinal, sdk.display(), name,
                    listOf(archive.evidence(grant)), FactKind.COMPONENT)
            }
            sink.finding("component.uri-grants", InspectionArea.PERMISSIONS, FindingState.INFO, "Provider allows URI grants",
                scope, guard, sdk.display(), "The provider can temporarily grant access to a URI.", "Review where and how grants are issued.",
                evidence, COMPONENT_REFERENCE)
        } else if (grantAny != null && grantAny.boolean == null) {
            sink.unresolved("component.uri-grants", InspectionArea.PERMISSIONS, "Provider URI grant policy is unresolved.",
                archive.part.ordinal, listOf(archive.evidence(node, "android:grantUriPermissions")), COMPONENT_REFERENCE)
        }
    }

    private fun intentFilter(archive: ScannedApk, node: ApkXmlNode, name: String, componentKey: String, kind: String) {
        val actions = node.children.filter { it.name == "action" }.mapNotNull { it.android("name")?.text }.distinct().sorted()
        val categories = node.children.filter { it.name == "category" }.mapNotNull { it.android("name")?.text }.distinct().sorted()
        val data = node.children.filter { it.name == "data" }
        val patterns = data.mapNotNull { source ->
            val attributes = listOf("scheme", "host", "port", "mimeType").mapNotNull { key ->
                source.android(key)?.text?.let { "$key=$it" }
            } + pathValues(source)
            attributes.filter(String::isNotBlank).joinToString(" · ").takeIf(String::isNotBlank)?.let { it to source }
        }.distinctBy { it.first }.sortedBy { it.first }
        val schemes = data.mapNotNull { it.android("scheme")?.takeUnless { value -> value.isReference }?.text }.toSet()
        val hasHost = data.any { it.android("host")?.takeUnless { value -> value.isReference }?.text?.isNotBlank() == true }
        val autoVerify = node.android("autoVerify")
        val browsable = "android.intent.category.BROWSABLE" in categories && "android.intent.action.VIEW" in actions
        val isAppLink = ("http" in schemes || "https" in schemes) && hasHost && browsable &&
            "android.intent.category.DEFAULT" in categories && kind in linkEntryPoints && autoVerify?.boolean == true
        val preview = patterns.take(5)
        val observed = preview.joinToString(" | ") { it.first }
        val sources = listOf(archive.evidence(node, "android:autoVerify")) + preview.map { archive.evidence(it.second) }
        val type = if (isAppLink) "App Link" else if (browsable && schemes.isNotEmpty()) "Deep link" else "Intent filter"
        val details = mutableListOf(name)
        if (actions.isNotEmpty()) details += "Actions: " + actions.joinToString(", ")
        if (categories.isNotEmpty()) details += "Categories: " + categories.joinToString(", ")
        autoVerify?.let { details += "autoVerify=" + it.text }
        if (isAppLink) details += "Configured for verification"
        if (patterns.size > 5) details += patterns.size.toString() + " data declarations"
        sink.fact(semanticId(componentKey, "intent-filter", actions.joinToString(), categories.joinToString(), patterns.joinToString { it.first }),
            InspectionArea.PERMISSIONS, type, observed.ifBlank { actions.joinToString(", ").ifBlank { name } },
            archive.part.ordinal, sdk.display(), details.joinToString(" · "), sources,
            if (browsable) FactKind.DEEP_LINK else FactKind.COMPONENT, FactBadge.APP_LINK_CONFIGURED.takeIf { isAppLink })
        for ((pattern, source) in patterns.drop(5)) {
            sink.fact(semanticId(componentKey, "intent-data", pattern), InspectionArea.PERMISSIONS,
                "Intent data", pattern, archive.part.ordinal, sdk.display(), name,
                listOf(archive.evidence(source)), if (browsable) FactKind.DEEP_LINK else FactKind.COMPONENT)
        }
        if (isAppLink) {
            sink.finding("component.app-link", InspectionArea.PERMISSIONS, FindingState.INFO, "App Link configured for verification",
                observed, null, "Android API 23+",
                "The manifest asks Android to verify the linked domain.", "Check domain verification on the target device.",
                sources, LINK_REFERENCE)
        }
    }

    private fun appSettings(archive: ScannedApk, app: ApkXmlNode, effective: Boolean) {
        if (!effective && app.android("permission") != null) {
            val permission = checkNotNull(app.android("permission"))
            sink.fact(semanticId(archive.rawSplitName, "application.permission"), InspectionArea.PERMISSIONS, "Application permission declaration",
                permission.text, archive.part.ordinal, detail = "Split declaration", evidence = listOf(archive.evidence(app, "android:permission")),
                kind = FactKind.APP_SETTING)
        }
        setting(archive, app, effective, "debuggable", "Debuggable", false, "config.debuggable", DEBUG_REFERENCE,
            "A debuggable app exposes debugging capabilities to authorized callers.", "Disable debugging in production builds.")
        setting(archive, app, effective, "allowBackup", "Allow backup", true, "config.backup", BACKUP_REFERENCE,
            "Android backup behavior depends on target SDK, transfer method, device manufacturer, and backup rules.",
            "Review which app data is eligible for backup and device transfer.")
        for ((key, title, reference) in backupRules) {
            val value = app.android(key) ?: continue
            sink.fact(semanticId(archive.rawSplitName, "backup", key), InspectionArea.CONFIGURATION, title, value.text,
                archive.part.ordinal, reference, if (effective) "Manifest declaration" else "Split declaration",
                listOf(archive.evidence(app, "android:" + key)), FactKind.APP_SETTING)
        }
    }

    private fun setting(
        archive: ScannedApk,
        app: ApkXmlNode,
        effective: Boolean,
        attribute: String,
        title: String,
        default: Boolean,
        rule: String,
        reference: String,
        explanation: String,
        check: String,
    ) {
        val declared = app.android(attribute)
        if (declared == null && !effective) return
        val evidence = listOf(archive.evidence(app, "android:" + attribute))
        val enabled = if (declared == null) default else declared.boolean
        val observed = enabled?.toString() ?: declared?.text.orEmpty()
        val applies = if (attribute == "allowBackup") "Cloud backup and device transfer vary by OS and device" else sdk.display()
        val state = when {
            enabled == null -> FindingState.NOT_CHECKED
            effective && attribute == "debuggable" && enabled -> FindingState.REVIEW
            else -> FindingState.INFO
        }
        sink.fact(semanticId(archive.rawSplitName, rule), InspectionArea.CONFIGURATION, title, observed,
            archive.part.ordinal, applies,
            when {
                !effective -> "Split declaration"
                declared == null -> "Platform default"
                enabled == null -> "Setting unresolved"
                else -> "Manifest declaration"
            }, evidence, FactKind.APP_SETTING, state = state)
        if (enabled == null) {
            sink.unresolved(rule, InspectionArea.CONFIGURATION, "A referenced app setting could not be resolved.",
                archive.part.ordinal, evidence, reference)
            return
        }
        if (effective) {
            sink.finding(rule, InspectionArea.CONFIGURATION, state, title, observed, null, applies, explanation,
                if (enabled || attribute == "allowBackup") check else null, evidence, reference)
        }
    }
}

private data class ExportedState(val value: Boolean?, val label: String, val applies: String? = null, val issue: String? = null)

private fun exportState(node: ApkXmlNode, hasFilter: Boolean, target: Int?, min: Int?): ExportedState {
    val explicit = node.android("exported")
    if (explicit != null) return explicit.boolean?.let { ExportedState(it, if (it) "Exported" else "Not exported") }
        ?: ExportedState(null, "Export status unresolved", issue = "The exported attribute could not be resolved.")
    if (node.name == "provider") {
        return when {
            target == null -> ExportedState(null, "Export default unresolved", issue = "Provider export defaults depend on target SDK.")
            target <= 16 -> ExportedState(true, "Exported by default", "Target SDK 16 or earlier")
            (min ?: 1) < 17 -> ExportedState(true, "Exported by default on older Android", "Android API 16 and earlier")
            else -> ExportedState(false, "Not exported by default", "Android API 17+")
        }
    }
    if (!hasFilter) return ExportedState(false, "Not exported by default")
    return when {
        target == null -> ExportedState(null, "Export default unresolved", issue = "The target SDK is needed to determine the intent-filter export default.")
        target >= 31 -> {
            val issue = "Android 12+ requires an exported attribute for a component with intent filters when targeting API 31+."
            if ((min ?: 1) >= 31) ExportedState(null, "Export attribute required", issue = issue)
            else ExportedState(true, "Exported by default on older Android", "Android API 30 and earlier", issue)
        }
        else -> ExportedState(true, "Exported by intent-filter default", "Target SDK 30 or earlier")
    }
}

private data class Guard(val value: ApkValue?, val inherited: Boolean, val absenceKnown: Boolean) {
    private val empty = value == null || value.text.isBlank() || value.text == "@null" || value.resourceId == 0L
    val resolved: Boolean get() = absenceKnown && (empty || value?.isReference == false)
    val unguarded: Boolean get() = resolved && empty

    val label: String get() = when {
        !resolved -> "Permission guard unresolved"
        unguarded -> "No manifest permission"
        inherited -> checkNotNull(value).text + " (inherited from application)"
        else -> checkNotNull(value).text
    }
}

private fun declaredProtection(node: ApkXmlNode): String? {
    val level = node.android("protectionLevel") ?: return "Install time"
    val numeric = level.integer?.and(0xf)
    return when (level.text.substringBefore('|')) {
        "normal", "signature", "signatureOrSystem", "internal" -> "Install time"
        "dangerous" -> "Runtime"
        else -> when (numeric) {
            0, 2, 3, 4 -> "Install time"
            1 -> "Runtime"
            else -> null
        }
    }
}

private fun sdkRange(min: Int?, max: Int?): String = when {
    min != null && max != null && min > max -> "Outside the app’s supported Android versions"
    min != null && max != null -> "Android API $min–$max"
    max != null -> "Android API $max and earlier"
    min != null -> "Android API $min+"
    else -> "Supported Android versions are unresolved"
}

private fun qualifiedName(packageName: String?, name: String): String = when {
    packageName == null -> name
    name.startsWith('.') -> packageName + name
    !name.contains('.') -> packageName + "." + name
    else -> name
}

private fun pathValues(node: ApkXmlNode): String =
    listOf("path", "pathPrefix", "pathPattern", "pathAdvancedPattern", "pathSuffix")
        .mapNotNull { key -> node.android(key)?.text?.let { "$key=$it" } }.joinToString(" · ")

private val componentTitles = mapOf("activity" to "Activity", "activity-alias" to "Activity alias",
    "service" to "Service", "receiver" to "Receiver", "provider" to "Provider")
private val componentNames = componentTitles.keys
private val reviewEntryPoints = setOf("service", "receiver", "provider")
private val linkEntryPoints = setOf("activity", "activity-alias")
private val backupRules = listOf(
    Triple("fullBackupContent", "Full backup rules", "Android API 30 and earlier, plus API 31+ when legacy rules apply to apps targeting API 30 or earlier"),
    Triple("dataExtractionRules", "Data extraction rules", "Android API 31+"),
)
