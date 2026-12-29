package ru.audiosynchronizer

import org.junit.Assert.*
import org.junit.Test
import ru.audiosynchronizer.audio.OutputRevision
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.sync.*
import kotlin.math.abs
import kotlin.random.Random

class SyncTest {
    private val clock = ClockSynchronizer()
    private val sampleTrack = Track("Проверка", 48_000, 2, 192_000, "a".repeat(64))

    @Test fun documentFromAnotherSessionIsNeverAcceptedByTheNextHost() {
        val state = PlayerState()
        assertNotNull(state.selectionError(71, 72, Role.HOST, online = true))
        assertNotNull(state.selectionError(71, 72, Role.SOLO, online = false))
        assertNotNull(state.selectionError(0, 0, Role.HOST, online = true))
        assertNotNull(state.selectionError(0, 72, Role.SOLO, online = false))
        assertNotNull(state.selectionError(71, 71, Role.LISTENER, online = true))
        assertNotNull(state.selectionError(71, 0, Role.HOME, online = false))
    }

    @Test fun sameSessionPickerAllowsSoloOrConnectedHostAfterRotation() {
        val oldTrack = PlayerState(Phase.PAUSED, sampleTrack)
        assertNull(oldTrack.selectionError(73, 73, Role.SOLO, online = false))
        assertNull(oldTrack.selectionError(73, 73, Role.HOST, online = true))
        assertNull(PlayerState().selectionError(73, 73, Role.HOST, online = true))
    }

    @Test fun documentResultDuringRecoveryOrTransferExplainsHowToRetry() {
        val state = PlayerState(Phase.PAUSED, sampleTrack)
        val offline = state.selectionError(74, 74, Role.HOST, online = false)
        assertTrue(offline.orEmpty().contains("выберите файл заново"))
        for (phase in listOf(Phase.DECODING, Phase.SENDING, Phase.CLEARING, Phase.RECEIVING)) {
            val busy = state.copy(phase = phase).selectionError(74, 74, Role.HOST, online = true)
            assertTrue(busy.orEmpty().contains("выберите файл заново"))
        }
    }

    @Test fun listenerPauseKeepsPositionAndSettingsWithoutAddingAnError() {
        val state = PlayerState(Phase.PLAYING, sampleTrack, delayMs = -32, output = Output.LEFT)
        val paused = state.stoppedAt(274 * MS, byListener = true)
        assertEquals(Phase.PAUSED, paused.phase)
        assertEquals(274 * MS, paused.positionNs)
        assertTrue(paused.canPlay)
        assertTrue(paused.pausedByListener)
        assertNull(paused.notice)
        assertEquals(-32, paused.delayMs)
        assertEquals(Output.LEFT, paused.output)
        assertFalse(paused.stoppedAt(510 * MS).pausedByListener)
    }

    @Test fun pauseDuringCountdownClearsOnNextStart() {
        val pending = PlayerState(Phase.COUNTDOWN, sampleTrack, countdownNs = 2 * SECOND)
        val paused = pending.stoppedAt(0, byListener = true)
        assertEquals(Phase.READY, paused.phase)
        assertEquals(0L, paused.countdownNs)
        assertTrue(paused.pausedByListener)
        val starting = paused.preparingOutput()
        assertEquals(Phase.PRIMING, starting.phase)
        assertFalse(starting.pausedByListener)
        assertFalse(starting.canPlay)
    }

    @Test fun listenerPauseDoesNotReplaceErrorsOrEndOfTrack() {
        val state = PlayerState(Phase.PLAYING, sampleTrack, notice = "Проверьте аудиовыход.")
        val paused = state.stoppedAt(500 * MS, byListener = true)
        assertEquals(state.notice, paused.notice)
        assertNull(paused.preparingOutput().notice)
        val end = state.stoppedAt(sampleTrack.durationNs, byListener = true)
        assertEquals(Phase.ENDED, end.phase)
        assertFalse(end.pausedByListener)
    }

