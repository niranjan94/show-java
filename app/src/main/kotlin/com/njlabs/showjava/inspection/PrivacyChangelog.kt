package com.njlabs.showjava.inspection

internal enum class PrivacyDeclarationKind {
    PERMISSION, BOOT_RECEIVER, ACCESSIBILITY_SERVICE, NOTIFICATION_LISTENER, EXPOSED_RECEIVER, EXPOSED_SERVICE, EXPOSED_PROVIDER,
}

internal data class PrivacyDeclaration(val kind: PrivacyDeclarationKind, val name: String)

internal data class PrivacyChange(val declaration: PrivacyDeclaration, val added: Boolean)

internal data class PrivacyChangelog(val changes: List<PrivacyChange>, val limited: Boolean)

internal fun privacyChangelog(
    previous: InspectionReport,
    current: InspectionReport,
    comparableParts: Boolean,
): PrivacyChangelog {
    val coverage = previous.coverage + current.coverage
    if (!comparableParts || coverage.any {
            it.checkId in uncertainManifestChecks ||
                (it.area == InspectionArea.PERMISSIONS && it.checkId !in knownPermissionChecks)
        }) {
        return PrivacyChangelog(emptyList(), limited = true)
    }

    val checks = coverage.mapTo(mutableSetOf()) { it.checkId }
    val permissionsKnown = "permission.name" !in checks
    val componentsKnown = "component.name" !in checks && "config.application" !in checks
    val exposureKnown = componentsKnown && "component.export-default" !in checks && "component.guard" !in checks
    val beforeComponents = if (componentsKnown) previous.componentDeclarations(exposureKnown) else null
    val afterComponents = if (componentsKnown) current.componentDeclarations(exposureKnown) else null
    val addedComponents = afterComponents?.observed.orEmpty() - beforeComponents?.observed.orEmpty()
    val removedComponents = beforeComponents?.observed.orEmpty() - afterComponents?.observed.orEmpty()
    val confirmedAddedComponents = addedComponents - beforeComponents?.uncertain.orEmpty()
    val confirmedRemovedComponents = removedComponents - afterComponents?.uncertain.orEmpty()
    val changes = buildList {
        if (permissionsKnown) {
            val before = previous.requestedPermissions()
            val after = current.requestedPermissions()
            addAll((after.keys - before.keys).filter { after.getValue(it) }.map { PrivacyChange(it, added = true) })
            addAll((before.keys - after.keys).filter { before.getValue(it) }.map { PrivacyChange(it, added = false) })
        }
        addAll(confirmedAddedComponents.map { PrivacyChange(it, added = true) })
        addAll(confirmedRemovedComponents.map { PrivacyChange(it, added = false) })
    }.sortedWith(compareBy({ !it.added }, { it.declaration.kind }, { it.declaration.name }))
    val withheldComponents = confirmedAddedComponents.size != addedComponents.size || confirmedRemovedComponents.size != removedComponents.size
    val limited = !permissionsKnown || "permission.protection" in checks || !exposureKnown || withheldComponents ||
        beforeComponents?.incompleteEvidence == true || afterComponents?.incompleteEvidence == true
    return PrivacyChangelog(changes, limited)
}

private fun InspectionReport.requestedPermissions(): Map<PrivacyDeclaration, Boolean> = facts.asSequence()
    .filter { it.kind == FactKind.PERMISSION && it.title == "Requested permission" }
    .groupBy { it.value }
    .mapKeys { (name, _) -> PrivacyDeclaration(PrivacyDeclarationKind.PERMISSION, name) }
    .mapValues { (declaration, requests) -> declaration.name in sensitiveSpecialAccess || requests.any { it.badge == FactBadge.RUNTIME } }

private data class ComponentDeclarations(
    val observed: Set<PrivacyDeclaration>,
    val uncertain: Set<PrivacyDeclaration>,
    val incompleteEvidence: Boolean,
)

