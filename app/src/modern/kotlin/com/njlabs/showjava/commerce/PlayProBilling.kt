package com.njlabs.showjava.commerce

import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private const val BILLING_TIMEOUT_MS = 15_000L

internal class PlayProBilling(
    context: Context,
    onUpdate: (List<ProPurchase>) -> Unit,
) : ProBilling {
    private val client = BillingClient.newBuilder(context)
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .setListener { result, purchases ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
                onUpdate(purchases.map(Purchase::toProPurchase))
            }
        }
        .build()
    private var connectedOnce = false

    override suspend fun queryPurchases(): List<ProPurchase>? {
        if (!connect()) return null
        val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()
        val response = withTimeoutOrNull(BILLING_TIMEOUT_MS) { client.queryPurchasesAsync(params) } ?: return null
        if (response.billingResult.responseCode != BillingClient.BillingResponseCode.OK) return null
        return response.purchasesList.map(Purchase::toProPurchase)
    }

    override suspend fun acknowledge(token: String): Boolean {
        if (!connect()) return false
        val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()
        val result = withTimeoutOrNull(BILLING_TIMEOUT_MS) { client.acknowledgePurchase(params) }
        return result?.responseCode == BillingClient.BillingResponseCode.OK
    }

    fun close() = client.endConnection()

    private suspend fun connect(): Boolean {
        if (connectedOnce || client.isReady) return true
        val setup = CompletableDeferred<Boolean>()
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                setup.complete(result.responseCode == BillingClient.BillingResponseCode.OK)
            }

            override fun onBillingServiceDisconnected() = Unit
        })
        connectedOnce = withTimeoutOrNull(BILLING_TIMEOUT_MS) { setup.await() } == true
        return connectedOnce
    }
}

private fun Purchase.toProPurchase(): ProPurchase {
    val state = when (purchaseState) {
        Purchase.PurchaseState.PURCHASED -> PurchaseState.PURCHASED
        Purchase.PurchaseState.PENDING -> PurchaseState.PENDING
        else -> PurchaseState.UNKNOWN
    }
    return ProPurchase(packageName, products, purchaseToken, state, isAcknowledged)
}
