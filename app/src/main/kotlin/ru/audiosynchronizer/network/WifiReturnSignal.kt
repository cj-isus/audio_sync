package ru.audiosynchronizer.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import java.net.Inet4Address
import java.net.InetAddress

/** A passive hint for one recovery window. The retry timer also works without it. */
internal class WifiReturnSignal(context: Context) {
    private val manager = try {
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    } catch (_: RuntimeException) {
        null
    }
    private val main = Handler(Looper.getMainLooper())
    private var observer: Observer? = null

    @MainThread
    fun watch(onAddress: () -> Unit) {
        stop()
        val connectivity = manager ?: return
        if (observer != null) return // A previous unregister could not be confirmed.
        val next = Observer(onAddress)
        try {
            // A peer hotspot need not offer internet or be the default network.
            val wifi = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            observer = next
            connectivity.registerNetworkCallback(wifi, next, main)
        } catch (_: RuntimeException) {
            stop()
        }
    }

    @MainThread
    fun stop() {
        val old = observer ?: return
        old.onAddress = null // Also disables callbacks already queued on the main looper.
        try {
            manager?.unregisterNetworkCallback(old)
        } catch (_: IllegalArgumentException) {
            // Registration may have failed before Android recorded the callback.
        } catch (_: RuntimeException) {
            return // Retry cleanup on the next stop/watch, without retaining the session.
        }
        observer = null
    }

    private class Observer(var onAddress: (() -> Unit)?) : ConnectivityManager.NetworkCallback() {
        private val addresses = WifiAddressChanges<Network>()

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val signal = onAddress ?: return
            if (addresses.update(network, linkProperties.linkAddresses.map { it.address })) signal()
        }

        override fun onLost(network: Network) {
            addresses.lost(network)
        }
    }
}

internal class WifiAddressChanges<K> {
    private val seen = mutableMapOf<K, Set<Inet4Address>>()

    fun update(network: K, addresses: List<InetAddress>): Boolean {
        val current = addresses.filterIsInstance<Inet4Address>()
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress }
            .toSet()
        val previous = seen[network].orEmpty()
        if (current.isEmpty()) lost(network) else seen[network] = current
        return current.any { it !in previous }
    }

    fun lost(network: K) {
        seen.remove(network)
    }
}
