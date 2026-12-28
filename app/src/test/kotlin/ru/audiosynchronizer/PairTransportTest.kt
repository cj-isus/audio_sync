package ru.audiosynchronizer

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.network.ConnectionManager
import ru.audiosynchronizer.network.PeerTls
import java.io.*
import java.net.*
import java.util.concurrent.*

class PairTransportTest {
    @Test fun previousRoomRetryDoesNotConsumeNewInvitation() = runBlocking {
        val host = PeerTls.create()
        val oldRoom = PeerTls.create().pin
        val listener = PeerTls.create()
        val server = ConnectionManager(host, null, "Host", null, System::nanoTime, port = 0)
        val port = CompletableDeferred<Int>()
        val accepted = CompletableDeferred<String>()
        val job = launch(Dispatchers.IO) {
            server.run({ assertTrue(port.complete(it)) }, { pin, code, name ->
                assertEquals(listener.pin, pin)
                assertEquals("Listener", name)
                assertTrue(accepted.complete(code))
            }, { message, _ -> assertEquals(Message.Leave, message) })
        }
        try {
            val number = withTimeout(5000) { port.await() }
            val local = InetAddress.getLoopbackAddress()
            // The previous room is still trying to recover on the same address.
            repeat(2) {
                Socket(local, number).use { client ->
                    client.soTimeout = 5000
                    assertThrows(ProtocolError::class.java) { listener.open(client, false, oldRoom) }
                }
            }
            assertFalse(accepted.isCompleted)
            Socket(local, number).use { client ->
                client.soTimeout = 5000
                val link = listener.open(client, false, host.pin)
                val output = DataOutputStream(link.socket.outputStream)
                MessageCodec.write(output, Message.Hello("Listener"))
                assertTrue(MessageCodec.read(DataInputStream(link.socket.inputStream)) is Message.Hello)
                assertEquals(link.code, withTimeout(5000) { accepted.await() })
                MessageCodec.write(output, Message.Leave)
                withTimeout(5000) { job.join() }
            }
        } finally {
            server.close()
        }
    }

    @Test fun closingAnUnusedInvitationStopsTheListener() = runBlocking {
        val server = ConnectionManager(PeerTls.create(), null, "Host", null, System::nanoTime, port = 0)
        val port = CompletableDeferred<Int>()
        val job = launch(Dispatchers.IO) {
            try {
                server.run({ port.complete(it) }, { _, _, _ -> fail() }, { _, _ -> fail() })
            } catch (_: IOException) {
                // close() interrupts accept() or the handshake already in progress.
            }
        }
        try {
            val number = withTimeout(5000) { port.await() }
            Socket(InetAddress.getLoopbackAddress(), number).use { client ->
                client.soTimeout = 5000
                assertEquals(MessageCodec.MAGIC, DataInputStream(client.getInputStream()).readInt())
                server.close()
                withTimeout(2000) { job.join() }
            }
        } finally {
            server.close()
        }
    }

    @Test fun resumeRequiresAnExplicitCapabilityOnEachConnection() = runBlocking {
        val host = PeerTls.create()
        val guest = PeerTls.create()
        for (name in listOf("Guest [R1]", "Guest", "Guest [R10]")) {
            val server = ConnectionManager(host, null, "Host", guest.pin, System::nanoTime, port = 0)
            val port = CompletableDeferred<Int>()
            val welcome = CompletableDeferred<Pair<String, Boolean>>()
            val job = launch(Dispatchers.IO) {
                server.run({ port.complete(it) }, { _, _, shown ->
                    welcome.complete(shown to server.supportsResume)
                }, { msg, _ -> assertEquals(Message.Leave, msg) })
            }
            try {
                val number = withTimeout(5000) { port.await() }
                Socket(InetAddress.getLoopbackAddress(), number).use { client ->
                    client.soTimeout = 5000
                    val link = guest.open(client, false, host.pin)
                    val input = DataInputStream(link.socket.inputStream)
                    val output = DataOutputStream(link.socket.outputStream)
                    MessageCodec.write(output, Message.Hello(name))
                    assertEquals(Message.Hello("Host [R1]"), MessageCodec.read(input))
                    val expected = if (name == "Guest [R1]") "Guest" to true else name to false
                    assertEquals(expected, withTimeout(5000) { welcome.await() })
                    MessageCodec.write(output, Message.Leave)
                    withTimeout(5000) { job.join() }
                }
            } finally {
                server.close()
            }
        }
    }

