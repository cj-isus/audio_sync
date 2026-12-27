package ru.audiosynchronizer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.audiosynchronizer.network.FileTransfer
import ru.audiosynchronizer.network.PreparedTrack
import ru.audiosynchronizer.protocol.*
import java.io.RandomAccessFile

class ResumeTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val data = ByteArray(2 * CHUNK_BYTES + 12) { (it + it / CHUNK_BYTES).toByte() }
    private val meta = Track("Запись", 44100, 2, data.size.toLong(), data.sha256())
    private val block = CHUNK_BYTES.toLong()

    private fun source() = PreparedTrack(meta, folder.newFile().also { it.writeBytes(data) })

    @Test fun onlyMissingBytesAreSentAndProgressCountsThePrefix() {
        val first = FileTransfer(folder.root, meta)
        first.put(data.copyOfRange(0, CHUNK_BYTES))
        val next = FileTransfer.open(folder.root, meta, first, true)
        assertSame(first, next)
        assertEquals(block, next.received)
        source().use { audio ->
            next.use { receiver ->
                val progress = mutableListOf<Long>()
                val packets = mutableListOf<Message>()
                runBlocking {
                    FileTransfer.send(audio, receiver.received, { message ->
                        packets.add(message)
                        if (message is Message.Data) receiver.put(message.bytes)
                    }) { progress.add(it) }
                }
                assertEquals(listOf(2 * block, meta.bytes), progress)
                assertEquals(3, packets.size)
                assertEquals(Message.End, packets.last())
                // Drop just before End. The receiver already owns the tail.
                val complete = FileTransfer.open(folder.root, meta, receiver, true)
                assertSame(receiver, complete)
                assertEquals(meta.bytes, complete.received)
                packets.clear()
                runBlocking {
                    FileTransfer.send(audio, complete.received, { packets.add(it) }) { fail("Unexpected data") }
                }
                assertEquals(listOf(Message.End), packets)
                complete.finish().use { assertArrayEquals(data, it.file.readBytes()) }
            }
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun changingThePeerOrAnyMetadataRestartsAndDisposesThePrefix() {
        val cases = listOf(meta, meta.copy(title = "Другая запись"), meta.copy(rate = 48000),
            meta.copy(channels = 1), meta.copy(bytes = meta.bytes + 4), meta.copy(hash = "0".repeat(64)))
        for (offered in cases) {
            val partial = FileTransfer(folder.root, meta)
            partial.put(data.copyOf(CHUNK_BYTES))
            val temp = folder.root.listFiles()!!.single()
            val supported = offered != meta
            FileTransfer.open(folder.root, offered, partial, supported).use { fresh ->
                assertNotSame(partial, fresh)
                assertFalse(temp.exists())
                assertEquals(0L, fresh.received)
            }
            assertTrue(folder.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun truncatedClosedEmptyAndNonBlockPrefixesAreDiscarded() {
        val partial = FileTransfer(folder.root, meta)
        partial.put(data.copyOf(CHUNK_BYTES))
        RandomAccessFile(folder.root.listFiles()!!.single(), "rw").use { it.setLength(16) }
        val closed = FileTransfer(folder.root, meta).apply { put(data.copyOf(CHUNK_BYTES)); close() }
        val unaligned = FileTransfer(folder.root, meta).apply { put(data.copyOf(200)) }
        for (old in listOf(partial, closed, unaligned, FileTransfer(folder.root, meta))) {
            FileTransfer.open(folder.root, meta, old, true).use { fresh ->
                assertNotSame(old, fresh)
                assertEquals(0L, fresh.received)
            }
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun badPrefixAndBadTailBothFailTheWholeDigest() {
        for (index in listOf(0, data.lastIndex)) {
            val bad = data.copyOf().apply { this[index]++ }
            val partial = FileTransfer(folder.root, meta)
            partial.put(bad.copyOf(CHUNK_BYTES))
            FileTransfer.open(folder.root, meta, partial, true).use { receiver ->
                receiver.put(bad.copyOfRange(CHUNK_BYTES, 2 * CHUNK_BYTES))
                receiver.put(bad.copyOfRange(2 * CHUNK_BYTES, bad.size))
                assertThrows(ProtocolError::class.java) { receiver.finish() }
            }
            assertTrue(folder.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun offsetMustBeABlockBoundaryOrTheExactEnd() {
        assertTrue(meta.canResumeAt(block))
        assertTrue(meta.canResumeAt(2 * block))
        assertTrue(meta.canResumeAt(meta.bytes))
        assertFalse(meta.canResumeAt(0L))
        source().use { audio ->
            for (bad in listOf(-block, 1L, block - 4, block + 4, meta.bytes + 4, 3 * block, Long.MAX_VALUE)) {
                assertThrows(ProtocolError::class.java) {
                    runBlocking { FileTransfer.send(audio, bad, { fail("Unexpected packet") }) {} }
                }
            }
        }
    }
}