private fun InspectionReport.componentDeclarations(includeExposure: Boolean): ComponentDeclarations {
    val componentFacts = facts.filter { it.kind == FactKind.COMPONENT && it.title in exposureKinds }
    val components = componentFacts.groupBy({ it.partOrdinal to it.value }, { it.title })
    val observed = mutableSetOf<PrivacyDeclaration>()
    val uncertain = mutableSetOf<PrivacyDeclaration>()
    val incompleteEvidence = mutableSetOf<PrivacyDeclaration>()
    for (filter in facts) {
        if (filter.kind !in filterKinds || filter.title !in filterTitles) continue
        val detail = filter.detail ?: continue
        val fields = detail.split(" · ")
        val name = fields.first()
        val componentTypes = components[filter.partOrdinal to name] ?: continue
        val owner = filter.filterOwner()
        val actionField = fields.firstOrNull { it.startsWith("Actions: ") }
        val actions = actionField?.removePrefix("Actions: ")?.split(", ").orEmpty()
        // Sanitization may hide truncation. A later field establishes that the action list ended.
        val actionListMayContinue = fields.size == 1 || fields.last() == actionField
        val truncated = actionListMayContinue && (detail.length >= INSPECTION_TEXT_LIMIT || "[redacted]" in detail)
        val observedActions = if (truncated) actions.dropLast(1) else actions
        for ((type, kind, relevantActions) in backgroundActions) {
            if (type !in componentTypes || (owner != null && !type.equals(owner, ignoreCase = true))) continue
            val declaration = PrivacyDeclaration(kind, name)
            if (owner != null && observedActions.any { it in relevantActions }) {
                observed += declaration
            } else if (owner == null || actionListMayContinue) {
                uncertain += declaration
                if (owner == null || truncated) incompleteEvidence += declaration
            }
        }
    }
    if (includeExposure) {
        componentFacts.filter { it.state == FindingState.REVIEW }.forEach {
            observed += PrivacyDeclaration(exposureKinds.getValue(it.title), it.value)
        }
    }
    return ComponentDeclarations(observed, uncertain - observed, (incompleteEvidence - observed).isNotEmpty())
}

private fun InspectionFact.filterOwner(): String? {
    val position = evidence.firstOrNull {
        it.entryPath == MANIFEST_PATH && it.position.substringAfterLast('/').startsWith("intent-filter[")
    }?.position ?: return null
    return position.substringBeforeLast('/').substringAfterLast('/').substringBefore('[')
}

private val uncertainManifestChecks = setOf("package.base", "package.duplicates", "package.identity", "package.split-identity")
private val knownPermissionChecks = setOf(
    "permission.name", "permission.protection", "permission.max-sdk", "component.name", "component.export-default",
    "component.guard", "component.uri-grants",
)
private val sensitiveSpecialAccess = setOf(
    "android.permission.SYSTEM_ALERT_WINDOW", "android.permission.MANAGE_EXTERNAL_STORAGE", "android.permission.PACKAGE_USAGE_STATS",
)
private val exposureKinds = mapOf(
    "Receiver" to PrivacyDeclarationKind.EXPOSED_RECEIVER,
    "Service" to PrivacyDeclarationKind.EXPOSED_SERVICE,
    "Provider" to PrivacyDeclarationKind.EXPOSED_PROVIDER,
)
private val filterKinds = setOf(FactKind.COMPONENT, FactKind.DEEP_LINK)
private val filterTitles = setOf("Intent filter", "Deep link")
private val backgroundActions = listOf(
    Triple("Receiver", PrivacyDeclarationKind.BOOT_RECEIVER,
        setOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.LOCKED_BOOT_COMPLETED")),
    Triple("Service", PrivacyDeclarationKind.ACCESSIBILITY_SERVICE, setOf("android.accessibilityservice.AccessibilityService")),
    Triple("Service", PrivacyDeclarationKind.NOTIFICATION_LISTENER, setOf("android.service.notification.NotificationListenerService")),
)
