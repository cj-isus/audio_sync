package ru.audiosynchronizer.network

import ru.audiosynchronizer.protocol.Endpoint

/**
 * One budget per loss of a confirmed peer. All times are elapsed milliseconds.
 * Immediate failures while the radio is off must not exhaust the whole window.
 * Keep the server up longer than the client to allow for asymmetric loss detection.
 */
internal class ReconnectWindow(private val host: Boolean, private val beganMs: Long) {
    private val duration = if (host) 75_000L else 60_000L
    var attempt = 0
        private set

    fun remainingMs(nowMs: Long) = (duration - (nowMs - beganMs)).coerceIn(0L, duration)

    fun nextDelayMs(nowMs: Long): Long? {
        val remaining = remainingMs(nowMs)
        if (remaining == 0L) return null
        attempt++
        val pause = if (host) 250L else (550L + 350L * attempt).coerceAtMost(2_500L)
        return minOf(pause, remaining)
    }

    /**
     * DNS-SD only suggests an address. The peer must still prove its entire original
     * certificate in PeerTls, including when the original address was typed manually.
     * Alternate with the known address if an advertisement is stale or ambiguous.
     */
    fun destination(known: Endpoint, pin: String, nearby: List<Nearby>): Endpoint {
        val pinned = known.copy(pin = pin)
        if (host || attempt % 2 == 0) return pinned
        val name = DiscoveryManager.PREFIX + pin.take(4).uppercase()
        val candidate = nearby.singleOrNull { it.name == name } ?: return pinned
        if (!Endpoint.validHost(candidate.host)) return pinned
        return Endpoint(candidate.host, pin)
    }
}
