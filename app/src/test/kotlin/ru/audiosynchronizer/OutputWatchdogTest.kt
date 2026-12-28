package ru.audiosynchronizer

import org.junit.Assert.*
import org.junit.Test
import ru.audiosynchronizer.audio.AudioStats
import ru.audiosynchronizer.audio.OutputWatchdog
import ru.audiosynchronizer.audio.OutputWatchdog.Failure
import ru.audiosynchronizer.protocol.MS

class OutputWatchdogTest {
    private val stream = OutputWatchdog()

    private fun poll(ms: Long, blocks: Long, lag: Long = 0, lost: Boolean = false): Failure? {
        stream.observe(AudioStats(callbacks = blocks, lost = lost), ms * MS)
        return stream.failure((ms + lag) * MS)
    }

    @Test fun aDelayedPollIsNotProofOfSilence() {
        assertNull(poll(0, 3100))
        assertNull(poll(3100, 3100))
        assertNull(poll(3185, 3101))
        assertNull(poll(8600, 3101))
        assertNull(poll(8999, 3101))
        assertNull(poll(9001, 3102))
    }

    @Test fun returningToTheUiLateDoesNotFabricateAnOutage() {
        assertNull(poll(100, 20))
        assertNull(poll(185, 20, lag = 4_100))
        assertNull(poll(4390, 25))
    }

    @Test fun rejectAStaleConfirmationAndAllowProgressAtTheNextPoll() {
        assertNull(poll(0, 20))
        assertNull(poll(2000, 20))
        assertNull(poll(3500, 20, lag = 301))
        assertNull(poll(3890, 21))
        assertNull(poll(6500, 21))
        assertNull(poll(6900, 21))
    }

    @Test fun aFrozenCounterWithFreshConfirmationStopsTheOutput() {
        assertNull(poll(0, 20))
        assertNull(poll(2000, 20))
        assertNull(poll(3499, 20))
        assertEquals(Failure.STALLED, poll(3500, 20))
    }

    @Test fun longGapStillNeedsAnIndependentConfirmation() {
        assertNull(poll(0, 110))
        assertNull(poll(5600, 110))
        assertNull(poll(5999, 110))
        assertEquals(Failure.STALLED, poll(6000, 110))
    }

    @Test fun explicitDisconnectIsImmediateEvenWhenCountersAdvance() {
        assertNull(poll(0, 5))
        assertEquals(Failure.DISCONNECTED, poll(85, 6, lag = 700, lost = true))
    }

    @Test fun aFreshHandleHasItsOwnDeadline() {
        assertNull(poll(0, 90))
        assertNull(poll(2600, 90))
        val next = OutputWatchdog()
        next.observe(AudioStats(callbacks = 90), 4800 * MS)
        assertNull(next.failure(4800 * MS))
    }
}
