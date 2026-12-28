package ru.audiosynchronizer.audio

import ru.audiosynchronizer.network.PreparedTrack
import ru.audiosynchronizer.network.RESERVE
import ru.audiosynchronizer.network.SpaceError
import ru.audiosynchronizer.protocol.*
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.*

class AudioProblem(message: String) : IOException(message)

enum class Samples(val width: Int) { U8(1), S16(2), S24(3), S32(4), FLOAT(4) }

/** Canonical PCM at the source rate. Conversion has no chunk-relative resampling phase. */
class PcmSink(private val directory: File, private val title: String) : Closeable {
    private val temp = File.createTempFile("out-", ".pcm", directory)
    private val out = temp.outputStream().buffered(CHUNK_BYTES)
    private val digest = MessageDigest.getInstance("SHA-256")
    private val buffer = ByteArray(CHUNK_BYTES)
    private var rate = 0
    private var channels = 0
    private var bytes = 0L
    private var nextCheck = 0L
    private var committed = false

    fun push(raw: ByteBuffer, hz: Int, ch: Int, encoding: Samples) {
        if (hz !in 8000..192000 || ch !in 1..2)
            throw AudioProblem("Выберите моно или стерео с частотой от 8 до 192 кГц.")
        if (rate != 0 && (hz != rate || ch != channels))
            throw AudioProblem("В файле меняется формат. Выберите другой трек.")
        if (raw.remaining() % (ch * encoding.width) != 0) throw AudioProblem("Повреждён аудиофайл.")
        rate = hz
        channels = ch
        raw.order(ByteOrder.LITTLE_ENDIAN)
        while (raw.hasRemaining()) {
            val n = minOf(raw.remaining() / encoding.width, buffer.size / 2)
            if (bytes + 2 * n > MAX_TRACK_BYTES)
                throw AudioProblem("Трек слишком длинный. Выберите запись до 384 МиБ после декодирования.")
            if (bytes >= nextCheck) {
                if (directory.usableSpace < RESERVE + CHUNK_BYTES) throw SpaceError()
                nextCheck = bytes + 1024 * 1024
            }
            if (encoding == Samples.S16) {
                raw.get(buffer, 0, n * 2)
            } else {
                for (i in 0 until n) {
                    val value = when (encoding) {
                        Samples.U8 -> ((raw.get().toInt() and 255) - 128) shl 8
                        Samples.S24 -> { raw.get(); raw.short.toInt() }
                        Samples.S32 -> raw.int shr 16
                        Samples.FLOAT -> {
                            val x = raw.float
                            if (x.isFinite()) (x.coerceIn(-1f, 1f) * 32767f).roundToInt() else 0
                        }
                        Samples.S16 -> error("handled above")
                    }
                    buffer[2*i] = value.toByte()
                    buffer[2*i+1] = (value shr 8).toByte()
                }
            }
            out.write(buffer, 0, 2 * n)
            digest.update(buffer, 0, 2 * n)
            bytes += 2 * n
        }
    }

    fun finish(): PreparedTrack {
        out.close()
        if (bytes == 0L || temp.length() != bytes) throw AudioProblem("В файле нет звука.")
        val track = Track(displayTitle(title), rate, channels, bytes, digest.digest().hex())
        committed = true
        return PreparedTrack(track, temp)
    }

    override fun close() {
        runCatching { out.close() }
        if (!committed) temp.delete()
    }
}

/** Short, quiet timing impulses, one per second. No media file or microphone required. */
object CheckSignal {
    const val TITLE = "Проверка ритма"
    const val RATE = 48000
    const val SECONDS = 30

    // Both players recognise the built-in signal by its reserved, sanitised title.
    fun fileTitle(raw: String): String = displayTitle(raw).let {
        if (it == TITLE) "$TITLE (файл)" else it
    }

    fun write(sink: PcmSink, check: () -> Unit = {}) {
        val second = ByteBuffer.allocate(RATE * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until RATE / 10) {
            val t = frame.toDouble() / RATE
            val env = min(1.0, t * 850) * exp(-t * 58)
            val impulse = (env * (sin(2 * PI * t * 880) + 0.35 * sin(2 * PI * t * 1760)) * 7700).roundToInt().toShort()
            second.putShort(impulse).putShort(impulse)
        }
        repeat(SECONDS) {
            check()
            second.rewind()
            sink.push(second, RATE, 2, Samples.S16)
        }
    }
}
