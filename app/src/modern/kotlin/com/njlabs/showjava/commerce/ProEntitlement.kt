package com.njlabs.showjava.commerce

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

internal enum class PurchaseState { PURCHASED, PENDING, UNKNOWN }

internal class ProPurchase(
    val packageName: String,
    val products: List<String>,
    val token: String,
    val state: PurchaseState,
    val acknowledged: Boolean,
)

internal interface ProBilling {
    suspend fun queryPurchases(): List<ProPurchase>?
    suspend fun acknowledge(token: String): Boolean
}

internal fun interface ProVerifier {
    suspend fun verify(token: String): Verification
}

internal enum class Verification { VERIFIED, NOT_OWNED, UNAVAILABLE }

internal interface ProEntitlementStore {
    suspend fun read(): String?
    suspend fun write(fingerprint: String?): Boolean
}

internal enum class ProStatus { DISABLED, CHECKING, NO_PURCHASE, PENDING, VERIFIED, CHECK_FAILED, SAVE_FAILED, ACK_FAILED }

internal data class ProState(val active: Boolean, val status: ProStatus)

internal class ProEntitlement(
    private val packageName: String,
    private val productId: String,
    private val billing: ProBilling,
    private val verifier: ProVerifier,
    private val store: ProEntitlementStore,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(ProState(active = false, ProStatus.CHECKING))
    val state = mutableState.asStateFlow()
    private var fingerprint: String? = null
    private var storeLoaded = false
    private var revocationPending = false

    suspend fun reconcile() = mutex.withLock {
        loadEntitlement()
        val purchases = billing.queryPurchases()
        if (purchases == null) {
            if (revocationPending) saveEntitlement(null)
            publish(ProStatus.CHECK_FAILED)
        } else {
            processPurchases(purchases.forPro(), completeInventory = true)
        }
    }

    suspend fun processUpdate(purchases: List<ProPurchase>) = mutex.withLock {
        val matching = purchases.forPro()
        if (matching.isEmpty()) return@withLock
        loadEntitlement()
        processPurchases(matching, completeInventory = false)
    }

    private fun List<ProPurchase>.forPro() = filter { it.packageName == packageName && productId in it.products }

    private suspend fun loadEntitlement() {
        if (storeLoaded) return
        fingerprint = store.read()
        storeLoaded = true
        publish(ProStatus.CHECKING)
    }

    private suspend fun processPurchases(purchases: List<ProPurchase>, completeInventory: Boolean) {
        val verifiedPurchases = mutableListOf<ProPurchase>()
        var verificationUnavailable = purchases.any { it.state == PurchaseState.UNKNOWN }
        var cachedPurchaseRejected = false
        val candidates = purchases.filter { it.state == PurchaseState.PURCHASED }.distinctBy { it.token }
        for (purchase in candidates) {
            val verdict = if (purchase.token.isBlank()) Verification.UNAVAILABLE else verifier.verify(purchase.token)
            when (verdict) {
                Verification.VERIFIED -> verifiedPurchases.add(purchase)
                Verification.NOT_OWNED -> {
                    if (sha256(purchase.token) == fingerprint) cachedPurchaseRejected = true
                }
                Verification.UNAVAILABLE -> verificationUnavailable = true
            }
        }

        if (verifiedPurchases.isNotEmpty()) {
            grantAndAcknowledge(verifiedPurchases, cachedPurchaseRejected)
            return
        }

        if ((cachedPurchaseRejected || completeInventory && !verificationUnavailable) && !saveEntitlement(null)) {
            publish(ProStatus.SAVE_FAILED)
            return
        }
        publish(when {
            verificationUnavailable -> ProStatus.CHECK_FAILED
            purchases.any { it.state == PurchaseState.PENDING } -> ProStatus.PENDING
            fingerprint != null -> ProStatus.VERIFIED
            else -> ProStatus.NO_PURCHASE
        })
    }

    private suspend fun grantAndAcknowledge(purchases: List<ProPurchase>, cachedPurchaseRejected: Boolean) {
        val fingerprints = purchases.map { sha256(it.token) }
        val updated = fingerprint?.takeIf { it in fingerprints } ?: fingerprints.first()
        if (!saveEntitlement(updated)) {
            if (cachedPurchaseRejected) saveEntitlement(null)
            publish(ProStatus.SAVE_FAILED)
            return
        }
        publish(ProStatus.VERIFIED)
        var acknowledged = true
        for (purchase in purchases) {
            if (!purchase.acknowledged && !billing.acknowledge(purchase.token)) acknowledged = false
        }
        if (!acknowledged) publish(ProStatus.ACK_FAILED)
    }

    private suspend fun saveEntitlement(updated: String?): Boolean {
        if (updated == fingerprint && !revocationPending) return true
        val saved = store.write(updated)
        if (saved || updated == null) fingerprint = updated
        revocationPending = !saved && (revocationPending || updated == null)
        return saved
    }

    private fun publish(status: ProStatus) {
        mutableState.value = ProState(active = fingerprint != null, status)
    }
}

internal fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).toHexString()