    private fun sample(at: Long, offset: Long, outward: Long = 2*MS, back: Long = 2*MS, work: Long = MS): Boolean =
        clock.observe(at, at+outward+offset, at+outward+offset+work, at+outward+back+work)

    @Test fun differentUptimesAndUnits() {
        val shift = 35_487 * SECOND
        repeat(6) { assertTrue(sample((it+1L)*SECOND,shift)) }
        assertFalse(clock.ready)
        assertTrue(sample(8*SECOND,shift))
        assertTrue(clock.ready)
        assertEquals(shift,clock.offsetAt(10*SECOND))
        assertEquals(4*MS,clock.roundTripNs)
        assertEquals(0,clock.jitterNs)
    }

    @Test fun followerBootedFirst() {
        repeat(9) { sample((it+900L)*SECOND,-800*SECOND) }
        assertEquals(-800*SECOND,clock.offsetAt(910*SECOND))
    }

    @Test fun slowButSymmetricWifiConverges() {
        repeat(10) { sample((it+1L)*SECOND,85*MS,31*MS,31*MS,5*MS) }
        assertTrue(clock.ready)
        assertEquals(85*MS,clock.offsetAt(11*SECOND))
        assertEquals(62*MS,clock.roundTripNs)
    }

    @Test fun malformedAndReplayedProbesDoNotAdvanceClock() {
        assertFalse(clock.observe(-1,5,6,9))
        assertFalse(clock.observe(100,5,4,103))
        assertFalse(clock.observe(100,0,500,110))
        assertFalse(clock.observe(1,1,1,2*SECOND))
        assertTrue(sample(SECOND,4*SECOND))
        assertFalse(sample(SECOND,4*SECOND))
        assertEquals(1,clock.count)
    }

    @Test fun spikesDoNotMoveTimeline() {
        repeat(40) {
            sample((it+1L)*SECOND,75*SECOND,if (it%3 == 0) 190*MS else 2*MS,2*MS)
        }
        assertTrue(clock.ready)
        assertTrue(abs(clock.offsetAt(42*SECOND) - 75*SECOND) < MS)
        assertFalse(sample(50*SECOND,75*SECOND,500*MS))
    }

    @Test fun skewAndJitterForFiveMinutes() {
        val rnd = Random(31)
        var maxError = 0L
        repeat(300) {
            val t = (it + 1L) * SECOND
            val offset = 19*SECOND + it*75_000L
            val a = if (it % 9 == 0) 85*MS else rnd.nextLong(MS,2*MS)
            sample(t,offset,a,rnd.nextLong(MS,2*MS))
            if (it > 60) maxError = maxOf(maxError,abs(clock.offsetAt(t) - offset))
        }
        assertTrue("Clock error = $maxError ns",maxError < 2 * MS)
        assertEquals(75.0,clock.driftPpm,45.0)
        assertTrue(clock.count <= 40)
    }

    @Test fun staleAckCannotStartAfterPause() {
        val manager = TimelineManager()
        val attempt = manager.arm()
        manager.pause(3*SECOND,5*SECOND)
        assertNull(manager.start(attempt,6*SECOND,MS,0,8*SECOND))
        assertFalse(manager.timeline.playing)
    }

    @Test fun onlyMostRecentRequestCanStart() {
        val m = TimelineManager()
        val a = m.arm()
        val b = m.arm()
        assertNull(m.start(a,SECOND,5*MS,0,4*SECOND))
        val t = m.start(b,SECOND,5*MS,2*SECOND,4*SECOND)!!
        assertEquals(2*SECOND,t.position(SECOND,4*SECOND))
        assertEquals(3*SECOND,t.position(t.atNs+SECOND,4*SECOND))
        assertEquals(4*SECOND,t.position(t.atNs+10*SECOND,4*SECOND))
        assertNull(m.start(b,SECOND,5*MS,2*SECOND,4*SECOND))
    }

