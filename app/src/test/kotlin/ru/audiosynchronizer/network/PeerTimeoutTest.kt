package ru.audiosynchronizer.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.audiosynchronizer.protocol.MS
import ru.audiosynchronizer.protocol.SECOND

class PeerTimeoutTest {
    private val start = 30 * SECOND

    private fun expired(dueMs: Long, nowMs: Long, receivedMs: Long = 0, playing: Boolean = true) =
        peerTimedOut(start + receivedMs * MS, start + dueMs * MS, start + nowMs * MS, playing)

    @Test fun ordinarySilenceStillExpiresJustAfterThePlaybackDeadline() {
        val limit = start + 2200 * MS
        assertFalse(peerTimedOut(start, limit, limit, true))
        assertTrue(peerTimedOut(start, limit, limit + 1, true))
        assertTrue(expired(2400, 2400))
    }

    @Test fun aLateCheckMustMissAFullTickAndCrossTheDeadline() {
        assertTrue(expired(2000, 2399))
        assertFalse(expired(2000, 2400))
        assertFalse(expired(2200, 2600))
        assertTrue(expired(2201, 2601))
    }

    @Test fun aSecondDelayedCheckCannotExtendTheSameSilence() {
        assertFalse(expired(400, 4400))
        assertTrue(expired(4800, 4800))
        assertTrue(expired(4800, 7200))
    }

    @Test fun aHeartbeatAfterWakeResetsTheDeadline() {
        assertFalse(expired(400, 4400))
        assertFalse(expired(4800, 4800, receivedMs = 4600))
        assertFalse(expired(6800, 6800, receivedMs = 4600))
        assertTrue(expired(7200, 7200, receivedMs = 4600))
    }

    @Test fun veryOldConnectionsCloseEvenWhenTheCheckWasLate() {
        assertFalse(expired(400, 7999))
        assertTrue(expired(400, 8000))
        assertTrue(expired(400, 60_000))
    }

    @Test fun preparationAndPauseKeepTheirLongerTimeout() {
        assertFalse(expired(1500, 9000, playing = false))
        assertTrue(expired(1500, 9001, playing = false))
        assertFalse(expired(1500, 3300))
        assertTrue(expired(3700, 3700))
    }

    @Test fun aConcurrentReadCanBeNewerThanTheTimerSample() {
        assertFalse(expired(4800, 4800, receivedMs = 4801))
    }
}
