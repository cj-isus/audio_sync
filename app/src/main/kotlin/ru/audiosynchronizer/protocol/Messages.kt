package ru.audiosynchronizer.protocol

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest

const val PORT = 1705
const val CHUNK_BYTES = 64 * 1024
const val MAX_TRACK_BYTES = 384L * 1024 * 1024
const val SECOND = 1_000_000_000L
const val MS = 1_000_000L

class ProtocolError(message: String = "Неверные данные пары. Обновите приложение на обоих телефонах.") : IOException(message)

fun checkWire(valid: Boolean, error: String? = null) {
    if (!valid) throw error?.let { ProtocolError(it) } ?: ProtocolError()
}

private val forbidden = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
fun displayTitle(name: String): String {
    val title = name.replace(forbidden, "").trim().take(100)
    return title.dropLastWhile { it.isHighSurrogate() }.trimEnd().ifBlank { "Аудиофайл" }
}
fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256").digest(this).hex()
private val sha = Regex("[a-f0-9]{64}")

/** Only Share targets from a private Wi-Fi/Hotspot network. Never resolve a name from a QR. */
data class Endpoint(val host: String, val pin: String? = null) {
    init { require(validHost(host) && (pin == null || sha.matches(pin))) }

    fun invitation(): String = "audiosync://$host:$PORT/" + requireNotNull(pin)
    fun address(): InetAddress = InetAddress.getByAddress(host.split('.').map { it.toInt().toByte() }.toByteArray())

    companion object {
        fun validHost(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4 || parts.any { it.length !in 1..3 || it.any { c -> c !in '0'..'9' } ||
                        it.toInt() > 255 || (it.length > 1 && it.first() == '0') }) return false
            val address = InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
            return local(address) && parts.last() != "255"
        }

        fun local(address: InetAddress): Boolean = address is Inet4Address &&
            (address.isSiteLocalAddress || address.isLinkLocalAddress)

        fun parse(source: String): Endpoint? = runCatching {
            val input = source.trim()
            if (validHost(input)) return Endpoint(input)
            val uri = URI(input)
            require(uri.scheme == "audiosync" && uri.port == PORT && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null)
            val result = Endpoint(uri.host, uri.rawPath.removePrefix("/"))
            require(result.invitation() == input)
            result
        }.getOrNull()
    }
}

/** Signed 16-bit, little-endian PCM. Both devices consume exactly the same samples. */
data class Track(
    val title: String, val rate: Int, val channels: Int, val bytes: Long, val hash: String
) {
    init {
        checkWire(rate in 8000..192000 && channels in 1..2)
        checkWire(bytes in 2..MAX_TRACK_BYTES && bytes % (2 * channels) == 0L)
        checkWire(sha.matches(hash) && displayTitle(title) == title)
    }
    val frames: Long get() = bytes / (2 * channels)
    val durationNs: Long get() = frames * SECOND / rate

    // Data frames are full blocks except for the very last one. If End alone was
    // lost, asking for exactly bytes avoids replaying any audio.
    fun canResumeAt(offset: Long): Boolean =
        offset in 1..bytes && (offset == bytes || offset % CHUNK_BYTES == 0L)
}

enum class Output { BOTH, LEFT, RIGHT }

/** All wall clock independent times are monotonic nanoseconds on the host. */
data class Timeline(val revision: Long = 0, val atNs: Long = 0, val fromNs: Long = 0, val playing: Boolean = false) {
    init { checkWire(revision >= 0 && atNs >= 0 && fromNs >= 0) }
    fun position(nowHostNs: Long, durationNs: Long): Long {
        val delta = if (playing && nowHostNs > atNs) nowHostNs - atNs else 0
        return fromNs.coerceAtMost(durationNs) + delta.coerceAtMost((durationNs - fromNs).coerceAtLeast(0))
    }
}

sealed interface Message {
    data class Hello(val name: String) : Message
    data object Confirm : Message
    data object Leave : Message
    data object Heartbeat : Message
    data class Ping(val t1: Long) : Message
    data class Pong(val t1: Long, val t2: Long, val t3: Long) : Message
    data class Quality(val rttNs: Long, val samples: Int, val jitterNs: Long) : Message
    data class Offer(val track: Track) : Message
    data object Accept : Message
    data class Resume(val offset: Long) : Message {
        init { checkWire(offset in 1..MAX_TRACK_BYTES && offset % 2 == 0L) }
    }
    data class Data(val bytes: ByteArray) : Message
    data object End : Message
    data class Ready(val hash: String) : Message
    data object Clear : Message
    data class Prime(val revision: Long) : Message
    data class Primed(val revision: Long) : Message
    data class Anchor(val timeline: Timeline) : Message
    data class Ack(val revision: Long) : Message
    data object Pause : Message
    data class Problem(val reason: Fault) : Message
}

enum class Fault { SPACE, OUTPUT, CORRUPT, CANCELLED, FOCUS }
