package com.njlabs.showjava.inspection

import java.io.IOException

private const val NETWORK_REFERENCE = "https://developer.android.com/privacy-and-security/security-config"
private const val RESOURCE_TABLE_LIMIT = 20 * 1024 * 1024
private const val RESOURCE_XML_PATH = "res/"
private const val CLEARTEXT = "cleartextTrafficPermitted"
private val configurationArea = InspectionArea.CONFIGURATION

internal fun inspectNetworkSettings(
    archives: List<ScannedApk>,
    base: ScannedApk?,
    sdk: SdkContext,
    sink: InspectionFacts,
    budget: ApkArchiveBudget,
    checkpoint: () -> Unit,
    complete: Boolean,
) {
    val resolver = NetworkResources(archives, budget, checkpoint)
    for (archive in archives) {
        checkpoint()
        val app = archive.app ?: continue
        val reference = app.android("networkSecurityConfig")?.takeUnless { it.resourceId == 0L || it.text == "@null" }
        val declared = app.android("usesCleartextTraffic")
        val baseDeclaration = archive == base
        val isEffective = baseDeclaration && complete
        if (reference != null || declared != null || baseDeclaration) {
            manifestCleartext(archive, app, reference != null, declared, sdk, isEffective, sink)
        }
        if (reference == null) continue
        val manifest = archive.evidence(app, "android:networkSecurityConfig")
        sink.fact(semanticId(archive.rawSplitName, "network.config"), configurationArea, "Network Security Configuration",
            reference.text, archive.part.ordinal, "Android API 24+",
            if (isEffective) "Application configuration declaration" else "Per-part declaration",
            listOf(manifest), FactKind.NETWORK)
        val resolved = resolver.resolve(reference, archive)
        if (!resolved.exhaustive || resolved.candidates.isEmpty()) {
            sink.unresolved("network.resource", configurationArea,
                "The declared Network Security Configuration could not be fully resolved across this APK set.",
                archive.part.ordinal, listOf(manifest), NETWORK_REFERENCE)
        }
        val unmatchedDefault = resolved.candidates.none { it.configuration == ResourceConfiguration(0, false) }
        if (unmatchedDefault && resolved.candidates.isNotEmpty()) {
            sink.unresolved("network.resource-default", configurationArea,
                "No default resource variant is available. Some configurations may lack a resolvable policy.",
                archive.part.ordinal, listOf(manifest), NETWORK_REFERENCE)
        }
        val ambiguous = resolved.candidates.groupBy { it.configuration }.values.any { matches -> matches.size > 1 }
        if (ambiguous) {
            sink.unresolved("network.resource-variants", configurationArea,
                "Some resource variants overlap or require device configuration to select.", archive.part.ordinal,
                listOf(manifest), NETWORK_REFERENCE)
        }
        if (!isEffective) {
            sink.unresolved("network.effective-policy", configurationArea,
                "Effective app policy is unresolved for this declaration.", archive.part.ordinal, listOf(manifest), NETWORK_REFERENCE)
        }
        for (candidate in resolved.candidates) {
            checkpoint()
            val resource = try {
                val source = candidate.archive.input.file ?: throw IOException()
                BoundedApk.open(source, budget, checkpoint).use { apk ->
                    val bytes = apk.read(candidate.path, XML_LIMIT) ?: throw IOException()
                    parseApkXml(bytes, checkpoint).also { xml ->
                        if (xml.root.name != "network-security-config") throw IOException("Invalid network configuration root")
                    }
                }
            } catch (error: InspectionLimitException) {
                throw error
            } catch (_: IOException) {
                sink.unresolved("network.resource-xml", configurationArea, "A network configuration XML file is unreadable.",
                    candidate.archive.part.ordinal, listOf(manifest), NETWORK_REFERENCE)
                continue
            }
            val upperSdk = if (candidate.configuration.other || ambiguous || !resolved.exhaustive) null else {
                resolved.candidates.map { it.configuration }.filter { !it.other && it.sdk > candidate.configuration.sdk }.minOfOrNull { it.sdk }?.minus(1)
            }
            val deviceAlternatives = resolved.candidates.any { it.configuration.other }
            val variant = NetworkPolicy(candidate, resource, manifest, sdk, upperSdk, deviceAlternatives,
                isEffective && !ambiguous && resolved.exhaustive, sink, checkpoint)
            variant.inspect()
        }
    }
}

