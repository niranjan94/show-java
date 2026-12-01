package com.njlabs.showjava.inspection

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException

internal object InspectionJson {
    const val MAX_BYTES = 4 * 1024 * 1024
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun encode(report: InspectionReport): ByteArray {
        val encoded = json.encodeToString(report.redacted()).encodeToByteArray()
        if (encoded.size > MAX_BYTES) throw InspectionLimitException("Inspection report exceeds its size limit")
        return encoded
    }

    fun decode(bytes: ByteArray): InspectionReport {
        if (bytes.size !in 1..MAX_BYTES) throw IOException("Invalid inspection report size")
        return try {
            json.decodeFromString<InspectionReport>(bytes.decodeToString()).also { report ->
                if (report.schemaVersion != 1) throw IOException("Unsupported inspection report version")
            }
        } catch (error: SerializationException) {
            throw IOException("Invalid inspection report", error)
        }
    }
}

private val credentialName =
    """(?:[\w.-]*(?:(?:access|refresh|auth|api|session|client|private|secret|signing)[_-]?(?:token|key|secret)|password|passwd|credential|authorization|api[_-]?key|token|secret)[\w.-]*)"""
private val quotedCredential = Regex("""(?is)(\b$credentialName\s*[=:]\s*)(["'])(.*?)(?:\2|\z)""")
private val unquotedCredential = Regex("""(?i)(\b$credentialName\s*[=:]\s*)(?!["'\[])([^\s&#<>"']+)""")
private val metadataTag = Regex("""(?is)<(?:[\w.-]+:)?meta-data\b[^<>]*>""")
private val credentialMetadataName = Regex("""(?i)\b(?:android:)?name\s*=\s*(["'])$credentialName\1""")
private val metadataValue = Regex("""(?is)(\b(?:android:)?(?:value|resource)\s*=\s*)(["'])(.*?)\2""")
private val uriCredentials = Regex("""(?i)([a-z][a-z0-9+.-]*://)[^/\s<>@"']+@""")
private val uriParameters = Regex("""([?&#][A-Za-z0-9._~%-]{1,128}=)[^&#\s<>"']*""")
private val httpCredential = Regex("""(?i)(\bauthorization\s*[=:]\s*)(?:Basic|Bearer)\s+[A-Za-z0-9._~+/=-]+""")
private val bearerToken = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""")
private val knownToken = Regex("""\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|(?:AKIA|ASIA)[A-Z0-9]{16}|AIza[A-Za-z0-9_-]{35}|xox[baprs]-[A-Za-z0-9-]{10,}|sk_(?:live|test)_[A-Za-z0-9]{12,}|eyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,})\b""")
private const val MASK = "[redacted]"

internal fun redactInspectionText(value: String): String {
    var result = httpCredential.replace(value) { it.groupValues[1] + MASK }
    result = bearerToken.replace(result, "Bearer $MASK")
    result = metadataTag.replace(result) { tag ->
        if (!credentialMetadataName.containsMatchIn(tag.value)) tag.value
        else metadataValue.replace(tag.value) { it.groupValues[1] + it.groupValues[2] + MASK + it.groupValues[2] }
    }
    result = quotedCredential.replace(result) { it.groupValues[1] + it.groupValues[2] + MASK + it.groupValues[2] }
    result = unquotedCredential.replace(result) { it.groupValues[1] + MASK }
    result = uriCredentials.replace(result) { it.groupValues[1] + MASK + "@" }
    result = uriParameters.replace(result) { it.groupValues[1] + MASK }
    return knownToken.replace(result, MASK)
}

private fun InspectionReport.redacted() = copy(
    displayName = redactInspectionText(displayName),
    packageName = packageName?.let(::redactInspectionText),
    version = version?.let(::redactInspectionText),
    parts = parts.map { part ->
        part.copy(
            sourceName = redactInspectionText(part.sourceName),
            splitName = part.splitName?.let(::redactInspectionText),
            dex = part.dex.map(::redactInspectionText),
            nativeLibraries = part.nativeLibraries.map { (abi, paths) ->
                redactInspectionText(abi) to paths.map(::redactInspectionText)
            }.toMap(),
            signing = part.signing?.let { it.copy(provenance = redactInspectionText(it.provenance)) },
        )
    },
    facts = facts.map { fact ->
        fact.copy(
            id = redactInspectionText(fact.id),
            title = redactInspectionText(fact.title),
            value = redactInspectionText(fact.value),
            applicability = fact.applicability?.let(::redactInspectionText),
            detail = fact.detail?.let(::redactInspectionText),
            evidence = fact.evidence.map(InspectionEvidence::redacted),
        )
    },
    findings = findings.map { finding ->
        finding.copy(
            title = redactInspectionText(finding.title),
            observed = finding.observed?.let(::redactInspectionText),
            guard = finding.guard?.let(::redactInspectionText),
            applies = finding.applies?.let(::redactInspectionText),
            why = redactInspectionText(finding.why),
            check = finding.check?.let(::redactInspectionText),
            evidence = finding.evidence.map(InspectionEvidence::redacted),
        )
    },
    coverage = coverage.map { it.copy(message = redactInspectionText(it.message)) },
)

private fun InspectionEvidence.redacted(): InspectionEvidence {
    val text = redactInspectionText(snippet)
    return copy(
        entryPath = redactInspectionText(entryPath),
        position = redactInspectionText(position),
        snippet = text,
        highlight = highlight?.let(::redactInspectionText)?.takeIf(text::contains),
    )
}
