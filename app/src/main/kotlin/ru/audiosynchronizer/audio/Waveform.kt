package ru.audiosynchronizer.audio

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.audiosynchronizer.network.PreparedTrack
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.sqrt

/** Bounded preview: sample a short window per column instead of rereading the entire track. */
suspend fun PreparedTrack.waveform(columns: Int = 80): List<Float> {
    val levels = FloatArray(columns)
    val width = minOf(8192L, (meta.bytes / columns).coerceAtLeast(2L)).toInt() and -2
    val bytes = ByteArray(width)
    RandomAccessFile(file, "r").use { input ->
        for (i in levels.indices) {
            currentCoroutineContext().ensureActive()
            input.seek((meta.bytes * i / columns).coerceAtMost(meta.bytes - width) and -2L)
            input.readFully(bytes)
            var peak = 0
            for (j in bytes.indices step 2) {
                val value = (bytes[j].toInt() and 255) or (bytes[j+1].toInt() shl 8)
                peak = maxOf(peak, abs(value))
            }
            levels[i] = sqrt(peak / 32768f)
        }
    }
    return levels.toList()
}
