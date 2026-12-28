package ru.audiosynchronizer.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class LocalWifiRouteTest {
    private fun ip(vararg bytes: Int) = InetAddress.getByAddress(bytes.map { it.toByte() }.toByteArray())

    private val local = ip(10, 0, 2, 17)
    private val peer = ip(10, 0, 2, 18)
    private val addresses = listOf(local to 24)
    private val defaultRoute = WifiPeerRoute(0, false)
    private val subnet = WifiPeerRoute(24, true)

    @Test fun acceptsAPeerOrTheHotspotItselfEvenIfItAlsoProvidesTheDefaultGateway() {
        val hotspot = ip(10, 0, 2, 1)
        val routes = listOf(defaultRoute, subnet)
        assertTrue(isDirectWifiPeer(peer, addresses, routes))
        assertTrue(isDirectWifiPeer(hotspot, addresses, routes))
        assertTrue(isDirectWifiPeer(hotspot, addresses, routes + WifiPeerRoute(32, true)))
    }

    @Test fun requiresBothAnAssignedAddressAndADirectRoute() {
        assertFalse(isDirectWifiPeer(peer, emptyList(), listOf(subnet)))
        assertFalse(isDirectWifiPeer(peer, addresses, emptyList()))
        assertFalse(isDirectWifiPeer(peer, addresses, listOf(defaultRoute)))
        assertFalse(isDirectWifiPeer(peer, addresses, listOf(WifiPeerRoute(0, true))))
        assertFalse(isDirectWifiPeer(peer, addresses, listOf(WifiPeerRoute(16, true))))
        assertFalse(isDirectWifiPeer(peer, addresses, listOf(subnet, WifiPeerRoute(32, false))))
        assertFalse(isDirectWifiPeer(peer, addresses, listOf(WifiPeerRoute(24, false), subnet)))
    }

    @Test fun usesTheAssignedPrefixIncludingPartialBytes() {
        val half = listOf(local to 25)
        val direct = listOf(WifiPeerRoute(25, true))
        assertTrue(isDirectWifiPeer(ip(10, 0, 2, 126), half, direct))
        assertFalse(isDirectWifiPeer(ip(10, 0, 2, 129), half, direct))
        assertFalse(isDirectWifiPeer(ip(10, 0, 2, 127), half, direct))
        assertFalse(isDirectWifiPeer(ip(10, 0, 2, 0), half, direct))
        assertTrue(isDirectWifiPeer(ip(10, 0, 3, 1), listOf(local to 23), listOf(WifiPeerRoute(23, true))))
    }

    @Test fun rejectsSelfBroadcastAndUnusablePrefixes() {
        val routes = listOf(subnet, WifiPeerRoute(32, true))
        assertFalse(isDirectWifiPeer(local, addresses, routes))
        assertFalse(isDirectWifiPeer(peer, addresses + (peer to 32), routes))
        assertFalse(isDirectWifiPeer(ip(10, 0, 2, 255), addresses, routes))
        for (prefix in listOf(-1, 0, 7, 31, 32, 33)) {
            assertFalse(isDirectWifiPeer(peer, listOf(local to prefix), routes))
        }
    }

    @Test fun onlyPrivateIpv4IsEligibleForAnExplicitBinding() {
        for ((first, second) in listOf(192 to 168, 172 to 16, 172 to 31)) {
            assertTrue(isDirectWifiPeer(ip(first, second, 1, 2), listOf(ip(first, second, 1, 3) to 24), listOf(subnet)))
        }
        for ((first, second) in listOf(192 to 0, 172 to 15, 172 to 32, 127 to 0, 169 to 254, 224 to 0)) {
            assertFalse(isDirectWifiPeer(ip(first, second, 1, 2), listOf(ip(first, second, 1, 3) to 24), listOf(subnet)))
        }
        val ipv6 = InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0xfd.toByte() })
        assertFalse(isDirectWifiPeer(ipv6, addresses, listOf(subnet)))
        assertFalse(isDirectWifiPeer(peer, listOf(ipv6 to 24), listOf(subnet)))
    }
}