private fun manifestCleartext(
    archive: ScannedApk,
    app: ApkXmlNode,
    hasResource: Boolean,
    declared: ApkValue?,
    sdk: SdkContext,
    effective: Boolean,
    sink: InspectionFacts,
) {
    if (declared == null && hasResource && sdk.min != null && sdk.min >= 24) return
    val evidence = listOf(archive.evidence(app, "android:usesCleartextTraffic"))
    val minimum = maxOf(23, sdk.min ?: 23)
    val superseded = hasResource && minimum >= 24
    val maximum = 23.takeIf { hasResource && !superseded }
    val ignored = sdk.target != null && sdk.target >= 38
    val ranges = if (declared == null) platformCleartext(sdk.target, minimum, maximum)
    else listOf(CleartextSetting(declared.boolean, minimum, maximum))
    val title = "Manifest cleartext traffic"
    for ((allowed, firstApi, lastApi) in ranges) {
        val applies = when {
            superseded -> "Superseded on Android API 24+"
            hasResource -> "Android API 23 with a Network Security Configuration"
            ignored -> "Ignored for apps targeting Android API 38+"
            else -> androidApis(firstApi, lastApi) + " · network stacks that honor this policy"
        }
        val observed = when (allowed) {
            true -> "Allowed"
            false -> "Disallowed"
            null -> declared?.text ?: "Unresolved"
        }
        val state = when {
            allowed == null -> FindingState.NOT_CHECKED
            effective && !superseded && !ignored && allowed -> FindingState.REVIEW
            else -> FindingState.INFO
        }
        sink.fact(semanticId(archive.rawSplitName, "network.manifest-cleartext"), configurationArea, title, observed,
            archive.part.ordinal, applies,
            if (declared == null) "Platform default" else if (effective) "Manifest declaration" else "Per-part declaration",
            evidence, FactKind.NETWORK, state = state)
        if (allowed == null) {
            sink.unresolved("network.manifest-cleartext", configurationArea, "The manifest cleartext policy is unresolved.",
                archive.part.ordinal, evidence, NETWORK_REFERENCE)
        } else if (effective) {
            sink.finding("network.cleartext", configurationArea, state, title, observed, null, applies,
                "This manifest policy affects network components that honor Android's cleartext setting.",
                if (state == FindingState.REVIEW) "Check whether the app can use HTTPS for these connections." else null,
                evidence, NETWORK_REFERENCE)
        }
    }
}

private data class CleartextSetting(val allowed: Boolean?, val minimum: Int, val maximum: Int?)

private fun platformCleartext(target: Int?, minimum: Int, maximum: Int?): List<CleartextSetting> {
    if ((maximum != null && maximum < 28) || (target != null && target < 28)) {
        return listOf(CleartextSetting(true, minimum, maximum))
    }
    val modernDefault = target?.let { false }
    return if (minimum >= 28) listOf(CleartextSetting(modernDefault, minimum, maximum))
    else listOf(CleartextSetting(true, minimum, 27), CleartextSetting(modernDefault, 28, maximum))
}

private fun androidApis(minimum: Int, maximum: Int?): String = when (maximum) {
    null -> "Android API $minimum+"
    minimum -> "Android API $minimum"
    else -> "Android API $minimum–$maximum"
}

private data class NetworkCandidate(val archive: ScannedApk, val path: String, val configuration: ResourceConfiguration)
private data class NetworkResolution(val candidates: List<NetworkCandidate>, val exhaustive: Boolean)

