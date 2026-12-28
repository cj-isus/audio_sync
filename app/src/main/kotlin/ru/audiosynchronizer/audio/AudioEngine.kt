package ru.audiosynchronizer.audio

import android.os.ParcelFileDescriptor
import ru.audiosynchronizer.network.PreparedTrack
import ru.audiosynchronizer.protocol.*
import java.io.Closeable

internal const val MAX_TRIM_MS = 250

data class AudioStats(
    val renderedNs: Long = 0, val latencyNs: Long = -1, val callbacks: Long = 0,
    val signalFrames: Long = 0, val xruns: Long = -1, val lost: Boolean = false
)

/** Only explicit position or trim changes should realign the renderer. A refreshed
 * estimate of the two devices' clock offset keeps the current revision for smooth drift correction. */
internal class OutputRevision {
    private var serial = 0L
    private var anchor: Long? = null
    private var trim = 0

    fun forSchedule(t: Timeline, delayMs: Int): Long {
        if (!t.playing) {
            anchor = null
            return 0L
        }
        if (anchor != t.revision || trim != delayMs) {
            anchor = t.revision
            trim = delayMs
            serial++
        }
        return serial
    }
}

/** Open/close on IO. JNI access is serialized so a late poll can't touch a released stream. */
class AudioEngine(track: PreparedTrack) : Closeable {
    private external fun nativeOpen(fd: Int, bytes: Long, rate: Int, channels: Int): Long
    private external fun nativeSchedule(ptr: Long, revision: Long, startNs: Long, positionNs: Long, channel: Int)
    private external fun nativeStats(ptr: Long, out: LongArray)
    private external fun nativeClose(ptr: Long)

    private val values = LongArray(6)
    private val outputRevision = OutputRevision()
    private var ptr: Long = ParcelFileDescriptor.open(track.file, ParcelFileDescriptor.MODE_READ_ONLY).use {
        nativeOpen(it.fd, track.meta.bytes, track.meta.rate, track.meta.channels)
    }

    init {
        if (ptr == 0L) throw AudioProblem("Не получилось открыть динамик. Закройте другой плеер и повторите.")
    }

    @Synchronized fun schedule(t: Timeline, offsetNs: Long, delayMs: Int, output: Output) {
        val trim = delayMs.coerceIn(-MAX_TRIM_MS, MAX_TRIM_MS)
        if (ptr != 0L) nativeSchedule(ptr, outputRevision.forSchedule(t, trim),
            t.atNs - offsetNs + trim * MS, t.fromNs, output.ordinal)
    }

    @Synchronized fun stats(): AudioStats {
        if (ptr == 0L) return AudioStats(lost = true)
        nativeStats(ptr, values)
        return AudioStats(values[0], values[1], values[2], values[3], values[4], values[5] != 0L)
    }

    @Synchronized override fun close() {
        val handle = ptr
        ptr = 0
        if (handle != 0L) nativeClose(handle)
    }

    companion object {
        init { System.loadLibrary("audioengine") }
    }
}
