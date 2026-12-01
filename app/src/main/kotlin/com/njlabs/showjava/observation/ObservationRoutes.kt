package com.njlabs.showjava.observation

import android.net.InetAddresses
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.VpnService
import android.os.Build
import java.net.InetAddress

private fun prefix(address: String, length: Int) =
    ObservationPrefix.of(InetAddresses.parseNumericAddress(address), length)

private val defaults = listOf(prefix("0.0.0.0", 0), prefix("::", 0))
private val localRoutes = setOf(
    prefix("169.254.0.0", 16), prefix("224.0.0.0", 4), prefix("255.255.255.255", 32),
    prefix("fe80::", 10), prefix("ff00::", 8),
)
private val privateIpv4Routes = setOf(
    prefix("10.0.0.0", 8), prefix("100.64.0.0", 10), prefix("172.16.0.0", 12), prefix("192.168.0.0", 16),
)

internal fun LinkProperties.observationExclusions(): Set<ObservationPrefix> = buildSet {
    addAll(localRoutes)
    // Android 17 gates private IPv4 access on Wi-Fi and Ethernet even outside the attached subnet.
    if (Build.VERSION.SDK_INT >= 37) addAll(privateIpv4Routes)
    linkAddresses.filterNot { it.address.isLoopbackAddress }.forEach { add(ObservationPrefix.of(it.address, it.prefixLength)) }
    routes.asSequence().filter { !it.hasGateway() && !it.isDefaultRoute }
        .map { it.destination }.filterNot { it.address.isLoopbackAddress }
        .forEach { add(ObservationPrefix.of(it.address, it.prefixLength)) }
}

internal fun VpnService.Builder.addObservationRoutes(exclusions: Set<ObservationPrefix>) {
    if (Build.VERSION.SDK_INT >= 33) {
        defaults.forEach { addRoute(it.address, it.length) }
        exclusions.forEach { excludeRoute(IpPrefix(it.address, it.length)) }
    } else {
        defaults.forEach { route ->
            route.outside(exclusions).forEach { addRoute(it.address, it.length) }
        }
    }
}

@ConsistentCopyVisibility
internal data class ObservationPrefix private constructor(val address: InetAddress, val length: Int) {
    fun contains(other: ObservationPrefix): Boolean = length <= other.length &&
        address.address.size == other.address.address.size && of(other.address, length) == this

    fun outside(exclusions: Collection<ObservationPrefix>): List<ObservationPrefix> {
        if (exclusions.any { it.contains(this) }) return emptyList()
        val children = exclusions.filter(::contains)
        if (children.isEmpty()) return listOf(this)

        val bytes = address.address
        bytes[length / 8] = (bytes[length / 8].toInt() or (128 shr (length % 8))).toByte()
        val first = ObservationPrefix(address, length + 1)
        val second = ObservationPrefix(InetAddress.getByAddress(bytes), length + 1)
        return first.outside(children) + second.outside(children)
    }

    companion object {
        fun of(address: InetAddress, length: Int): ObservationPrefix {
            val bytes = address.address
            val octet = length / 8
            if (octet < bytes.size) {
                val mask = 255 shl (8 - length % 8)
                bytes[octet] = (bytes[octet].toInt() and mask).toByte()
                bytes.fill(0, octet + 1)
            }
            return ObservationPrefix(InetAddress.getByAddress(bytes), length)
        }
    }
}
