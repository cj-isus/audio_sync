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
    @Test fun silentPeerStopsActivePlaybackBeforeTheIdleSocketTimeout() = runBlocking {
        val guest = PeerTls.create()
        val server = ConnectionManager(PeerTls.create(), null, "Host", guest.pin, port = 0)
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
