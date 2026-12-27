package ru.audiosynchronizer.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Parse RIFF chunks, including odd-size padding, LIST metadata and WAVE_FORMAT_EXTENSIBLE. */
object PcmFileReader {
    private fun RandomAccessFile.u32(): Long = Integer.reverseBytes(readInt()).toLong() and 0xffffffffL
    private fun RandomAccessFile.u16(): Int = java.lang.Short.reverseBytes(readShort()).toInt() and 65535
    private fun RandomAccessFile.tag() = String(ByteArray(4).also { readFully(it) }, Charsets.US_ASCII)
    private fun malformed(): Nothing = throw AudioProblem("Не удалось прочитать WAV. Проверьте файл.")

    fun tryRead(file: File, sink: PcmSink, progress: (Float) -> Unit): Boolean {
        RandomAccessFile(file, "r").use { input ->
            if (input.length() < 12 || input.tag() != "RIFF") return false
            val end = input.u32() + 8
            if (input.tag() != "WAVE") return false
            if (end > input.length()) malformed()
            var rate = 0
            var ch = 0
            var enc: Samples? = null
            var offset = -1L
            var length = 0L
            var chunks = 0
            while (input.filePointer + 8 <= end) {
                if (++chunks > 4096) malformed()
                val tag = input.tag()
                val size = input.u32()
                val pos = input.filePointer
                if (size > end - pos) malformed()
                when (tag) {
                    "fmt " -> {
                        if (size < 16) malformed()
                        var code = input.u16()
                        ch = input.u16()
                        rate = input.u32().toInt()
                        input.u32()
                        val align = input.u16()
                        val bits = input.u16()
                        if (code == 0xfffe && size >= 40) {
                            input.seek(pos + 24)
                            code = input.u16()
                        }
                        enc = when (code) {
                            1 -> when (bits) {
                                8 -> Samples.U8
                                16 -> Samples.S16
                                24 -> Samples.S24
                                32 -> Samples.S32
                                else -> return false
                            }
                            3 -> if (bits == 32) Samples.FLOAT else return false
                            else -> return false
                        }
                        if (ch !in 1..2 || align != ch * enc.width) malformed()
                    }
                    "data" -> if (offset == -1L) {
                        offset = pos
                        length = size
                    }
                }
                if (offset >= 0 && enc != null) break
                input.seek(pos + size + size % 2)
            }
            val encoding = enc ?: malformed()
            if (offset < 0 || length == 0L || length % (ch * encoding.width) != 0L) malformed()
            input.seek(offset)
            val raw = ByteArray(8192 * ch * encoding.width)
            var remaining = length
            while (remaining > 0) {
                val n = minOf(raw.size.toLong(), remaining).toInt()
                input.readFully(raw, 0, n)
                sink.push(ByteBuffer.wrap(raw, 0, n).order(ByteOrder.LITTLE_ENDIAN), rate, ch, encoding)
                remaining -= n
                progress(1f - remaining.toFloat() / length)
            }
            return true
        }
    }
}
