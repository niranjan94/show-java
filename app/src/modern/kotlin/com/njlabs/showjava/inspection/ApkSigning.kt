package com.njlabs.showjava.inspection

import com.android.apksig.ApkVerifier
import com.android.apksig.apk.ApkFormatException
import com.android.apksig.apk.ApkSigningBlockNotFoundException
import com.android.apksig.apk.ApkUtils
import com.android.apksig.util.DataSink
import com.android.apksig.util.DataSource
import com.android.apksig.util.DataSources
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.CertificateFactory

internal class SigningReadBudget {
    private var remaining = 512L * 1024 * 1024
    private var remainingInflated = 128L * 1024 * 1024

    @Synchronized
    fun consume(size: Long) {
        if (size > remaining) throw InspectionLimitException("Signature verification exceeds the read limit")
        remaining -= size
    }

    fun consumeInflated(size: Int) {
        if (size > remainingInflated) throw InspectionLimitException("Legacy signature verification exceeds the inflated byte limit")
        remainingInflated -= size
    }
}

internal fun inspectSigning(
    apk: BoundedApk,
    file: File,
    budget: SigningReadBudget,
    checkpoint: () -> Unit,
    verify: Boolean,
): SigningIdentity {
    val metadata = apk.names.filter { certificateBlock.matches(it) && it !in apk.duplicates }.take(16)
    if (verify && apk.duplicates.isEmpty()) {
        try {
            val stamp = apk.read(ApkUtils.SOURCE_STAMP_CERTIFICATE_HASH_ZIP_ENTRY_NAME, 32)
            if (stamp != null && stamp.size != 32) throw IOException("Invalid source stamp certificate hash")
            val verified = RandomAccessFile(file, "r").use { handle ->
                val source = SigningDataSource(DataSources.asDataSource(handle), budget, checkpoint)
                if (!hasModernSignature(source)) {
                    if (metadata.isEmpty()) return@use null
                    // The v1 verifier inflates ZIP contents internally.
                    apk.validateLegacySigningEntries(budget::consumeInflated)
                }
                ApkVerifier.Builder(source).setMinCheckedPlatformVersion(29).setMaxCheckedPlatformVersion(37).build().verify()
            }
            verified?.let(::signerIdentity)?.let { return it }
        } catch (_: IOException) {
        } catch (_: ApkFormatException) {
        } catch (_: GeneralSecurityException) {
        } catch (_: IndexOutOfBoundsException) {
        } catch (_: IllegalArgumentException) {
        }
    }
    val observations = metadata.flatMap { entry ->
        checkpoint()
        val bytes = try {
            apk.read(entry, 256 * 1024)
        } catch (_: InspectionLimitException) {
            null
        } catch (_: IOException) {
            null
        }
        if (bytes == null) {
            emptyList()
        } else {
            try {
                CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(bytes))
                    .take(16).map { sha256(it.encoded) }
            } catch (_: GeneralSecurityException) {
                emptyList()
            }
        }
    }.distinct().sorted()
    return if (observations.isEmpty()) {
        SigningIdentity(SigningStatus.UNAVAILABLE, emptyList(), "No signer could be confirmed")
    } else {
        SigningIdentity(SigningStatus.OBSERVED_ONLY, observations, "Certificates in a v1 signature container")
    }
}

private fun hasModernSignature(source: SigningDataSource): Boolean {
    val block = try {
        ApkUtils.findApkSigningBlock(source).contents
    } catch (_: ApkSigningBlockNotFoundException) {
        return false
    }
    val pairsEnd = block.size() - 24
    var offset = 8L
    var pairs = 0
    while (offset < pairsEnd) {
        if (++pairs > 128 || pairsEnd - offset < 12) throw IOException("Invalid APK signature pairs")
        val header = block.getByteBuffer(offset, 12).order(ByteOrder.LITTLE_ENDIAN)
        val size = header.getLong()
        if (size < 4 || size > pairsEnd - offset - 8) throw IOException("Invalid APK signature pair length")
        val id = header.getInt()
        if (id == 0x7109871a || id == 0xf05368c0.toInt()) return true
        offset += 8 + size
    }
    return false
}

