package ru.audiosynchronizer

import org.junit.Assert.*
import org.junit.Test
import ru.audiosynchronizer.network.*
import ru.audiosynchronizer.protocol.Endpoint
import ru.audiosynchronizer.protocol.Track
import ru.audiosynchronizer.service.NotificationState
import ru.audiosynchronizer.sync.Phase
import ru.audiosynchronizer.sync.PlayerState
import ru.audiosynchronizer.sync.Role

class ReconnectWindowTest {
    private val began = 12_345_650L
    private val pin = "f70e" + "0".repeat(60)
    private val known = Endpoint("192.168.10.3")
    private val moved = Nearby("AudioSync-F70E", "192.168.10.14")

    @Test fun delayedAddressCanReturnAfterSixImmediateFailures() {
        for (until in listOf(10_272L, 15_000L, 20_000L, 45_000L, 55_000L)) {
            val window = ReconnectWindow(false, began)
            var now = began
            while (now - began < until) {
                val wait = requireNotNull(window.nextDelayMs(now))
                assertTrue(wait in 1..2500L)
                now += wait
            }
            assertTrue(window.attempt >= 6)
            assertTrue(now - began - until < 2500L)
            assertEquals(60_000L - (now - began), window.remainingMs(now))
            assertNotNull(window.nextDelayMs(now))
            assertTrue(window.attempt > 6)
        }
    }

    @Test fun tcpAndTlsWaitsDoNotExtendTheDeadline() {
        val window = ReconnectWindow(false, began)
        var now = began
        repeat(5) {
            now += requireNotNull(window.nextDelayMs(now))
            now += 4500L
        }
        assertTrue(window.remainingMs(now) in 1..35_000L)
        now += 8_000L
        assertEquals(60_000L - (now - began), window.remainingMs(now))
        assertEquals(3L, window.nextDelayMs(began + 59_997L))
        assertNull(window.nextDelayMs(began + 60_000L))
        assertEquals(0L, window.remainingMs(began + 135_000L))
    }

    @Test fun serverHasTimeToAcceptLastAttemptAndManualRetryStartsAfresh() {
        val server = ReconnectWindow(true, began + 2000L)
        val client = ReconnectWindow(false, began)
        val time = began + 60_000L
        assertNull(client.nextDelayMs(time))
        assertTrue(server.remainingMs(time) > 15_000L)
        assertEquals(250L, server.nextDelayMs(time))
        assertNull(server.nextDelayMs(began + 77_000L))
        val retry = ReconnectWindow(false, time + 25_000L)
        assertEquals(0, retry.attempt)
        assertEquals(60_000L, retry.remainingMs(time + 25_000L))
    }

    @Test fun serverNoticingTheOutageFirstStillCoversTheClientWindow() {
        val server = ReconnectWindow(true, began)
        val delayed = began + 9_000L
        val client = ReconnectWindow(false, delayed)
        val lastMs = delayed + 59_999L
        assertEquals(1L, client.nextDelayMs(lastMs))
        assertEquals(6_001L, server.remainingMs(lastMs))
        assertNotNull(server.nextDelayMs(lastMs))
    }

    @Test fun rediscoveredAddressStillRequiresTheFullOriginalCertificate() {
        val window = ReconnectWindow(false, began)
        window.nextDelayMs(began)
        assertEquals(Endpoint(moved.host, pin), window.destination(known, pin, listOf(moved)))
        window.nextDelayMs(began + 2000L)
        assertEquals(known.copy(pin = pin), window.destination(known, pin, listOf(moved)))
        window.nextDelayMs(began + 8000L)
        assertEquals(Endpoint(moved.host, pin), window.destination(known.copy(pin = pin), pin, listOf(moved)))
    }

    @Test fun missingAmbiguousAndInvalidAnnouncementsKeepOriginalAddress() {
        val window = ReconnectWindow(false, began)
        window.nextDelayMs(began)
        for (results in listOf(
            emptyList(),
            listOf(moved.copy(name = "AudioSync-FFFF")),
            listOf(moved.copy(name = "AudioSync-F70Extra")),
            listOf(moved.copy(host = "203.0.113.1")),
            listOf(moved.copy(host = "127.0.0.1")),
            listOf(moved.copy(host = "example.invalid")),
            listOf(moved, moved.copy(host = "192.168.10.15"))
        )) assertEquals(known.copy(pin = pin), window.destination(known, pin, results))
    }

    @Test fun recoveryNeverPromptsForInitialApprovalOrEnablesPlayWhileOffline() {
        val player = PlayerState(Phase.PAUSED, Track("Тест", 48_000, 2, 192_000, "0".repeat(64)))
        fun notice(step: LinkStep, recovering: Boolean, role: Role = Role.HOST) =
            NotificationState.from(role, PeerState(step, recovering = recovering), player)
        val initial = notice(LinkStep.VERIFY, false)
        assertFalse(initial.recovering)
        for (step in listOf(LinkStep.RETURNING, LinkStep.VERIFY, LinkStep.SYNC, LinkStep.FAILED)) {
            val view = notice(step, true)
            assertNotEquals(initial.subtitle, view.subtitle)
            assertTrue(view.recovering)
            assertFalse(view.play || view.pause)
        }
        assertTrue(notice(LinkStep.ONLINE, false).play)
        assertFalse(notice(LinkStep.ONLINE, false, Role.LISTENER).play)
    }
}
