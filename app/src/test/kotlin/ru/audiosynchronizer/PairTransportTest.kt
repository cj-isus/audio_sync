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
    private fun readReply(input: DataInputStream): Message {
        // Heartbeats reset SO_TIMEOUT. Bound the whole wait with the real clock
        // even when the connection under test uses a manually advanced clock.
        val started = System.nanoTime()
        while (System.nanoTime() - started < 5 * SECOND) {
            val next = MessageCodec.read(input)
            if (next != Message.Heartbeat) return next
        }
        throw SocketTimeoutException("No reply between heartbeats")
    }

    @Test fun outgoingSocketIsPreparedBeforeConnectAndDiscardedOnRouteLoss() = runBlocking {
        val host = PeerTls.create()
        val guest = PeerTls.create()
        val target = Endpoint("192.168.43.1", host.pin)
        val attempts = mutableListOf<Socket>()
        val lost = IOException("Wi-Fi disappeared during bind")
        for (trusted in listOf(null, host.pin)) {
            val client = ConnectionManager(guest, target, "Guest", trusted, System::nanoTime,
                prepareSocket = { socket, address ->
                    assertEquals(target.address(), address)
                    assertFalse(socket.isClosed)
                    assertFalse(socket.isConnected)
                    assertFalse(socket.isBound)
                    attempts.add(socket)
                    throw lost
                })
            try {
                client.run({ fail() }, { _, _, _ -> fail() }, { _, _ -> fail() })
                fail("Expected bind failure")
            } catch (e: IOException) {
                // Coroutine stack-trace recovery may wrap the original exception.
                assertEquals(lost.message, e.message)
                assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === lost })
            }
            assertTrue(attempts.last().isClosed)
        }
        assertEquals(2, attempts.size)
        assertNotSame(attempts.first(), attempts.last())
    }

    @Test fun previousRoomRetryDoesNotConsumeNewInvitation() = runBlocking {
        val host = PeerTls.create()
        val oldRoom = PeerTls.create().pin
        val listener = PeerTls.create()
        val server = ConnectionManager(host, null, "Host", null, System::nanoTime, port = 0,
            prepareSocket = { _, _ -> fail("Listening must use the system route") })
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
                    assertEquals(Message.Pong(101, awake, awake), readReply(input))
                }
                MessageCodec.write(output, Message.Leave)
                withTimeout(5000) { job.join() }
            }
        } finally {
            server.close()
        }
    }

    private enum class WhileBusy { DRAIN, CLOSE, TIMEOUT, LEAVE_QUEUED, LEAVE_BLOCKED }

    @Test fun aSlowHandlerDoesNotBlockProbesOrReorderCommands() = exerciseSlowHandler(WhileBusy.DRAIN)

    @Test fun closingTheTransportDiscardsQueuedCommands() = exerciseSlowHandler(WhileBusy.CLOSE)

    @Test fun watchdogTimeoutDiscardsTheClockAndCommandBacklog() = exerciseSlowHandler(WhileBusy.TIMEOUT)

    @Test fun aQueuedLeaveSurvivesTheWatchdog() = exerciseSlowHandler(WhileBusy.LEAVE_QUEUED)

    @Test fun aLeaveIsRecordedEvenWhenAllCommandSlotsAreTaken() = exerciseSlowHandler(WhileBusy.LEAVE_BLOCKED)

    private fun exerciseSlowHandler(action: WhileBusy) = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(30 * SECOND)
        val guest = PeerTls.create()
        val server = ConnectionManager(PeerTls.create(), null, "Host", guest.pin, now::get, port = 0)
        val port = CompletableDeferred<Int>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = Message.Quality(10 * MS, 10, 2 * MS)
        val received = mutableListOf<Message>()
        val commands = (1L..64L).map { Message.Ack(it) }
        val samples = (1L..14L).map { Message.Quality((10 + it) * MS, 10, MS) }
        val prefix = samples.take(6) + commands[0] + samples.drop(6) + commands[1]
        val job = launch(Dispatchers.IO) {
            server.run({ port.complete(it) }, { _, _, _ -> server.playing = true }, { msg, _ ->
                received.add(msg)
                if (msg == first) {
                    entered.complete(Unit)
                    release.await()
                }
            })
        }
        try {
            val number = withTimeout(5000) { port.await() }
            Socket(InetAddress.getLoopbackAddress(), number).use { client ->
                client.soTimeout = 4500
                val link = guest.open(client, false, null)
                val input = DataInputStream(link.socket.inputStream)
                val output = DataOutputStream(link.socket.outputStream)
                MessageCodec.write(output, Message.Hello("Guest"))
                assertTrue(MessageCodec.read(input) is Message.Hello)
                MessageCodec.write(output, first)
                withTimeout(5000) { entered.await() }
                for (msg in prefix) {
                    MessageCodec.write(output, msg)
                    MessageCodec.write(output, Message.Heartbeat)
                }
                MessageCodec.write(output, Message.Ping(77))
                // The reader must get all the way through the burst before the
                // first callback is allowed to finish.
                assertEquals(77L, (readReply(input) as Message.Pong).t1)
                assertEquals(listOf(first), received)
                when (action) {
                    WhileBusy.CLOSE -> server.close()
                    WhileBusy.TIMEOUT, WhileBusy.LEAVE_QUEUED, WhileBusy.LEAVE_BLOCKED -> {
                        if (action != WhileBusy.TIMEOUT) {
                            if (action == WhileBusy.LEAVE_BLOCKED) MessageCodec.write(output, commands[2])
                            MessageCodec.write(output, Message.Leave)
                            withTimeout(5000) { while (!server.peerLeft) delay(10) }
                        }
                        now.addAndGet(8 * SECOND)
                        withTimeout(5000) { while (!server.isClosed) delay(10) }
                    }
                    WhileBusy.DRAIN -> {
                        for (msg in commands.drop(2)) MessageCodec.write(output, msg)
                        MessageCodec.write(output, Message.Leave)
                    }
                }
                release.complete(Unit)
                withTimeout(5000) { job.join() }
                val expected = if (action == WhileBusy.DRAIN) {
                    listOf(first) + prefix + commands.drop(2) + Message.Leave
                } else listOf(first)
                assertEquals(expected, received)
                val left = action == WhileBusy.DRAIN || action == WhileBusy.LEAVE_QUEUED ||
                    action == WhileBusy.LEAVE_BLOCKED
                assertEquals(left, server.peerLeft)
            }
        } finally {
            release.complete(Unit)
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
