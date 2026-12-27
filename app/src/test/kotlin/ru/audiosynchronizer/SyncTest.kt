package ru.audiosynchronizer

import org.junit.Assert.*
import org.junit.Test
import ru.audiosynchronizer.protocol.*
import ru.audiosynchronizer.sync.*
import kotlin.math.abs
import kotlin.random.Random

class SyncTest {
    private val clock = ClockSynchronizer()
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
}
