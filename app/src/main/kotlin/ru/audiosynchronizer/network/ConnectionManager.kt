package ru.audiosynchronizer.network

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.protocol.Message.*
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

// Keep the ASY3 Hello frame readable by 3.0.0. Only send the new reply to a
// peer that advertised it on this particular connection.
private const val RESUME_SUFFIX = " [R1]"

private const val PLAY_CHECK_MS = 400L
private const val PLAY_TIMEOUT_NS = 2200 * MS

// If the scheduler woke us late, a live peer's heartbeat may still be waiting for
// our reader. Defer exactly one tick when it was fresh at the scheduled check.
// A second check is necessarily due after the missed deadline, even if also late.
internal fun peerTimedOut(lastPacketNs: Long, dueNs: Long, nowNs: Long, playing: Boolean): Boolean {
    val age = nowNs - lastPacketNs
    if (!playing) return age > 9 * SECOND
    if (age <= PLAY_TIMEOUT_NS) return false
    val missedTick = nowNs - dueNs >= PLAY_CHECK_MS * MS
    return !missedTick || dueNs - lastPacketNs > PLAY_TIMEOUT_NS || age >= 8 * SECOND
}

/** One ordered reader per connection. Reserve space for clock traffic without
 * increasing the number of queued audio blocks or delayed player commands. */
internal class IncomingQueue {
    private companion object {
        const val REGULAR = 3
        // At 900 ms per probe this covers the 12-second clock freshness window.
        const val CLOCK_HEADROOM = 16
    }

    data class Packet(val message: Message, val atNs: Long) {
        val regular get() = message !is Pong && message !is Quality
    }

    private val queue = Channel<Packet>(REGULAR + CLOCK_HEADROOM)
    private val slots = Semaphore(REGULAR)

    suspend fun send(message: Message, atNs: Long) {
        val packet = Packet(message, atNs)
        if (packet.regular) slots.acquire()
        // A cancelled send terminates the sole reader. A packet can already have
        // reached the consumer at cancellation, so only the consumer releases.
        queue.send(packet)
    }

    suspend fun next(): Packet? {
        val result = queue.receiveCatching()
        result.exceptionOrNull()?.let { throw it }
        val packet = result.getOrNull() ?: return null
        if (packet.regular) slots.release()
        return packet
    }

    fun close(cause: Throwable? = null) = queue.close(cause)
}

