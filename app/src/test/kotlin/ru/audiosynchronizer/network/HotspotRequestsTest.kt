package ru.audiosynchronizer.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotRequestsTest {
    private val requests = HotspotRequests()
    private val state get() = requests.info.value
    private fun begin() = checkNotNull(requests.begin())

    private class Reservation(private val onClose: () -> Unit = {}) : AutoCloseable {
        var closes = 0
        override fun close() {
            closes++
            onClose()
        }
    }

    @Test fun systemTetheringCanFailAnAlreadyRunningHotspotAndRetryImmediately() {
        val first = begin()
        val old = Reservation { first.failed("late stop") }
        assertNull(requests.begin())
        first.started(old, "first", "test")
        assertNull(requests.begin())
        first.timeout()
        assertEquals("first", state.ssid)
        first.failed("incompatible")
        assertEquals(1, old.closes)
        assertEquals(HotspotInfo(error = "incompatible", stoppedBySystem = true), state)

        val retry = begin()
        assertEquals(HotspotInfo(starting = true), state)
        first.timeout()
        first.failed("late failure")
        assertTrue(state.starting)
        val current = Reservation()
        retry.started(current, "second", "test")
        val late = Reservation()
        first.started(late, "stale", "test")
        first.failed("late stop")
        assertEquals(1, late.closes)
        assertEquals(0, current.closes)
        assertEquals(HotspotInfo("second", "test"), state)
        requests.stop()
        assertEquals(1, current.closes)
        assertEquals(HotspotInfo(), state)
    }

    @Test fun initialFailureOrTimeoutDoesNotClaimTheSystemStoppedAnActiveNetwork() {
        val denied = begin()
        denied.failed("permission")
        assertEquals(HotspotInfo(error = "permission"), state)
        val pending = begin()
        pending.timeout()
        assertFalse(state.starting)
        assertFalse(state.stoppedBySystem)
        assertTrue(!state.error.isNullOrBlank())
        val late = Reservation()
        pending.started(late, "too late", "test")
        assertEquals(1, late.closes)
        assertNull(state.ssid)
        begin()
        assertEquals(HotspotInfo(starting = true), state)
    }

    @Test fun manualStopInvalidatesPendingAndRunningCallbacksEvenWhenCloseThrows() {
        val pending = begin()
        requests.stop()
        val late = Reservation()
        pending.started(late, "cancelled", "test")
        pending.failed("stopped")
        assertEquals(1, late.closes)
        assertEquals(HotspotInfo(), state)

        val running = begin()
        val held = Reservation { error("already closed by Android") }
        running.started(held, "active", "test")
        requests.stop()
        running.failed("late failure")
        requests.stop()
        assertEquals(1, held.closes)
        assertEquals(HotspotInfo(), state)
        begin()
        assertTrue(state.starting)
    }

    @Test fun invalidNetworkParametersCloseTheReservationWithoutAdvertisingIt() {
        for ((ssid, key) in listOf(null to "test", "test" to " ", "" to "test", "test" to null)) {
            val resource = Reservation()
            begin().started(resource, ssid, key)
            assertEquals(1, resource.closes)
            assertNull(state.ssid)
            assertNull(state.passphrase)
            assertFalse(state.stoppedBySystem)
            assertFalse(state.starting)
            assertTrue(!state.error.isNullOrBlank())
        }
    }
}
