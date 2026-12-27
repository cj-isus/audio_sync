package ru.audiosynchronizer.sync

import ru.audiosynchronizer.protocol.MS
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
        val lead = (650 * MS + 3 * rtt.coerceIn(0, 250 * MS))
        val position = if (fromNs >= durationNs) 0 else fromNs.coerceAtLeast(0)
        return commit(Timeline(revision, now + lead, position, true))
    }

    fun pause(position: Long, now: Long) = commit(Timeline(++serial, now, position.coerceAtLeast(0), false))
    fun move(position: Long, now: Long, playing: Boolean, rtt: Long) =
        commit(Timeline(++serial, now + if (playing) 300 * MS + 2 * rtt else 0, position.coerceAtLeast(0), playing))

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
