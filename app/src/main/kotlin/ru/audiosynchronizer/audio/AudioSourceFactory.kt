package ru.audiosynchronizer.audio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.audiosynchronizer.network.PreparedTrack
import ru.audiosynchronizer.network.RESERVE
import ru.audiosynchronizer.network.SpaceError
import ru.audiosynchronizer.protocol.CHUNK_BYTES
import ru.audiosynchronizer.protocol.MAX_TRACK_BYTES
import java.io.File

object AudioSourceFactory {
    /** Runs on IO. An OpenDocument grant covers only the document selected by the user. */
    suspend fun prepare(context: Context, dir: File, uri: Uri?, progress: (Float) -> Unit): PreparedTrack {
        val task = currentCoroutineContext()
        if (uri == null) {
            return PcmSink(dir, CheckSignal.TITLE).use { sink ->
                CheckSignal.write(sink) { task.ensureActive() }
                sink.finish()
            }
        }
        if (uri.scheme != "content") throw AudioProblem("Откройте файл через системное окно Android.")
        val resolver = context.contentResolver
        var title = "Аудиофайл"
        var size = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) {
                    val nameCol = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = it.getColumnIndex(OpenableColumns.SIZE)
                    if (nameCol >= 0) title = it.getString(nameCol) ?: title
                    if (sizeCol >= 0 && !it.isNull(sizeCol)) size = it.getLong(sizeCol)
                }
            }
        }
        if (size > MAX_TRACK_BYTES) throw AudioProblem("Выберите файл размером до 384 МиБ.")
        if (size > 0 && dir.usableSpace < size + RESERVE) throw SpaceError()
        val tmp = File.createTempFile("source-", ".audio", dir)
        try {
            val stream = resolver.openInputStream(uri) ?: throw AudioProblem("Нет доступа к файлу. Выберите его заново.")
            stream.use { input ->
                tmp.outputStream().use { out ->
                    var count = 0L
                    val bytes = ByteArray(CHUNK_BYTES)
                    while (true) {
                        task.ensureActive()
                        val n = input.read(bytes)
                        if (n < 0) break
                        if (n == 0) throw AudioProblem("Чтение файла прервалось.")
                        count += n
                        if (count > MAX_TRACK_BYTES) throw AudioProblem("Выберите файл размером до 384 МиБ.")
                        if (count % (1024 * 1024) < bytes.size && dir.usableSpace < RESERVE) throw SpaceError()
                        out.write(bytes, 0, n)
                        if (size > 0) progress(0.15f * (count.toFloat() / size).coerceAtMost(1f))
                    }
                    if (count == 0L) throw AudioProblem("Файл пуст.")
                    if (size > 0 && count != size) throw AudioProblem("Файл прочитан не полностью. Выберите его ещё раз.")
                }
            }
            return PcmSink(dir, CheckSignal.fileTitle(title)).use { sink ->
                val report: (Float) -> Unit = {
                    task.ensureActive()
                    progress(0.15f + 0.85f * it)
                }
                if (!PcmFileReader.tryRead(tmp, sink, report)) MediaCodecDecoder.decode(tmp, sink, report)
                task.ensureActive()
                sink.finish()
            }
        } finally {
            tmp.delete()
        }
    }
}
