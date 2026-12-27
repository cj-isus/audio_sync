package ru.audiosynchronizer.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.audiosynchronizer.protocol.*
import java.io.*
import java.security.MessageDigest

data class PreparedTrack(val meta: Track, val file: File) : Closeable {
    val available get() = file.isFile && file.length() == meta.bytes && file.canRead()
    override fun close() { file.delete() }
}

class SourceUnavailable(cause: IOException? = null) : IOException(cause)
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

    // The digest and the open file always move together. No partial data is
    // recovered by filename after leaving a room or restarting the process.
    @Synchronized private fun resumable(): Boolean {
        val out = output ?: return false
        if (!track.canResumeAt(received)) return false
        return try {
            out.flush()
            temp.isFile && temp.length() == received && temp.canRead() && temp.canWrite()
        } catch (_: IOException) {
            false
        }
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
        /** Takes ownership of partial. An old peer, changed offer or evicted file restarts at zero. */
        fun open(directory: File, track: Track, partial: FileTransfer?, supportsResume: Boolean): FileTransfer {
            if (supportsResume && partial != null && partial.track == track && partial.resumable()) {
                if (directory.usableSpace >= track.bytes - partial.received + RESERVE) return partial
                partial.close()
                throw SpaceError()
            }
            partial?.close()
            return FileTransfer(directory, track)
        }

        // Only local reads belong here. A failed enqueue is a transport error.
        private inline fun <T> readSource(read: () -> T): T = try {
            read()
        } catch (e: IOException) {
            throw SourceUnavailable(e)
        }

        suspend fun send(track: PreparedTrack, send: suspend (Message) -> Unit, progress: (Long) -> Unit) =
            send(track, 0L, send, progress)

        suspend fun send(track: PreparedTrack, offset: Long, send: suspend (Message) -> Unit, progress: (Long) -> Unit) {
            currentCoroutineContext().ensureActive()
            val size = track.meta.bytes
            checkWire(offset == 0L || track.meta.canResumeAt(offset))
            if (!track.available) throw SourceUnavailable()
            readSource { RandomAccessFile(track.file, "r") }.use { input ->
                if (offset > 0) readSource { input.seek(offset) }
                var sent = offset
                while (sent < size) {
                    currentCoroutineContext().ensureActive()
                    val data = ByteArray(minOf(CHUNK_BYTES.toLong(), size - sent).toInt())
                    readSource { input.readFully(data) }
                    currentCoroutineContext().ensureActive()
                    send(Message.Data(data))
                    sent += data.size
                    progress(sent)
                }
                currentCoroutineContext().ensureActive()
                send(Message.End)
            }
        }
    }
}
