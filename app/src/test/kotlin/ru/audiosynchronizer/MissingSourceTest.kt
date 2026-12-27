package ru.audiosynchronizer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.audiosynchronizer.network.FileTransfer
import ru.audiosynchronizer.network.PreparedTrack
import ru.audiosynchronizer.network.SourceUnavailable
import ru.audiosynchronizer.protocol.*
import java.io.IOException

class MissingSourceTest {
    @get:Rule val folder = TemporaryFolder()
    private val data = ByteArray(CHUNK_BYTES + 4) { it.toByte() }
    private val meta = Track("Запись", 48000, 2, data.size.toLong(), data.sha256())
    private fun copy() = PreparedTrack(meta, folder.newFile().apply { writeBytes(data) })

    @Test fun lostAfterOfferDoesNotSendDataAndNewCopyCanBeSent() {
        val source = copy()
        assertTrue(source.available)
        assertTrue(source.file.delete())
        assertFalse(source.available)
        assertThrows(SourceUnavailable::class.java) {
            runBlocking { FileTransfer.send(source, { fail("Unexpected packet") }, {}) }
        }
        val packets = mutableListOf<Message>()
        copy().use { fresh ->
            runBlocking { FileTransfer.send(fresh, { packets.add(it) }, {}) }
        }
        assertEquals(2, packets.count { it is Message.Data })
        assertEquals(Message.End, packets.last())
    }

    @Test fun truncatedDuringTransferDoesNotSendEnd() {
        val source = copy()
        val packets = mutableListOf<Message>()
        assertThrows(SourceUnavailable::class.java) {
            runBlocking {
                FileTransfer.send(source, { packets.add(it) }, { source.file.writeBytes(byteArrayOf()) })
            }
        }
        assertFalse(source.available)
        assertTrue(packets.single() is Message.Data)
    }

    @Test fun failedTransportIsNotReportedAsMissingAudio() {
        val source = copy()
        val disconnected = IOException("Disconnected")
        val actual = assertThrows(IOException::class.java) {
            runBlocking { FileTransfer.send(source, { throw disconnected }, {}) }
        }
        assertSame(disconnected, actual)
        assertTrue(source.available)
    }
}