private class NetworkResources(
    private val archives: List<ScannedApk>,
    private val budget: ApkArchiveBudget,
    private val checkpoint: () -> Unit,
) {
    fun resolve(reference: ApkValue, origin: ScannedApk): NetworkResolution {
        val scope = archives.filter { archive ->
            val split = archive.rawSplitName
            val parent = archive.manifest?.root?.get("configForSplit")?.text?.ifEmpty { null }
            archive == origin || archive.part.role == PartRole.BASE ||
                (parent != null && parent == origin.rawSplitName) ||
                (origin.part.role == PartRole.BASE && split?.startsWith("config.") == true && parent == null)
        }
        val references = ArrayDeque<Pending>()
        references += Pending(reference, ResourceConfiguration(0, false), emptySet())
        val result = linkedSetOf<NetworkCandidate>()
        var exhaustive = true
        var examined = 0
        while (references.isNotEmpty()) {
            checkpoint()
            if (++examined > 96) throw InspectionLimitException("Network resource references exceed the scan limit")
            val pending = references.removeFirst()
            val raw = pending.value
            val target = raw.resourceId
            if (target != null && (target in pending.seen || pending.seen.size >= 6)) {
                exhaustive = false
                continue
            }
            var found = false
            for (archive in scope) {
                val file = archive.input.file ?: continue
                try {
                    BoundedApk.open(file, budget, checkpoint).use { apk ->
                        if (target != null) {
                            val table = apk.read("resources.arsc", RESOURCE_TABLE_LIMIT) ?: return@use
                            for (res in lookupApkResource(table, target, checkpoint)) {
                                found = true
                                val config = pending.configuration.combine(res.configuration)
                                val value = res.value
                                if (value == null) {
                                    exhaustive = false
                                } else if (value.resourceId != null) {
                                    references += Pending(value, config, pending.seen + target)
                                } else if (value.text.startsWith(RESOURCE_XML_PATH) && value.text in apk.names &&
                                    value.text !in apk.duplicates
                                ) {
                                    result += NetworkCandidate(archive, value.text, config)
                                } else {
                                    exhaustive = false
                                }
                            }
                        } else {
                            val name = raw.text.removePrefix("@xml/").takeIf {
                                raw.text.startsWith("@xml/") && it.matches(resourceName)
                            } ?: return@use
                            for (entry in apk.names) {
                                val matches = xmlFile.matchEntire(entry) ?: continue
                                if (matches.groupValues[2] != name) continue
                                found = true
                                if (entry in apk.duplicates) {
                                    exhaustive = false
                                    continue
                                }
                                val qualifiers = matches.groupValues[1].trimStart('-').split('-').filter(String::isNotEmpty)
                                val sdk = qualifiers.firstNotNullOfOrNull { it.removePrefix("v").takeIf { _ -> it.startsWith('v') }?.toIntOrNull() }
                                val config = ResourceConfiguration(sdk ?: 0, qualifiers.any { !it.matches(sdkQualifier) })
                                result += NetworkCandidate(archive, entry, pending.configuration.combine(config))
                            }
                        }
                    }
                } catch (error: InspectionLimitException) {
                    throw error
                } catch (_: IOException) {
                    exhaustive = false
                }
                if (result.size > 48) throw InspectionLimitException("Network resource file count exceeds the scan limit")
            }
            if (!found) exhaustive = false
        }
        return NetworkResolution(result.toList(), exhaustive)
    }

    private data class Pending(val value: ApkValue, val configuration: ResourceConfiguration, val seen: Set<Long>)
}

