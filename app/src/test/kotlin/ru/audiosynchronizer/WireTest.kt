package ru.audiosynchronizer

import org.junit.Assert.*
import org.junit.Test
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.protocol.Message.*
import java.io.*

class WireTest {
    private val bytes = ByteArray(CHUNK_BYTES) { it.toByte() }
    private val track = Track("Запись №1 🎧.wav",44100,2,bytes.size.toLong(),bytes.sha256())

    @Test fun allMessagesSurviveFragmentation() {
        val frames = listOf(Hello("Телефон"),Confirm,Leave,Heartbeat,Ping(1),Pong(1,2,3),Quality(6000,9,500),
            Offer(track),Accept,Data(bytes),End,Ready(track.hash),Clear,Prime(9),Primed(9),
            Anchor(Timeline(9,88,17,true)),Ack(9),Pause,Problem(Fault.FOCUS),Resume(track.bytes))
        val sink = ByteArrayOutputStream()
        val out = DataOutputStream(sink)
        frames.forEach { MessageCodec.write(out,it) }
        val fragmented = object : ByteArrayInputStream(sink.toByteArray()) {
            override fun read(dst: ByteArray, off: Int, len: Int): Int = super.read(dst,off,minOf(len,3))
        }
        val input = DataInputStream(fragmented)
        for (frame in frames) {
            val r = MessageCodec.read(input)
            if (frame is Data) assertArrayEquals(frame.bytes,(r as Data).bytes)
            else assertEquals(frame,r)
        }
        assertEquals(-1,input.read())
    }

    @Test fun rejectedLengthsAndUnknownCodes() {
        for (n in listOf(-1,0,65537,Int.MAX_VALUE)) {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).apply { writeByte(10);writeInt(n) }
            assertThrows(ProtocolError::class.java) { MessageCodec.read(DataInputStream(out.toByteArray().inputStream())) }
        }
        for (illegal in listOf(byteArrayOf(123),byteArrayOf(1,127,127),byteArrayOf(19,100))) {
            assertThrows(ProtocolError::class.java) { MessageCodec.read(DataInputStream(illegal.inputStream())) }
        }
    }

    @Test fun truncatedFramesFailClosed() {
        val out = ByteArrayOutputStream()
        MessageCodec.write(DataOutputStream(out),Offer(track))
        val raw = out.toByteArray()
        for (cut in raw.indices)
            assertThrows(EOFException::class.java) { MessageCodec.read(DataInputStream(raw.copyOf(cut).inputStream())) }
    }

    @Test fun resumeHasItsOwnBoundedFrameAndKeepsLegacyAccept() {
        val out = ByteArrayOutputStream()
        val wire = DataOutputStream(out)
        MessageCodec.write(wire, Accept)
        MessageCodec.write(wire, Resume(MAX_TRACK_BYTES))
        val raw = out.toByteArray()
        assertEquals(10, raw.size)
        assertEquals(9, raw[0].toInt())
        assertEquals(20, raw[1].toInt())
        for (cut in 1 until raw.size) {
            val input = DataInputStream(raw.copyOfRange(1, cut).inputStream())
            assertThrows(EOFException::class.java) { MessageCodec.read(input) }
        }
        for (offset in listOf(-2L, 0L, 1L, MAX_TRACK_BYTES + 2, Long.MAX_VALUE)) {
            out.reset()
            wire.writeByte(20)
            wire.writeLong(offset)
            assertThrows(ProtocolError::class.java) {
                MessageCodec.read(DataInputStream(out.toByteArray().inputStream()))
            }
        }
    }

    @Test fun invalidMetadataIsRejectedBeforeAllocation() {
        listOf<() -> Any>({track.copy(bytes=-2)}, {track.copy(bytes=6)}, {track.copy(channels=0)},
            {track.copy(rate=0)}, {track.copy(rate=500000)}, {track.copy(bytes=MAX_TRACK_BYTES+4)},
            {track.copy(title="")}, {track.copy(title="a\u202Eb")}, {track.copy(hash="a")}).forEach { make ->
            assertThrows(ProtocolError::class.java) { make() }
        }
    }

    @Test fun validPrivateEndpointsAndQrRoundTrip() {
        for (ip in listOf("10.0.2.2","192.168.10.1","172.16.0.4","172.31.254.254","169.254.4.20")) {
            val target = Endpoint(ip,track.hash)
            assertEquals(ip,Endpoint.parse(" $ip ")?.host)
            assertEquals(target,Endpoint.parse(target.invitation()))
        }
    }

    @Test fun malformedAndNonLanTargetsAreRejected() {
        listOf("","example.com","127.0.0.1","0.0.0.0","10.01.0.5","10.0.2.999","1.1.1.1","172.32.0.1",
            "192.168.1.255","224.0.0.5","https://10.0.0.1:1705/x","audiosync://10.0.0.1:1705/x",
            "audiosync://10.0.0.1:22/"+track.hash,"audiosync://a@10.1.1.2:1705/"+track.hash,
            "audiosync://10.0.0.1:1705/"+track.hash+"?q=1").forEach { assertNull(it,Endpoint.parse(it)) }
    }

    @Test fun labelsNeverContainFormattingControls() {
        assertEquals("тест.mp3",displayTitle(" т\u202eес\nт.mp3\r "))
        assertEquals("Аудиофайл",displayTitle("\u0000"))
        assertTrue(displayTitle("Ф".repeat(512)).length<=100)
    }
}
