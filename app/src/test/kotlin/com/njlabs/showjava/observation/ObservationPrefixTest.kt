package com.njlabs.showjava.observation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ObservationPrefixTest {
    @Test
    fun complementLeavesLocalTrafficOutsideTheVpn() {
        val lan = prefix("192.168.8.34", 24)
        val multicast = prefix("ff00::", 8)
        val routes = listOf(prefix("0.0.0.0", 0), prefix("::", 0)).flatMap {
            it.outside(listOf(lan, multicast))
        }

        assertFalse(routes.any { it.contains(prefix("192.168.8.1", 32)) })
        assertFalse(routes.any { it.contains(prefix("ff02::1", 128)) })
        assertTrue(routes.any { it.contains(prefix("192.168.9.1", 32)) })
        assertTrue(routes.any { it.contains(prefix("2001:db8::1", 128)) })
    }

    private fun prefix(address: String, length: Int) = ObservationPrefix.of(InetAddress.getByName(address), length)
}
