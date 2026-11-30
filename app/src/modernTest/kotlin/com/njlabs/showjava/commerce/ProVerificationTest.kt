package com.njlabs.showjava.commerce

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProVerificationTest {
    @Test
    fun onlyExplicitHttpsConfigurationEnablesBilling() {
        val valid = "https://example.invalid/verify"
        assertNotNull(ProConfiguration.parse("test.pro", valid))
        assertNull(ProConfiguration.parse("", valid))
        assertNull(ProConfiguration.parse("test.pro", ""))
        assertNull(ProConfiguration.parse("test.pro", "http://example.invalid/verify"))
        assertNull(ProConfiguration.parse("test.pro", "https://user@example.invalid/verify"))
        assertNull(ProConfiguration.parse("test.pro", "$valid?key=value"))
        assertNull(ProConfiguration.parse("test.pro", "$valid#fragment"))
    }

    @Test
    fun onlyScopedExplicitVerdictsGrantOrRevokeEntitlement() {
        assertEquals(Verification.VERIFIED, parse(response("verified")))
        assertEquals(Verification.NOT_OWNED, parse(response("not_owned")))
        assertEquals(Verification.UNAVAILABLE, parse(response("retry")))
        assertEquals(Verification.UNAVAILABLE, parse(response("verified", packageName = "another.app")))
        assertEquals(Verification.UNAVAILABLE, parse(response("not_owned", productId = "another.product")))
        assertEquals(Verification.UNAVAILABLE, parse("""{"isPurchased":true,"orderId":"example"}"""))
        assertEquals(Verification.UNAVAILABLE, parse("""{"status":"verified"}"""))
        assertEquals(Verification.UNAVAILABLE, parse("${response("verified")} trailing-data"))
        assertEquals(Verification.UNAVAILABLE, parse("{broken"))
    }

    private fun response(status: String, packageName: String = PACKAGE, productId: String = PRODUCT) =
        """{"status":"$status","packageName":"$packageName","productId":"$productId"}"""

    private fun parse(response: String) = parseVerificationResponse(response, PACKAGE, PRODUCT)

    private companion object {
        const val PACKAGE = "com.example.test"
        const val PRODUCT = "test.pro"
    }
}
