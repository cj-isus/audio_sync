package ru.audiosynchronizer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.audiosynchronizer.network.WifiAddressChanges
import java.net.InetAddress

class WifiReturnSignalTest {
    private val changes = WifiAddressChanges<Int>()
    private val first = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
    private val second = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 3))
    private val ipv6 = InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0xfd.toByte() })

    @Test fun waitsForAnAssignedUnicastIpv4Address() {
        val tentative = listOf(ipv6, InetAddress.getByAddress(ByteArray(4)),
            InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
            InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 1)))
        assertFalse(changes.update(1, tentative))
        assertTrue(changes.update(1, tentative + first))
        assertFalse(changes.update(1, listOf(first)))
    }

    @Test fun duplicateReorderedOrRemovedAddressesDoNotWakeTheTimer() {
        assertTrue(changes.update(1, listOf(first)))
        assertTrue(changes.update(1, listOf(first, second)))
        assertFalse(changes.update(1, listOf(second, first, second)))
        assertFalse(changes.update(1, listOf(second)))
        assertTrue(changes.update(1, listOf(first)))
        assertFalse(changes.update(1, emptyList()))
        assertTrue(changes.update(1, listOf(first)))
    }

    @Test fun theSameAddressCanReturnOnAnotherNetworkOrAfterLoss() {
        assertTrue(changes.update(1, listOf(first)))
        assertTrue(changes.update(2, listOf(first)))
        changes.lost(1)
        assertFalse(changes.update(2, listOf(first)))
        assertTrue(changes.update(1, listOf(first)))
    }
}
