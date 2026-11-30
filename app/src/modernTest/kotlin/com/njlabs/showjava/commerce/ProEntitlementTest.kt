package com.njlabs.showjava.commerce

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProEntitlementTest {
    private val billing = FakeBilling()
    private val verifier = FakeVerifier()
    private val store = FakeStore()
    private val pro = repository()

    @Test
    fun restoresVerifiedPurchaseAndPersistsBeforeAcknowledging() = runBlocking {
        billing.purchases = listOf(purchase())
        verifier.verdicts[TOKEN] = Verification.VERIFIED
        billing.onAcknowledge = {
            assertEquals(sha256(TOKEN), store.saved)
            assertTrue(pro.state.value.active)
        }

        pro.reconcile()

        assertEquals(ProState(true, ProStatus.VERIFIED), pro.state.value)
        assertEquals(listOf(TOKEN), verifier.calls)
        assertEquals(listOf(TOKEN), billing.acknowledgments)
    }

    @Test
    fun acknowledgedPurchaseStillRequiresVerification() = runBlocking {
        billing.purchases = listOf(purchase(acknowledged = true))
        verifier.verdicts[TOKEN] = Verification.VERIFIED

        pro.reconcile()

        assertTrue(pro.state.value.active)
        assertEquals(listOf(TOKEN), verifier.calls)
        assertTrue(billing.acknowledgments.isEmpty())
    }

    @Test
    fun pendingUnrelatedAndUnknownPurchasesCannotGrantEntitlement() = runBlocking {
        billing.purchases = listOf(
            purchase(packageName = "other.app"),
            purchase(products = listOf("other_product")),
            purchase(state = PurchaseState.PENDING),
        )

        pro.reconcile()
        assertEquals(ProState(false, ProStatus.PENDING), pro.state.value)

        billing.purchases = listOf(purchase(state = PurchaseState.UNKNOWN))
        pro.reconcile()
        assertEquals(ProState(false, ProStatus.CHECK_FAILED), pro.state.value)

        assertTrue(verifier.calls.isEmpty())
        assertTrue(billing.acknowledgments.isEmpty())
        assertNull(store.saved)
    }

    @Test
    fun completedPendingPurchaseIsHandledFromPlayUpdate() = runBlocking {
        billing.purchases = listOf(purchase(state = PurchaseState.PENDING))
        pro.reconcile()
        verifier.verdicts[TOKEN] = Verification.VERIFIED

        pro.processUpdate(listOf(purchase()))

        assertEquals(ProState(true, ProStatus.VERIFIED), pro.state.value)
        assertEquals(listOf(TOKEN), billing.acknowledgments)
    }

    @Test
    fun emptyOrUnrelatedPartialUpdateDoesNotRevokeActivePro() = runBlocking {
        store.saved = sha256(TOKEN)
        billing.purchases = null
        pro.reconcile()

        pro.processUpdate(emptyList())
        pro.processUpdate(listOf(purchase(products = listOf("other_product"))))

        assertEquals(ProState(true, ProStatus.CHECK_FAILED), pro.state.value)
        assertEquals(sha256(TOKEN), store.saved)
    }

    @Test
    fun verifiedEntitlementSurvivesRestartAndTransientPlayOrVerifierFailures() = runBlocking {
        billing.purchases = listOf(purchase(acknowledged = true))
        verifier.verdicts[TOKEN] = Verification.VERIFIED
        pro.reconcile()
        billing.purchases = null

        val restarted = repository()
        restarted.reconcile()
        assertEquals(ProState(true, ProStatus.CHECK_FAILED), restarted.state.value)

        billing.purchases = listOf(purchase(acknowledged = true))
        verifier.verdicts[TOKEN] = Verification.UNAVAILABLE
        restarted.reconcile()
        assertEquals(ProState(true, ProStatus.CHECK_FAILED), restarted.state.value)
        assertEquals(sha256(TOKEN), store.saved)
    }

    @Test
    fun unavailableVerifierDoesNotCreateNewEntitlement() = runBlocking {
        billing.purchases = listOf(purchase())

        pro.reconcile()

        assertEquals(ProState(false, ProStatus.CHECK_FAILED), pro.state.value)
        assertTrue(billing.acknowledgments.isEmpty())
        assertNull(store.saved)
    }

    @Test
    fun completeEmptyInventoryRevokesAndPersistsTheRevocation() = runBlocking {
        store.saved = sha256(TOKEN)
        billing.purchases = emptyList()

        pro.reconcile()

        assertEquals(ProState(false, ProStatus.NO_PURCHASE), pro.state.value)
        assertNull(store.saved)
        billing.purchases = null
        val restarted = repository()
        restarted.reconcile()
        assertFalse(restarted.state.value.active)
    }

    @Test
    fun explicitRejectionOfCachedTokenRevokesEvenWhenAnotherTokenCannotBeChecked() = runBlocking {
        store.saved = sha256(TOKEN)
        billing.purchases = listOf(purchase(), purchase(token = "another-token"))
        verifier.verdicts[TOKEN] = Verification.NOT_OWNED

        pro.reconcile()

        assertEquals(ProState(false, ProStatus.CHECK_FAILED), pro.state.value)
        assertNull(store.saved)
        assertTrue(billing.acknowledgments.isEmpty())
    }

    @Test
    fun newVerifiedTokenCanReplaceRejectedEntitlement() = runBlocking {
        val replacement = "replacement-token"
        store.saved = sha256(TOKEN)
        billing.purchases = listOf(purchase(), purchase(token = replacement))
        verifier.verdicts[TOKEN] = Verification.NOT_OWNED
        verifier.verdicts[replacement] = Verification.VERIFIED

        pro.reconcile()

        assertEquals(sha256(replacement), store.saved)
        assertEquals(listOf(replacement), billing.acknowledgments)
    }

    @Test
    fun failedReplacementCannotKeepExplicitlyRejectedEntitlementActive() = runBlocking {
        val replacement = "replacement-token"
        store.saved = sha256(TOKEN)
        store.writesSucceed = false
        billing.purchases = listOf(purchase(), purchase(token = replacement))
        verifier.verdicts[TOKEN] = Verification.NOT_OWNED
        verifier.verdicts[replacement] = Verification.VERIFIED

        pro.reconcile()

        assertEquals(ProState(false, ProStatus.SAVE_FAILED), pro.state.value)
        assertTrue(billing.acknowledgments.isEmpty())
    }

    @Test
    fun acknowledgmentFailureKeepsEntitlementAndCanBeRetried() = runBlocking {
        billing.purchases = listOf(purchase())
        billing.acknowledgmentSucceeds = false
        verifier.verdicts[TOKEN] = Verification.VERIFIED

        pro.reconcile()
        assertEquals(ProState(true, ProStatus.ACK_FAILED), pro.state.value)
        assertEquals(sha256(TOKEN), store.saved)

        billing.acknowledgmentSucceeds = true
        pro.reconcile()
        assertEquals(ProState(true, ProStatus.VERIFIED), pro.state.value)
        assertEquals(listOf(TOKEN, TOKEN), billing.acknowledgments)
    }

    @Test
    fun failedGrantWriteDoesNotAcknowledgeOrActivate() = runBlocking {
        billing.purchases = listOf(purchase())
        verifier.verdicts[TOKEN] = Verification.VERIFIED
        store.writesSucceed = false

        pro.reconcile()

        assertEquals(ProState(false, ProStatus.SAVE_FAILED), pro.state.value)
        assertTrue(billing.acknowledgments.isEmpty())
        assertNull(store.saved)
    }

    @Test
    fun failedRevocationWriteKeepsProInactiveAndCanBeRetried() = runBlocking {
        store.saved = sha256(TOKEN)
        store.writesSucceed = false
        billing.purchases = emptyList()

        pro.reconcile()
        assertEquals(ProState(false, ProStatus.SAVE_FAILED), pro.state.value)
        assertEquals(sha256(TOKEN), store.saved)

        billing.purchases = null
        pro.reconcile()
        assertFalse(pro.state.value.active)

        store.writesSucceed = true
        billing.purchases = emptyList()
        pro.reconcile()
        assertNull(store.saved)
    }

    @Test
    fun playUpdateRunsAfterInFlightReconciliation() = runBlocking {
        val queried = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        billing.beforeQuery = {
            queried.complete(Unit)
            release.await()
        }
        verifier.verdicts[TOKEN] = Verification.VERIFIED

        val refresh = launch { pro.reconcile() }
        queried.await()
        val update = launch { pro.processUpdate(listOf(purchase())) }
        release.complete(Unit)
        refresh.join()
        update.join()

        assertEquals(ProState(true, ProStatus.VERIFIED), pro.state.value)
        assertEquals(sha256(TOKEN), store.saved)
    }

    private fun repository() = ProEntitlement(PACKAGE, PRODUCT, billing, verifier, store)

    private fun purchase(
        token: String = TOKEN,
        state: PurchaseState = PurchaseState.PURCHASED,
        acknowledged: Boolean = false,
        packageName: String = PACKAGE,
        products: List<String> = listOf(PRODUCT),
    ) = ProPurchase(packageName, products, token, state, acknowledged)

    private class FakeBilling : ProBilling {
        var purchases: List<ProPurchase>? = emptyList()
        var acknowledgmentSucceeds = true
        var beforeQuery: suspend () -> Unit = {}
        var onAcknowledge: () -> Unit = {}
        val acknowledgments = mutableListOf<String>()

        override suspend fun queryPurchases(): List<ProPurchase>? {
            beforeQuery()
            return purchases
        }

        override suspend fun acknowledge(token: String): Boolean {
            acknowledgments += token
            onAcknowledge()
            return acknowledgmentSucceeds
        }
    }

    private class FakeVerifier : ProVerifier {
        val verdicts = mutableMapOf<String, Verification>()
        val calls = mutableListOf<String>()

        override suspend fun verify(token: String): Verification {
            calls += token
            return verdicts[token] ?: Verification.UNAVAILABLE
        }
    }

    private class FakeStore : ProEntitlementStore {
        var saved: String? = null
        var writesSucceed = true

        override suspend fun read(): String? = saved

        override suspend fun write(fingerprint: String?): Boolean {
            if (writesSucceed) saved = fingerprint
            return writesSucceed
        }
    }

    private companion object {
        const val PACKAGE = "com.example.test"
        const val PRODUCT = "test.pro"
        const val TOKEN = "test-purchase-token"
    }
}
