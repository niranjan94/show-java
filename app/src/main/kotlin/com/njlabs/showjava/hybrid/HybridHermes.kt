package com.njlabs.showjava.hybrid

import com.njlabs.showjava.hybrid.hermes.HermesDecoder
import java.io.IOException

internal const val HYBRID_HERMES_PAGE_SIZE = 64

internal data class HybridHermesFunction(val id: Int, val name: String, val offset: Long, val size: Int)

internal data class HybridHermesPage(
    val functions: List<HybridHermesFunction>,
    val total: Int,
    val nextStart: Int?,
)

internal enum class HybridHermesFailure {
    UNSUPPORTED_FORM, UNSUPPORTED_VERSION, UNAVAILABLE, MALFORMED, LIMIT, INTERRUPTED,
}

internal class HybridHermesException(val reason: HybridHermesFailure, cause: Throwable? = null) :
    IOException(reason.name, cause)

internal fun supportsHermes(version: Long): Boolean = HermesDecoder.supports(version)

internal fun HybridArtifact.requireHermesVersion(): Int {
    if (kind != HybridKind.HERMES || hermesForm == HermesForm.TRUNCATED || hermesVersion == null) {
        throw HybridHermesException(HybridHermesFailure.MALFORMED)
    }
    if (hermesForm != HermesForm.EXECUTION) throw HybridHermesException(HybridHermesFailure.UNSUPPORTED_FORM)
    if (!supportsHermes(hermesVersion)) throw HybridHermesException(HybridHermesFailure.UNSUPPORTED_VERSION)
    return hermesVersion.toInt()
}
