package ru.audiosynchronizer.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer

/** Decode once on the host. Buffers can be larger than an audio callback, and EOS may carry data. */
object MediaCodecDecoder {
    fun decode(file: File, sink: PcmSink, progress: (Float) -> Unit) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw AudioProblem("В этом файле нет звуковой дорожки.")
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0
            fun report(timeUs: Long) = progress(if (duration > 0) (timeUs.toFloat() / duration).coerceIn(0f, 1f) else 0f)
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val b = ByteBuffer.allocateDirect(1024 * 1024)
                while (true) {
                    b.clear()
                    val n = extractor.readSampleData(b, 0)
                    if (n < 0) break
                    b.position(0).limit(n)
                    write(sink, b, format)
                    report(extractor.sampleTime)
                    if (!extractor.advance()) break
                }
                return
            }
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var inputEnded = false
                var output = format
                var lastProgress = SystemClock.elapsedRealtime()
                val info = MediaCodec.BufferInfo()
                var pts = 0L
                while (true) {
                    report(pts)
                    if (SystemClock.elapsedRealtime() - lastProgress > 10_000)
                        throw AudioProblem("Декодер не отвечает. Попробуйте другой файл.")
                    if (!inputEnded) {
                        val inputIndex = codec.dequeueInputBuffer(1500)
                        if (inputIndex >= 0) {
                            val b = requireNotNull(codec.getInputBuffer(inputIndex))
                            b.clear()
                            val n = extractor.readSampleData(b, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0)
                                    throw AudioProblem("Выберите аудиофайл без защиты от копирования.")
                                codec.queueInputBuffer(inputIndex, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                            lastProgress = SystemClock.elapsedRealtime()
                        }
                    }
                    val n = codec.dequeueOutputBuffer(info, if (inputEnded) 10_000L else 1500L)
                    if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) output = codec.outputFormat
                    if (n >= 0) {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val b = requireNotNull(codec.getOutputBuffer(n))
                                b.limit(info.offset + info.size).position(info.offset)
                                write(sink, b, output)
                                pts = maxOf(pts, info.presentationTimeUs)
                                lastProgress = SystemClock.elapsedRealtime()
                            }
                        } finally {
                            codec.releaseOutputBuffer(n, false)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun write(sink: PcmSink, b: ByteBuffer, format: MediaFormat) {
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                       else AudioFormat.ENCODING_PCM_16BIT
        val samples = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> Samples.S16
            AudioFormat.ENCODING_PCM_FLOAT -> Samples.FLOAT
            AudioFormat.ENCODING_PCM_8BIT -> Samples.U8
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> Samples.S24
            AudioFormat.ENCODING_PCM_32BIT -> Samples.S32
            else -> throw AudioProblem("Это устройство не поддерживает формат аудио.")
        }
        sink.push(b, format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), samples)
    }
}