/** Single-use transport. A disconnect only closes resources owned by this attempt. */
class ConnectionManager(
    private val tls: PeerTls,
    private val endpoint: Endpoint?,
    private val nickname: String,
    private val expectedPin: String?,
    private val nowNs: () -> Long,
    private val port: Int = PORT,
    private val prepareSocket: (Socket, InetAddress) -> Unit = { _, _ -> }
) : Closeable {
    private val pending = Channel<Message>(24)
    // Keep room for commands and bound clock-probe queueing on slower Wi-Fi links.
    private val chunks = Semaphore(3)
    private val closed = AtomicBoolean()
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var raw: Socket? = null
    @Volatile private var writingSince = 0L
    @Volatile private var lastPacket = 0L
    @Volatile var playing = false
    @Volatile var supportsResume = false
        private set

    fun send(message: Message) {
        if (!pending.trySend(message).isSuccess) close()
    }

    suspend fun enqueue(message: Message) {
        if (message is Data) chunks.acquire()
        try {
            pending.send(message)
        } catch (e: Exception) {
            if (message is Data) chunks.release()
            throw e
        }
    }

    private data class Peer(
        val link: PeerTls.Link,
        val source: DataInputStream,
        val output: DataOutputStream,
        val hello: Hello
    )

    internal val isClosed: Boolean get() = closed.get()
    @Volatile internal var peerLeft = false
        private set

    private suspend fun readPackets(source: DataInputStream, packets: IncomingQueue) {
        try {
            while (!closed.get()) {
                val msg = MessageCodec.read(source)
                if (closed.get()) break
                val now = nowNs()
                lastPacket = now
                // A complete Leave belongs to this transport even if the consumer
                // is still handling a previous command when the watchdog fires.
                if (msg == Leave) peerLeft = true
                when (msg) {
                    is Ping -> {
                        checkWire(endpoint == null)
                        send(Pong(msg.t1, now, 0))
                    }
                    Heartbeat -> Unit
                    is Hello -> throw ProtocolError()
                    else -> packets.send(msg, now)
                }
                if (msg == Leave) break
            }
        } catch (e: IOException) {
            // Deliver complete records in wire order, then propagate the read failure.
            packets.close(e)
        } finally {
            packets.close()
        }
    }

    private fun greet(client: Socket): Peer {
        checkOpen()
        client.tcpNoDelay = true
        client.soTimeout = 8000
        client.keepAlive = true
        val link = tls.open(client, endpoint == null, expectedPin ?: endpoint?.pin)
        val source = DataInputStream(link.socket.inputStream.buffered(CHUNK_BYTES))
        val output = DataOutputStream(link.socket.outputStream.buffered(CHUNK_BYTES))
        val name = displayTitle(nickname.take(48 - RESUME_SUFFIX.length))
        MessageCodec.write(output, Hello(name + RESUME_SUFFIX))
        val hello = MessageCodec.read(source) as? Hello ?: throw ProtocolError()
        return Peer(link, source, output, hello)
    }

    private suspend fun open(onListening: suspend (Int) -> Unit): Peer {
        if (endpoint != null) {
            val socket = Socket().also { raw = it }
            checkOpen()
            val address = endpoint.address()
            prepareSocket(socket, address)
            checkOpen()
            socket.connect(InetSocketAddress(address, port), 4500)
            return greet(socket)
        }
        ServerSocket().use { server ->
            listener = server
            checkOpen()
            server.reuseAddress = true
            server.bind(InetSocketAddress(port), 1)
            onListening(server.localPort)
            while (true) {
                currentCoroutineContext().ensureActive()
                val incoming = server.accept().also { raw = it }
                try {
                    checkWire(Endpoint.local(incoming.inetAddress) || incoming.inetAddress.isLoopbackAddress)
                    return greet(incoming)
                } catch (e: IOException) {
                    // A previous pair can still be retrying this address. Keep the
                    // same invitation until a peer has actually exchanged Hello.
                    // Recovery has its own retry window and a fixed identity.
                    if (expectedPin != null || closed.get()) throw e
                    runCatching { incoming.close() }
                }
            }
        }
    }

    suspend fun run(
        onListening: suspend (Int) -> Unit,
        onLink: suspend (pin: String, code: String, name: String) -> Unit,
        onPacket: suspend (Message, Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            val (link, source, output, hello) = open(onListening)
            supportsResume = hello.name.endsWith(RESUME_SUFFIX)
            lastPacket = nowNs()
            coroutineScope {
                val writer = launch {
                    try {
                        for (msg in pending) {
                            writingSince = nowNs()
                            val stamped = when (msg) {
                                is Pong -> msg.copy(t3 = nowNs())
                                is Ping -> Ping(nowNs())
                                else -> msg
                            }
                            MessageCodec.write(output, stamped)
                            if (msg is Data) chunks.release()
                            writingSince = 0
                            if (msg == Leave) break
                        }
                    } finally {
                        close()
                    }
                }
                val watchdog = launch {
                    var lastCheck = nowNs()
                    while (isActive && !closed.get()) {
                        // Decoding and large transfers may legitimately delay control packets.
                        val interval = if (playing) PLAY_CHECK_MS else 1500L
                        val due = lastCheck + interval * MS
                        delay(interval)
                        val now = nowNs()
                        lastCheck = now
                        val since = writingSince
                        if (peerTimedOut(lastPacket, due, now, playing) || (since != 0L && now - since > 8 * SECOND)) {
                            close()
                            break
                        }
                        pending.trySend(Heartbeat)
                    }
                }
                // A busy main thread must not hide incoming heartbeats. Keep a single
                // ordered consumer and bound read-ahead even for 64 KiB audio blocks.
                val packets = IncomingQueue()
                val reader = launch { readPackets(source, packets) }
                try {
                    onLink(link.otherPin, link.code, hello.name.removeSuffix(RESUME_SUFFIX))
                    while (true) {
                        val packet = packets.next() ?: break
                        // A local timeout or reset invalidates buffered playback commands.
                        if (closed.get()) break
                        onPacket(packet.message, packet.atNs)
                    }
                } finally {
                    close()
                    reader.cancel()
                    writer.cancel()
                    watchdog.cancel()
                }
            }
        } finally {
            close()
        }
    }

    private fun checkOpen() {
        if (closed.get()) throw IOException("Закрыто")
    }

    override fun close() {
        closed.set(true)
        pending.close()
        runCatching { listener?.close() }
        runCatching { raw?.close() }
    }
}