private class NetworkPolicy(
    private val candidate: NetworkCandidate,
    private val document: ApkXml,
    private val manifest: InspectionEvidence,
    private val sdk: SdkContext,
    private val upperSdk: Int?,
    deviceAlternatives: Boolean,
    private val effective: Boolean,
    private val sink: InspectionFacts,
    private val checkpoint: () -> Unit,
) {
    private val ordinal = candidate.archive.part.ordinal
    private val root = document.root
    private val actualMinimum = maxOf(24, sdk.min ?: 24, candidate.configuration.sdk)
    private val appliesToSupportedVersion = upperSdk == null || upperSdk >= actualMinimum
    private val qualifier = candidate.configuration.description + if (deviceAlternatives && !candidate.configuration.other) " fallback" else ""

    private fun applicability(minimum: Int, maximum: Int?): String =
        (if (appliesToSupportedVersion) androidApis(minimum, maximum) else "Superseded on supported Android versions") + " · " + qualifier

    fun inspect() {
        val baseConfigs = root.children.filter { it.name == "base-config" }
        if (baseConfigs.size > 1) {
            sink.unresolved("network.base-config", configurationArea, "Multiple base network policies are declared in one file.",
                ordinal, listOf(manifest, evidence(baseConfigs.first())), NETWORK_REFERENCE)
            return
        }
        val baseConfig = baseConfigs.firstOrNull()
        val default = Policy(null, baseConfig ?: root, "Platform default", usesDefault = true)
        val base = baseConfig?.let { policy(it, default) } ?: default
        emit("Base network policy", "default", base, baseConfig ?: root, null)
        for (child in root.children) {
            checkpoint()
            when (child.name) {
                "domain-config" -> inspectDomain(child, base, 0)
                "debug-overrides" -> {
                    val trust = child.children.firstOrNull { it.name == "trust-anchors" }
                    if (trust != null) sink.fact(semanticId(candidate.archive.rawSplitName, candidate.path, "debug-overrides"),
                        configurationArea, "Debug trust override", "Custom debug trust anchors", ordinal,
                        applicability(actualMinimum, upperSdk), "Applies when the application is debuggable", listOf(manifest, evidence(trust)),
                        FactKind.NETWORK)
                }
            }
        }
    }

    private fun inspectDomain(config: ApkXmlNode, inherited: Policy, depth: Int) {
        checkpoint()
        if (depth >= 32) throw InspectionLimitException("Network configuration nesting exceeds the scan limit")
        val state = policy(config, inherited)
        for (node in config.children) {
            checkpoint()
            when (node.name) {
                "domain" -> {
                    val name = node.text.trim().lowercase()
                    val include = node["includeSubdomains"]
                    if (!name.matches(domainName) || (include != null && include.boolean == null)) {
                        sink.unresolved("network.domain", configurationArea, "A domain name or subdomain setting could not be resolved.",
                            ordinal, listOf(manifest, evidence(node, "includeSubdomains")), NETWORK_REFERENCE)
                        continue
                    }
                    val scope = if (include?.boolean == true) name + " and subdomains" else name
                    emit("Domain network policy", name, state, node, scope)
                }
                "domain-config" -> inspectDomain(node, state, depth + 1)
            }
        }
    }

    private fun policy(node: ApkXmlNode, inherited: Policy): Policy =
        node[CLEARTEXT]?.let { Policy(it.boolean, node, "Explicit resource policy") }
            ?: if (inherited.usesDefault) inherited else inherited.copy(source = "Inherited resource policy")

    private fun emit(title: String, identity: String, state: Policy, node: ApkXmlNode, scope: String?) {
        val sources = buildList {
            add(manifest)
            add(evidence(node, if (node.name == "domain") "includeSubdomains" else CLEARTEXT))
            if (state.origin != node) add(evidence(state.origin, CLEARTEXT))
        }
        val detail = state.source + if (effective) "" else " · Resource declaration"
        val ranges = if (state.usesDefault) platformCleartext(sdk.target, actualMinimum, upperSdk)
        else listOf(CleartextSetting(state.allowed, actualMinimum, upperSdk))
        for ((allowed, firstApi, lastApi) in ranges) {
            val decision = when (allowed) {
                true -> "Cleartext allowed"
                false -> "Cleartext disallowed"
                null -> "Cleartext policy unresolved"
            }
            val observed = scope?.let { it + " · " + decision } ?: decision
            val applies = applicability(firstApi, lastApi)
            val findingState = when {
                allowed == null -> FindingState.NOT_CHECKED
                effective && appliesToSupportedVersion && allowed -> FindingState.REVIEW
                else -> FindingState.INFO
            }
            sink.fact(semanticId(candidate.archive.rawSplitName, "network.policy", identity, candidate.configuration.description),
                configurationArea, title, observed, ordinal, applies, detail, sources, FactKind.NETWORK, state = findingState)
            if (allowed == null) {
                sink.unresolved("network.cleartext", configurationArea, "The resource cleartext value could not be resolved.",
                    ordinal, sources, NETWORK_REFERENCE)
            } else {
                sink.finding("network.cleartext", configurationArea, findingState, title, observed, scope, applies,
                    if (allowed) "This network policy permits unencrypted connections for the indicated scope."
                    else "This network policy disallows cleartext connections for network stacks that honor Android's policy.",
                    if (findingState == FindingState.REVIEW) "Check whether these destinations can require HTTPS." else null,
                    sources, NETWORK_REFERENCE, ordinal)
            }
        }
    }

    private fun evidence(node: ApkXmlNode, highlight: String? = null): InspectionEvidence =
        xmlEvidence(ordinal, candidate.path, node, document.binary, highlight)

    private data class Policy(val allowed: Boolean?, val origin: ApkXmlNode, val source: String, val usesDefault: Boolean = false)
}

private fun ResourceConfiguration.combine(other: ResourceConfiguration): ResourceConfiguration =
    ResourceConfiguration(maxOf(sdk, other.sdk), this.other || other.other)

private val resourceName = Regex("[a-zA-Z0-9_]{1,128}")
private val sdkQualifier = Regex("v[0-9]+")
private val xmlFile = Regex("res/xml(-[^/]+)?/([A-Za-z0-9_]+)\\.xml")
private val domainName = Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")
