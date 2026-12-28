package ru.audiosynchronizer.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.audiosynchronizer.protocol.Endpoint
import ru.audiosynchronizer.protocol.PORT
import java.net.NetworkInterface

data class Nearby(val name: String, val host: String)

data class Search(
    val found: List<Nearby> = emptyList(),
    val searching: Boolean = false,
    val warning: String? = null
)

/** Keep DNS-SD optional. Devices with blocked multicast can still use the QR or a typed IPv4. */
class DiscoveryManager(context: Context) {
    internal val wifiReturn = WifiReturnSignal(context)
    internal val wifiRoute = LocalWifiRoute(context)
    private val manager = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var publishing: NsdManager.RegistrationListener? = null
    private var search: NsdManager.DiscoveryListener? = null
    private val queue = linkedMapOf<String, NsdServiceInfo>()
    private var resolving: String? = null
    private val state = MutableStateFlow(Search())
    val status = state.asStateFlow()

    fun publish(shortName: String) {
        stopAll()
        val info = NsdServiceInfo().apply {
            serviceType = TYPE
            serviceName = PREFIX + shortName
            port = PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                main.post { if (publishing === this) publishError() }
            }
        }
        publishing = listener
        runCatching { requireNotNull(manager).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { publishError() }
    }

    private fun publishError() {
        state.value = Search(warning = "Поиск рядом недоступен. На втором телефоне используйте QR-код или адрес.")
    }

    fun discover() {
        stopAll()
        state.value = Search(searching = true)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                main.post { if (search === this) searchError() }
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (search !== this || !info.serviceName.startsWith(PREFIX) || queue.size >= 24) return@post
                    queue[info.serviceName] = info
                    resolveNext(this)
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    if (search !== this) return@post
                    queue.remove(info.serviceName)
                    state.value = state.value.copy(found = state.value.found.filterNot { it.name == info.serviceName })
                }
            }
        }
        search = listener
        runCatching { requireNotNull(manager).discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { searchError() }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext(owner: NsdManager.DiscoveryListener) {
        if (resolving != null || search !== owner) return
        val (key, info) = queue.entries.firstOrNull() ?: return
        resolving = key
        fun done(resolved: NsdServiceInfo?) {
            main.post {
                if (search !== owner || resolving != key) return@post
                resolving = null
                // A lost/found callback can replace this entry while the old
                // address is still resolving. Keep the replacement in the queue.
                val present = queue[key] === info
                if (present) queue.remove(key)
                if (present && resolved != null && resolved.port == PORT) {
                    val candidates = if (Build.VERSION.SDK_INT >= 34) resolved.hostAddresses else listOfNotNull(resolved.host)
                    val host = candidates.firstOrNull { Endpoint.local(it) }?.hostAddress
                    if (host != null && Endpoint.validHost(host)) {
                        val others = state.value.found.filterNot { it.name == key || it.host == host }
                        state.value = state.value.copy(found = (others + Nearby(key, host)).takeLast(12))
                    }
                }
                resolveNext(owner)
            }
        }
        runCatching {
            requireNotNull(manager).resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) = done(null)
                override fun onServiceResolved(info: NsdServiceInfo) = done(info)
            })
        }.onFailure { done(null) }
    }

    private fun searchError() {
        state.value = Search(warning = "Не удалось запустить поиск. Отсканируйте QR-код или введите адрес.")
    }

    fun stopAll() {
        val old = search
        val registration = publishing
        search = null
        publishing = null
        queue.clear()
        resolving = null
        state.value = Search()
        if (old != null) runCatching { manager?.stopServiceDiscovery(old) }
        if (registration != null) runCatching { manager?.unregisterService(registration) }
    }

    companion object {
        const val PREFIX = "AudioSync-"
        const val TYPE = "_audiosync._tcp."

        fun addresses(hotspot: Boolean): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                .filter { it.name.lowercase().matches(Regex("(wlan|swlan|wifi|ap|softap|br|eth|en|tether|hotspot).*")) }
                .sortedBy {
                    val ap = it.name.lowercase().matches(Regex("(ap|softap|swlan|wlan[1-9]|hotspot|br).*"))
                    when {
                        hotspot && ap -> 0
                        it.name.startsWith("wlan") || it.name.startsWith("wifi") -> 1
                        ap -> 2
                        else -> 3
                    }
                }
                .flatMap { it.inetAddresses.toList() }
                .filter { Endpoint.local(it) }
                .mapNotNull { it.hostAddress }.filter { Endpoint.validHost(it) }.distinct()
        }.getOrDefault(emptyList())
    }
}