    @Test fun duplicateAndStaleAnchorsAreIgnored() {
        val m = TimelineManager()
        assertTrue(m.accept(Timeline(12,SECOND,SECOND,true)))
        assertFalse(m.accept(Timeline(11,SECOND,0,false)))
        assertFalse(m.accept(Timeline(12,SECOND,0,false)))
        assertTrue(m.timeline.playing)
        assertTrue(m.accept(Timeline(13,2*SECOND,2*SECOND,false)))
        assertEquals(2*SECOND,m.timeline.position(10*SECOND,30*SECOND))
    }

    @Test fun replayAfterEndAndPausedSeek() {
        val m = TimelineManager()
        val t = m.start(m.arm(),SECOND,200*MS,4*SECOND,4*SECOND)!!
        assertEquals(0L,t.fromNs)
        assertTrue(t.atNs > 2*SECOND)
        val seek = m.move(3*SECOND,4*SECOND,false,MS)
        assertEquals(3*SECOND,seek.position(6*SECOND,8*SECOND))
    }

    @Test fun listenerRemainsPrimedAcrossLastMomentSeek() {
        val host = TimelineManager()
        val listener = TimelineManager()
        val duration = 30 * SECOND
        val start = host.start(host.arm(), SECOND, 4 * MS, 27 * SECOND, duration)!!
        assertTrue(listener.accept(start))
        val end = start.atNs + 3 * SECOND
        assertFalse(host.shouldFinish(end + 299 * MS, duration, false))
        assertTrue(host.shouldFinish(end + 300 * MS, duration, false))
        assertFalse(listener.shouldFinish(end + 302 * MS, duration, true))
        assertFalse(listener.shouldFinish(end + 1999 * MS, duration, true))
        assertTrue(listener.shouldFinish(end + 2 * SECOND, duration, true))
        val move = host.move(20 * SECOND, end - 10 * MS, true, 120 * MS)
        assertTrue(listener.accept(move))
        assertFalse(listener.shouldFinish(end + 2 * SECOND, duration, true))
        assertEquals(21 * SECOND, listener.timeline.position(move.atNs + SECOND, duration))
        assertTrue(listener.accept(host.pause(duration, move.atNs + 10 * SECOND)))
        assertFalse(listener.shouldFinish(move.atNs + 13 * SECOND, duration, true))
    }

    @Test fun asymmetricSuspendDoesNotChangeBootTimeMapping() {
        // The two clocks advance during pause even if either CPU stops. Model different
        // accumulated uptime losses and check the first start after wake on both sides.
        val bootGap = 900 * SECOND
        repeat(40) { sample((it + 1L) * 900 * MS, bootGap) }
        val manager = TimelineManager()
        var boot = 40 * SECOND
        for (sleepMs in listOf(450L, -950L, 3500L)) {
            val hostUptime = boot + bootGap - (-sleepMs).coerceAtLeast(0) * MS
            val listenerUptime = boot - sleepMs.coerceAtLeast(0) * MS
            assertNotEquals(bootGap, hostUptime - listenerUptime)
            assertTrue(sample(boot, bootGap))
            assertTrue(clock.ready)
            val start = manager.start(manager.arm(), boot + bootGap, clock.roundTripNs, SECOND, 9 * SECOND)!!
            val localStart = start.atNs - clock.offsetAt(boot)
            assertEquals(start.atNs - (boot + bootGap), localStart - boot)
            assertEquals(2 * SECOND, start.position(localStart + SECOND + clock.offsetAt(boot), 9 * SECOND))
            boot += 4 * SECOND
        }
    }

