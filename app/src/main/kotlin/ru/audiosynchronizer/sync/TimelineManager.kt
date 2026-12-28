package ru.audiosynchronizer.sync

import ru.audiosynchronizer.audio.MAX_TRIM_MS
import ru.audiosynchronizer.protocol.MS
import ru.audiosynchronizer.protocol.SECOND
import ru.audiosynchronizer.protocol.Timeline

/** The leader is the only writer of timeline revisions. A new play follows two successful primes. */
class TimelineManager {
    var timeline = Timeline()
        private set
    private var serial = 0L
    var priming: Long? = null
        private set

    fun arm(): Long = (++serial).also { priming = it }

    fun start(revision: Long, now: Long, rtt: Long, fromNs: Long, durationNs: Long): Timeline? {
        if (revision != priming || revision <= timeline.revision || durationNs <= 0) return null
        val lead = 850 * MS + 3 * rtt.coerceIn(0, 250 * MS)
        val position = if (fromNs >= durationNs) 0 else fromNs.coerceAtLeast(0)
        return commit(Timeline(revision, now + lead, position, true))
    }

    fun pause(position: Long, now: Long) = commit(Timeline(++serial, now, position.coerceAtLeast(0), false))
    fun move(position: Long, now: Long, playing: Boolean, rtt: Long): Timeline {
        // The filtered RTT can still reflect a fast Wi-Fi link just after congestion starts.
        // Leave time for one full round trip even with the earliest allowed output trim.
        val lead = if (playing) 650 * MS + 2 * rtt.coerceIn(0, 250 * MS) else 0L
        return commit(Timeline(++serial, now + lead, position.coerceAtLeast(0), playing))
    }

    fun ackWaitMs(t: Timeline, now: Long): Long {
        // Trim belongs to each device and can change even during the countdown.
        // Leave 140 ms to deliver a cancellation before either output could start.
        val earliest = t.atNs - MAX_TRIM_MS * MS
        return ((earliest - now) / MS - 140).coerceAtLeast(1)
    }

    // A delayed command must not start a speaker in the middle of a missed countdown.
    // Use this listener's actual trim so a shorter lead from an older host still works.
    fun missedStart(t: Timeline, now: Long, trimMs: Int): Boolean =
        t.playing && now >= t.atNs + trimMs.coerceIn(-MAX_TRIM_MS, 0) * MS

    // Keep the revision even for a missed start. A newer seek might already be
    // on its way and can still use the primed output.
    fun acceptForOutput(remote: Timeline, now: Long, trimMs: Int): Boolean =
        accept(if (missedStart(remote, now, trimMs)) remote.copy(playing = false) else remote)

    // The host sends the final paused anchor after the latest allowed local output trim.
    // The listener must still be able to accept a seek while that decision is in flight.
    fun shouldFinish(now: Long, durationNs: Long, listener: Boolean): Boolean {
        val tail = if (listener) 2 * SECOND else 300 * MS
        return timeline.playing && now - timeline.atNs >= durationNs - timeline.fromNs + tail
    }

    fun accept(remote: Timeline): Boolean {
        if (remote.revision <= timeline.revision) return false
        serial = maxOf(serial, remote.revision)
        commit(remote)
        return true
    }

    private fun commit(t: Timeline): Timeline {
        timeline = t
        priming = null
        return t
    }
}
