package ru.audiosynchronizer.sync

import ru.audiosynchronizer.protocol.MS
import ru.audiosynchronizer.protocol.SECOND
import kotlin.math.abs
import kotlin.math.roundToLong

/** NTP four-timestamp exchange. All offsets are host minus listener, in nanoseconds.
 * Outliers from a blocked TCP send, a GC pause or a sleeping radio shouldn't retime the song.
 */
class ClockSynchronizer {
    private data class Sample(val time: Long, val offset: Long, val rtt: Long)
    private val samples = ArrayDeque<Sample>()
    private var reference = 0L
    private var base = 0L
    private var rate = 0.0
    var roundTripNs = 0L
        private set
    var jitterNs = 0L
        private set
    val count get() = samples.size
    val ready get() = count >= MIN_SAMPLES && roundTripNs <= 240 * MS && jitterNs <= 35 * MS
    val driftPpm get() = rate * 1e6

    fun offsetAt(now: Long): Long = base + ((now - reference) * rate).roundToLong()

    fun observe(t1: Long, t2: Long, t3: Long, t4: Long): Boolean {
        if (t1 < 0 || t2 < 0 || t3 < t2 || t4 <= t1 || t4 - t1 > SECOND || t3 - t2 > t4 - t1) return false
        if (samples.isNotEmpty() && t1 <= samples.last().time) return false
        val rtt = (t4 - t1) - (t3 - t2)
        if (rtt > 350 * MS) return false
        val mid = t1 + (t4 - t1) / 2
        val offset = (t2 + (t3 - t2) / 2) - mid
        // Discard nonsensical clock epochs before taking differences or projecting anchors.
        if (abs(offset) > 10L * 366 * 86400 * SECOND) return false
        val wasReady = ready
        val predicted = offsetAt(mid)
        samples.addLast(Sample(mid, offset, rtt))
        while (count > 40 || (count > 1 && mid - samples.first().time > 45 * SECOND)) samples.removeFirst()
        val fast = samples.sortedBy { it.rtt }.take((count + 1) / 2)
        roundTripNs = fast.map { it.rtt }.median()
        val center = fast.map { it.offset }.median()
        jitterNs = fast.map { abs(it.offset - center) }.median()
        // Estimate skew only from a long enough baseline. Low RTT samples reduce Wi-Fi queue bias.
        val points = fast.filter { abs(it.offset - center) <= maxOf(3 * MS, 4 * jitterNs) }
        val span = points.maxOf { it.time } - points.minOf { it.time }
        if (span >= 12 * SECOND && points.size >= 6) {
            val meanX = points.map { (it.time - mid).toDouble() }.average()
            val meanY = points.map { (it.offset - center).toDouble() }.average()
            var xx = 0.0
            var xy = 0.0
            for (p in points) {
                val x = (p.time - mid).toDouble() - meanX
                xx += x * x
                xy += x * ((p.offset - center).toDouble() - meanY)
            }
            if (xx > 0) rate += 0.2 * ((xy / xx).coerceIn(-0.00025, 0.00025) - rate)
        }
        val measured = points.map { it.offset + ((mid - it.time) * rate).roundToLong() }.median()
        base = if (wasReady && ready) predicted + ((measured - predicted) / 4).coerceIn(-MS, MS) else measured
        reference = mid
        return true
    }

    private fun List<Long>.median(): Long {
        val s = sorted()
        val a = s[(s.size - 1) / 2]
        return a + (s[s.size / 2] - a) / 2
    }

    companion object { const val MIN_SAMPLES = 7 }
}