private fun signerIdentity(result: ApkVerifier.Result): SigningIdentity? {
    if (result.isVerified) {
        val schemes = buildList {
            if (result.isVerifiedUsingV1Scheme) add("v1")
            if (result.isVerifiedUsingV2Scheme) add("v2")
            if (result.isVerifiedUsingV3Scheme) add("v3")
            if (result.isVerifiedUsingV31Scheme) add("v3.1")
        }
        val signers = result.signerCertificates.filterNotNull().take(33)
        if (signers.size > 32) throw InspectionLimitException("Signer count exceeds the scan limit")
        if (signers.isNotEmpty()) {
            return SigningIdentity(
                SigningStatus.VERIFIED,
                signers.map { sha256(it.encoded) }.distinct().sorted(),
                "APK signature " + schemes.joinToString(", ") + " verified for API 29–37",
                lineageResolved = result.warnings.none { it.issue.name.contains("LINEAGE") },
            )
        }
    }
    val (scheme, observed) = listOf(
        "v3.1" to result.v31SchemeSigners.mapNotNull { it.certificate },
        "v3" to result.v3SchemeSigners.mapNotNull { it.certificate },
        "v2" to result.v2SchemeSigners.mapNotNull { it.certificate },
        "v1" to result.v1SchemeSigners.mapNotNull { it.certificate },
    ).firstOrNull { it.second.isNotEmpty() } ?: return null
    if (observed.size > 32) throw InspectionLimitException("Signer count exceeds the scan limit")
    return SigningIdentity(SigningStatus.OBSERVED_ONLY, observed.map { sha256(it.encoded) }.distinct().sorted(),
        "APK signature " + scheme, signerSetKnown = true)
}

private class SigningDataSource(
    source: DataSource,
    budget: SigningReadBudget,
    checkpoint: () -> Unit,
) : DataSource {
    private val source = source
    private val budget = budget
    private val checkpoint = checkpoint

    override fun size(): Long = source.size()

    override fun feed(offset: Long, size: Long, sink: DataSink) {
        var remaining = size
        var current = offset
        while (remaining > 0) {
            checkpoint()
            val count = minOf(remaining, 64L * 1024)
            budget.consume(count)
            source.feed(current, count, sink)
            current += count
            remaining -= count
        }
    }

    override fun getByteBuffer(offset: Long, size: Int): ByteBuffer {
        checkpoint()
        if (size > 16 * 1024 * 1024) throw InspectionLimitException("Signature buffer exceeds the scan limit")
        budget.consume(size.toLong())
        return source.getByteBuffer(offset, size)
    }

    override fun copyTo(offset: Long, size: Int, destination: ByteBuffer) {
        checkpoint()
        if (size > 16 * 1024 * 1024) throw InspectionLimitException("Signature buffer exceeds the scan limit")
        budget.consume(size.toLong())
        source.copyTo(offset, size, destination)
    }

    override fun slice(offset: Long, size: Long): DataSource = SigningDataSource(source.slice(offset, size), budget, checkpoint)
}

internal fun apkFingerprint(file: File, expectedSize: Long, checkpoint: () -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var remaining = expectedSize
    file.inputStream().use { input ->
        while (true) {
            checkpoint()
            val count = input.read(buffer)
            if (count == -1) break
            if (count == 0 || count > remaining) throw IOException("APK changed during inspection")
            remaining -= count
            digest.update(buffer, 0, count)
        }
    }
    if (remaining != 0L) throw IOException("APK changed during inspection")
    return digest.digest().asHex()
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).asHex()

private fun ByteArray.asHex(): String = buildString(size * 2) {
    val digits = "0123456789abcdef"
    for (byte in this@asHex) {
        val value = byte.toInt() and 0xff
        append(digits[value ushr 4])
        append(digits[value and 0x0f])
    }
}

private val certificateBlock = Regex("META-INF/[^/]+\\.(RSA|DSA|EC)", RegexOption.IGNORE_CASE)