    @Test fun delayedWakeUsesTheSameClockForPingAndPong() = runBlocking {
        val guest = PeerTls.create()
        val now = java.util.concurrent.atomic.AtomicLong(920 * SECOND)
        val server = ConnectionManager(PeerTls.create(), null, "Host", guest.pin, now::get, port = 0)
        val port = CompletableDeferred<Int>()
        val job = launch(Dispatchers.IO) {
            server.run({ port.complete(it) }, { _, _, _ -> }, { packet, _ ->
                assertEquals(Message.Leave, packet)
            })
        }
        try {
            val number = withTimeout(5000) { port.await() }
            Socket(InetAddress.getLoopbackAddress(), number).use { client ->
                client.soTimeout = 5000
                val link = guest.open(client, false, null)
                val input = DataInputStream(link.socket.inputStream)
                val output = DataOutputStream(link.socket.outputStream)
                MessageCodec.write(output, Message.Hello("Guest"))
                assertTrue(MessageCodec.read(input) is Message.Hello)
                for (gap in listOf(450, 950, 3500)) {
                    val awake = now.addAndGet(gap * MS)
                    MessageCodec.write(output, Message.Ping(101))
                    var reply = MessageCodec.read(input)
                    while (reply == Message.Heartbeat) reply = MessageCodec.read(input)
                    assertEquals(Message.Pong(101, awake, awake), reply)
                }
                MessageCodec.write(output, Message.Leave)
                withTimeout(5000) { job.join() }
            }
        } finally {
            server.close()
        }
    }

    @Test fun silentPeerStopsActivePlaybackBeforeTheIdleSocketTimeout() = runBlocking {
        val guest = PeerTls.create()
        val server = ConnectionManager(PeerTls.create(), null, "Host", guest.pin, System::nanoTime, port = 0)
        val port = CompletableDeferred<Int>()
        val linked = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            try {
                server.run({ port.complete(it) }, { _, _, _ ->
                    server.playing = true
                    linked.complete(Unit)
                }, { _, _ -> fail("Unexpected control packet") })
            } catch (_: SocketException) {
                // Closing the socket interrupts the blocking reader.
            }
        }
        try {
            val number = withTimeout(5000) { port.await() }
            Socket(InetAddress.getLoopbackAddress(), number).use { client ->
                client.soTimeout = 8000
                val link = guest.open(client, false, null)
                MessageCodec.write(DataOutputStream(link.socket.outputStream), Message.Hello("Guest"))
                assertTrue(MessageCodec.read(DataInputStream(link.socket.inputStream)) is Message.Hello)
                withTimeout(5000) { linked.await() }
                // Keep the TCP connection open but send no more packets.
                withTimeout(5300) { job.join() }
            }
        } finally {
            server.close()
        }
    }

    @Test fun mutualTlsAndPinReconnection() {
        val host = PeerTls.create()
        val guest = PeerTls.create()
        val local = InetAddress.getLoopbackAddress()
        val codes = mutableListOf<String>()
        repeat(2) { attempt ->
            ServerSocket(0,1,local).use { server ->
                server.soTimeout = 8000
                val result = CompletableFuture.supplyAsync {
                    server.accept().use { socket ->
                        socket.soTimeout=8000
                        val link = host.open(socket,true,if (attempt == 0) null else guest.pin)
                        val packet = MessageCodec.read(DataInputStream(link.socket.inputStream))
                        assertEquals(Message.Ping(101),packet)
                        MessageCodec.write(DataOutputStream(link.socket.outputStream),Message.Pong(101,202,303))
                        link.code
                    }
                }
                Socket(local,server.localPort).use { socket ->
                    socket.soTimeout=8000
                    val link = guest.open(socket,false,host.pin)
                    assertEquals(host.pin,link.otherPin)
                    MessageCodec.write(DataOutputStream(link.socket.outputStream),Message.Ping(101))
                    assertEquals(Message.Pong(101,202,303),MessageCodec.read(DataInputStream(link.socket.inputStream)))
                    assertEquals(link.code,result.get(10,TimeUnit.SECONDS))
                    assertTrue(link.code.matches(Regex("[0-9]{3} [0-9]{3}")))
                    codes.add(link.code)
                }
            }
        }
        assertEquals(codes[0],codes[1])
    }

    @Test fun wrongRoomIsRejectedBeforeSharingMetadata() {
        val serverIdentity = PeerTls.create()
        val guest = PeerTls.create()
        val local = InetAddress.getLoopbackAddress()
        ServerSocket(0,1,local).use { server ->
            val closed = CompletableFuture.supplyAsync {
                server.accept().use { socket ->
                    socket.soTimeout=8000
                    runCatching { serverIdentity.open(socket,true,guest.pin) }.isFailure
                }
            }
            Socket(local,server.localPort).use { client ->
                client.soTimeout=8000
                assertThrows(ProtocolError::class.java) { guest.open(client,false,"0".repeat(64)) }
            }
            assertTrue(closed.get(12,TimeUnit.SECONDS))
        }
    }
}