    @Test fun seekAllowsNetworkToSlowDownWithEarlyTrim() {
        repeat(40) { sample((it + 1L) * 900 * MS, 28 * SECOND) }
        val now = 40 * SECOND
        assertTrue(sample(now, 28 * SECOND, 120 * MS, 120 * MS))
        assertEquals(4 * MS, clock.roundTripNs)
        val m = TimelineManager()
        val play = m.start(m.arm(), now, clock.roundTripNs, 0, 10 * SECOND)!!
        val seek = m.move(SECOND, now, true, clock.roundTripNs)
        for (t in listOf(play, seek)) {
            val waitMs = m.ackWaitMs(t, now)
            assertTrue(waitMs > 240)
            assertTrue(now + waitMs * MS < t.atNs - 250 * MS)
            assertEquals(1L, m.ackWaitMs(t, t.atNs))
        }
    }

    @Test fun missingAckLeavesTimeToCancelEvenWhenOnlyTheListenerPlaysEarly() {
        val m = TimelineManager()
        val now = 42 * SECOND
        for (rtt in listOf(0L, 4L, 50L, 120L, 240L)) {
            val start = m.start(m.arm(), now, rtt * MS, 0, 30 * SECOND)!!
            val seek = m.move(2 * SECOND, now, true, rtt * MS)
            for (t in listOf(start, seek)) {
                val wait = m.ackWaitMs(t, now)
                assertTrue(wait > 240)
                assertTrue(now + (wait + 140) * MS <= t.atNs - 250 * MS)
                assertEquals(wait - 12, m.ackWaitMs(t, now + 12 * MS))
            }
        }
    }

    @Test fun listenerRejectsLatePlayButStillAcceptsOlderHostsAndPausedAnchors() {
        val m = TimelineManager()
        val start = Timeline(1, 4 * SECOND, 0L, true)
        assertFalse(m.missedStart(start, start.atNs - 300 * MS, -250))
        assertFalse(m.missedStart(start, start.atNs - 250 * MS - 1, -250))
        assertTrue(m.missedStart(start, start.atNs - 250 * MS, -250))
        assertFalse(m.missedStart(start, start.atNs - MS, 0))
        assertTrue(m.missedStart(start, start.atNs, 0))
        assertTrue(m.missedStart(start, start.atNs + MS, 250))
        assertFalse(m.missedStart(start.copy(playing = false), 10 * SECOND, -250))
    }

    @Test fun aMissedSeekStaysSilentWhileTheFollowingSeekCanStillStart() {
        val sender = TimelineManager()
        val receiver = TimelineManager()
        val now = 15 * SECOND
        val earlier = sender.move(5 * SECOND, now, true, 0)
        val next = sender.move(9 * SECOND, now + 240 * MS, true, 0)
        val arrival = now + 410 * MS
        assertTrue(receiver.acceptForOutput(earlier, arrival, -250))
        assertEquals(earlier.copy(playing = false), receiver.timeline)
        assertTrue(receiver.acceptForOutput(next, arrival, -250))
        assertEquals(next, receiver.timeline)
        assertFalse(receiver.acceptForOutput(earlier, arrival, 0))
        assertEquals(next, receiver.timeline)
        val stop = sender.pause(9 * SECOND, arrival)
        assertTrue(receiver.acceptForOutput(stop, arrival + SECOND, -250))
        assertEquals(stop, receiver.timeline)
    }

    @Test fun userTrimTakesEffectOnceWithoutChangingWireRevision() {
        val stream = OutputRevision()
        val t = Timeline(16, 20 * SECOND, 0, true)
        val initial = stream.forSchedule(t, 0)
        val manual = stream.forSchedule(t, 20)
        assertTrue(manual > initial)
        repeat(30) { assertEquals(manual, stream.forSchedule(t, 20)) }
        val earlier = stream.forSchedule(t, -1)
        assertTrue(earlier > manual)
        assertEquals(16L, t.revision)
        assertTrue(stream.forSchedule(t.copy(revision = 17), -1) > earlier)
        assertEquals(0L, stream.forSchedule(Timeline(), 0))
        assertTrue(stream.forSchedule(t, -1) > earlier)
    }
}
