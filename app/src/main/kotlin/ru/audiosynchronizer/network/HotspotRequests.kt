package ru.audiosynchronizer.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class HotspotInfo(
    val ssid: String? = null,
    val passphrase: String? = null,
    val starting: Boolean = false,
    val error: String? = null,
    val stoppedBySystem: Boolean = false
)

/** Main-thread callbacks belong to one request, even after Android stops an active hotspot. */
internal class HotspotRequests {
    private val state = MutableStateFlow(HotspotInfo())
    val info = state.asStateFlow()
    private var active: Request? = null
    private var reservation: AutoCloseable? = null

    fun begin(): Request? {
        if (active != null) return null
        val request = Request()
        active = request
        state.value = HotspotInfo(starting = true)
        return request
    }

    inner class Request {
        fun started(result: AutoCloseable, ssid: String?, passphrase: String?) {
            if (active !== this || reservation != null) {
                if (reservation !== result) runCatching { result.close() }
                return
            }
            if (ssid.isNullOrBlank() || passphrase.isNullOrBlank()) {
                failed("Телефон не показал параметры сети. Включите точку в настройках или используйте общий Wi-Fi.")
                runCatching { result.close() }
                return
            }
            reservation = result
            state.value = HotspotInfo(ssid, passphrase)
        }

        fun timeout() {
            if (state.value.starting)
                failed("Нет ответа от Wi-Fi. Попробуйте снова или создайте точку в настройках телефона.")
        }

        fun failed(reason: String) {
            if (active === this) finish(reason)
        }
    }

    fun stop() = finish(null)

    private fun finish(reason: String?) {
        // Android can report onFailed instead of onStopped when system tethering takes over.
        // Invalidate the request before close() can trigger more callbacks.
        val old = reservation
        active = null
        reservation = null
        runCatching { old?.close() }
        state.value = HotspotInfo(error = reason, stoppedBySystem = reason != null && old != null)
    }
}
