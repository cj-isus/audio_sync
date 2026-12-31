package ru.audiosynchronizer.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import ru.audiosynchronizer.protocol.CHUNK_BYTES
import ru.audiosynchronizer.protocol.MS
import ru.audiosynchronizer.protocol.Message
import ru.audiosynchronizer.protocol.ProtocolError
import ru.audiosynchronizer.protocol.SECOND

class IncomingQueueTest {
    private fun CoroutineScope.put(queue: IncomingQueue, message: Message, at: Long) =
        launch(start = CoroutineStart.UNDISPATCHED) { queue.send(message, at) }

    @Test fun clockBacklogPreservesWireOrderAndTheThreeBlockLimit() = runBlocking<Unit> {
        val queue = IncomingQueue()
        val blocks = List(4) { i -> Message.Data(ByteArray(CHUNK_BYTES) { i.toByte() }) }
        val first = Message.Quality(5 * MS, 7, MS)
        val readings = List(13) { i -> Message.Pong(i * SECOND, i * SECOND + MS, i * SECOND + 2 * MS) }
        val mixed = listOf(first, blocks[0]) + readings.take(6) + blocks[1] + readings.drop(6) + blocks[2]

        mixed.forEachIndexed { i, m -> assertTrue(put(queue, m, i.toLong()).isCompleted) }
        val fourth = put(queue, blocks.last(), mixed.size.toLong())
        assertFalse(fourth.isCompleted)
        withTimeout(3000) {
            assertEquals(IncomingQueue.Packet(first, 0), queue.next())
            yield()
            assertFalse(fourth.isCompleted)
            assertSame(blocks[0], queue.next()!!.message)
            fourth.join()
            queue.close()
            (mixed + blocks.last()).drop(2).forEachIndexed { i, m ->
                assertEquals(IncomingQueue.Packet(m, i + 2L), queue.next())
            }
            assertNull(queue.next())
        }
    }

    @Test fun playerCommandsKeepTheirOwnLimit() = runBlocking<Unit> {
        val queue = IncomingQueue()
        repeat(3) { assertTrue(put(queue, Message.Ack(it.toLong()), 0).isCompleted) }
        repeat(14) { assertTrue(put(queue, Message.Quality(5 * MS, 7, MS), 0).isCompleted) }
        val waiting = put(queue, Message.Leave, 0)
        assertFalse(waiting.isCompleted)
        assertEquals(Message.Ack(0), queue.next()!!.message)
        withTimeout(3000) { waiting.join() }
        queue.close()
    }

    @Test fun clockBacklogStaysBoundedAndReaderErrorsFollowCompleteMessages() = runBlocking<Unit> {
        val queue = IncomingQueue()
        repeat(19) { assertTrue(put(queue, Message.Pong(it.toLong(), 1, 2), it.toLong()).isCompleted) }
        val next = put(queue, Message.Pong(19, 1, 2), 19)
        assertFalse(next.isCompleted)
        withTimeout(3000) {
            assertEquals(Message.Pong(0, 1, 2), queue.next()!!.message)
            next.join()
            queue.close(ProtocolError("Truncated frame"))
            for (i in 1L..19L) assertEquals(Message.Pong(i, 1, 2), queue.next()!!.message)
            try {
                queue.next()
                fail("Missing reader failure")
            } catch (e: ProtocolError) {
                assertEquals("Truncated frame", e.message)
            }
        }
    }
}
