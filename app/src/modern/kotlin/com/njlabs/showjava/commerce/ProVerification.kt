package com.njlabs.showjava.commerce

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal class ProConfiguration private constructor(val productId: String, val endpoint: URL) {
    companion object {
        fun parse(productId: String, endpoint: String): ProConfiguration? {
            if (!Regex("[a-z0-9][a-z0-9._]*").matches(productId)) return null
            val uri = runCatching { URI(endpoint) }.getOrNull() ?: return null
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null
            ) return null
            return ProConfiguration(productId, uri.toURL())
        }
    }
}

private const val MAX_VERIFIER_RESPONSE_BYTES = 4096
private const val VERIFIER_TIMEOUT_MS = 8_000

internal class HttpsProVerifier(
    private val packageName: String,
    private val configuration: ProConfiguration,
) : ProVerifier {
    override suspend fun verify(token: String): Verification = withContext(Dispatchers.IO) {
        try {
            requestVerification(token)
        } catch (_: IOException) {
            Verification.UNAVAILABLE
        }
    }

    private fun requestVerification(token: String): Verification {
        val request = JSONObject()
            .put("packageName", packageName)
            .put("productId", configuration.productId)
            .put("token", token)
            .toString().toByteArray()
        val connection = configuration.endpoint.openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = VERIFIER_TIMEOUT_MS
            connection.readTimeout = VERIFIER_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setFixedLengthStreamingMode(request.size)
            connection.doOutput = true
            connection.outputStream.use { it.write(request) }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return Verification.UNAVAILABLE
            val response = connection.inputStream.use { it.readVerifierResponse() } ?: return Verification.UNAVAILABLE
            return parseVerificationResponse(response, packageName, configuration.productId)
        } finally {
            connection.disconnect()
        }
    }
}

internal fun parseVerificationResponse(response: String, packageName: String, productId: String): Verification {
    val reader = JSONTokener(response)
    val body = try {
        val value = reader.nextValue() as? JSONObject ?: return Verification.UNAVAILABLE
        if (reader.nextClean() != '\u0000') return Verification.UNAVAILABLE
        value
    } catch (_: JSONException) {
        return Verification.UNAVAILABLE
    }
    if (body.opt("packageName") != packageName || body.opt("productId") != productId) return Verification.UNAVAILABLE
    val status = body.opt("status") as? String ?: return Verification.UNAVAILABLE
    return when (status) {
        "verified" -> Verification.VERIFIED
        "not_owned" -> Verification.NOT_OWNED
        else -> Verification.UNAVAILABLE
    }
}

private fun InputStream.readVerifierResponse(): String? {
    val bytes = ByteArray(MAX_VERIFIER_RESPONSE_BYTES + 1)
    var size = 0
    while (size < bytes.size) {
        val count = read(bytes, size, bytes.size - size)
        if (count == -1) return String(bytes, 0, size, Charsets.UTF_8)
        size += count
    }
    return null
}
