package ru.audiosynchronizer.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.audiosynchronizer.protocol.*
import java.io.*
import java.security.MessageDigest

data class PreparedTrack(val meta: Track, val file: File) : Closeable {
    override fun close() { file.delete() }
}

class SpaceError : IOException("Недостаточно места для временного аудио. Освободите место и повторите.")
const val RESERVE = 32L * 1024 * 1024

/** Never use the label received over the wire as a path. Ownership transfers only on finish(). */
class FileTransfer(private val directory: File, val track: Track) : Closeable {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val temp: File
    private var output: OutputStream?
    var received = 0L
        private set
    private var verified = false

    init {
        if (directory.usableSpace < track.bytes + RESERVE) throw SpaceError()
        temp = File.createTempFile("in-", ".pcm", directory)
        try {
            output = temp.outputStream().buffered(CHUNK_BYTES)
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    @Synchronized fun put(chunk: ByteArray) {
        checkWire(chunk.size in 1..CHUNK_BYTES && chunk.size <= track.bytes - received)
        val out = output ?: throw ProtocolError()
        out.write(chunk)
        digest.update(chunk)
        received += chunk.size
    }

    @Synchronized fun finish(): PreparedTrack {
        val out = output ?: throw ProtocolError()
        out.close()
        output = null
        checkWire(received == track.bytes && temp.length() == track.bytes && digest.digest().hex() == track.hash,
            "Звук пришёл не полностью. Повторите отправку.")
        verified = true
        return PreparedTrack(track, temp)
    }

    @Synchronized override fun close() {
        runCatching { output?.close() }
        output = null
        if (!verified) temp.delete()
    }

    companion object {
        suspend fun send(track: PreparedTrack, send: suspend (Message) -> Unit, progress: (Long) -> Unit) {
            val size = track.meta.bytes
            checkWire(track.file.length() == size)
            DataInputStream(track.file.inputStream()).use { input ->
                var sent = 0L
                while (sent < size) {
                    currentCoroutineContext().ensureActive()
                    val data = ByteArray(minOf(CHUNK_BYTES.toLong(), size - sent).toInt())
                    input.readFully(data)
                    send(Message.Data(data))
                    sent += data.size
                    progress(sent)
                }
                send(Message.End)
            }
        }
    }
}
