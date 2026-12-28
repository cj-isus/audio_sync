package ru.audiosynchronizer.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer

/** A hotspot can reach its peers even while Android keeps cellular as the default. */
internal class LocalWifiRoute(context: Context) {
    private val manager = try {
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    } catch (_: RuntimeException) {
        null
    }

    fun bind(socket: Socket, peer: InetAddress) {
        if (socket.isClosed || socket.isConnected || peer !is Inet4Address || !peer.isSiteLocalAddress) return
        val wifi = try {
            directNetwork(manager ?: return, peer)
        } catch (_: RuntimeException) {
            null // Keep system routing if Android cannot provide a complete snapshot.
        }
        // If the network disappears during bind, abandon this socket. Recovery
        // makes a fresh choice on its next attempt. Never reroute the process.
        wifi?.bindSocket(socket)
    }

    @Suppress("DEPRECATION") // One snapshot per connection attempt, no additional callback to retain.
    private fun directNetwork(connectivity: ConnectivityManager, peer: InetAddress): Network? {
        val active = connectivity.activeNetwork ?: return null
        val primary = connectivity.getNetworkCapabilities(active) ?: return null
        if (!primary.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            primary.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            primary.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !primary.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null
        val networks = connectivity.allNetworks
        if (active !in networks) return null
        val wifi = networks.filter { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) ||
                (Build.VERSION.SDK_INT >= 28 && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED))
            ) return@filter false

            val link = connectivity.getLinkProperties(network) ?: return null
            val routes = link.routes.filter { it.matches(peer) }.map { route ->
                val unicast = Build.VERSION.SDK_INT < 33 || route.type == RouteInfo.RTN_UNICAST
                WifiPeerRoute(route.destination.prefixLength, unicast && route.gateway?.isAnyLocalAddress != false)
            }
            isDirectWifiPeer(peer, link.linkAddresses.map { it.address to it.prefixLength }, routes)
        }.singleOrNull() ?: return null
        return wifi.takeIf { connectivity.activeNetwork == active }
    }
}

internal data class WifiPeerRoute(val prefixLength: Int, val direct: Boolean)

/** The hotspot itself can be the peer. Only the route *to* the peer must be on-link. */
internal fun isDirectWifiPeer(
    peer: InetAddress,
    addresses: List<Pair<InetAddress, Int>>,
    matchingRoutes: List<WifiPeerRoute>
): Boolean {
    if (peer !is Inet4Address || !peer.isSiteLocalAddress || addresses.any { it.first == peer }) return false
    val longest = matchingRoutes.maxOfOrNull { it.prefixLength } ?: return false
    if (longest !in 1..32 || matchingRoutes.any { it.prefixLength == longest && !it.direct }) return false
    val target = ByteBuffer.wrap(peer.address).int
    // The whole assigned subnet must fit inside the peer's RFC 1918 block.
    val minimum = when (target ushr 24) {
        10 -> 8
        172 -> 12
        else -> 16
    }
    return addresses.any { (local, prefix) ->
        if (local !is Inet4Address || prefix !in minimum..30 || prefix > longest) return@any false
        val mask = -1 shl (32 - prefix)
        val host = target and mask.inv()
        host != 0 && host != mask.inv() && (ByteBuffer.wrap(local.address).int and mask) == (target and mask)
    }
}
