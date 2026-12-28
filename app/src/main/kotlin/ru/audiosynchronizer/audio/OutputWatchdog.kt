package ru.audiosynchronizer.audio

import ru.audiosynchronizer.protocol.MS

/**
 * One monitor per open stream. A blocked poll or a late UI dispatch is not evidence
 * of a dead output. Confirm a stopped counter with a later, fresh observation.
 */
internal class OutputWatchdog {
    private var callbacks = -1L
    private var advancedAt = 0L
    private var sampledAt = 0L
    private var suspectedAt: Long? = null
    private var lost = false

    fun observe(stats: AudioStats, timeNs: Long) {
        lost = stats.lost
        if (stats.callbacks != callbacks || timeNs < sampledAt) {
            advancedAt = timeNs
            callbacks = stats.callbacks
            suspectedAt = null
        } else if (suspectedAt == null && timeNs - advancedAt >= 2000 * MS) {
            suspectedAt = timeNs
        }
        sampledAt = timeNs
    }

    fun failure(nowNs: Long): Failure? {
        if (lost) return Failure.DISCONNECTED
        val since = suspectedAt ?: return null
        if (sampledAt - advancedAt < 3500 * MS || sampledAt - since < 400 * MS) return null
        if (nowNs - sampledAt !in 0L..300 * MS) return null
        return Failure.STALLED
    }

    enum class Failure { DISCONNECTED, STALLED }
}
