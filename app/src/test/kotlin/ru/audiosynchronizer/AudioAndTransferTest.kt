package ru.audiosynchronizer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.audiosynchronizer.audio.*
import ru.audiosynchronizer.network.FileTransfer
import ru.audiosynchronizer.protocol.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioAndTransferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun documentProviderCannotImpersonateTheBuiltInSignalByName() {
        assertEquals("Проверка ритма (файл)", CheckSignal.fileTitle(CheckSignal.TITLE))
        assertEquals("Проверка ритма (файл)", CheckSignal.fileTitle(" Проверка \u202eритма  "))
        assertEquals("Проверка ритма.flac", CheckSignal.fileTitle("Проверка ритма.flac"))
        assertEquals("Аудиофайл", CheckSignal.fileTitle("\u0000"))
    }

    private fun little(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun wav(rate: Int = 44100, channels: Int = 1, raw: ByteArray, bits: Int = 16): ByteArray {
        val n = 54 + raw.size
        return little(n).apply {
            put("RIFF".toByteArray()); putInt(n-8);put("WAVE".toByteArray())
            put("JUNK".toByteArray());putInt(1);put(7);put(0)
            put("fmt ".toByteArray());putInt(16);putShort(1);putShort(channels.toShort())
            putInt(rate);putInt(rate*channels*bits/8);putShort((channels*bits/8).toShort());putShort(bits.toShort())
            put("data".toByteArray());putInt(raw.size);put(raw)
        }.array()
    }

    @Test fun oddChunkAndPartialTailKept() {
        val data = ByteArray(2*44100) { (it*7).toByte() }
        val input = folder.newFile().also { it.writeBytes(wav(raw=data)) }
        PcmSink(folder.root,"Голос").use { sink ->
            assertTrue(PcmFileReader.tryRead(input,sink) {})
            sink.finish().use { audio ->
                assertEquals(SECOND,audio.meta.durationNs)
                assertEquals(44100,audio.meta.rate)
                assertEquals(1,audio.meta.channels)
                assertArrayEquals(data,audio.file.readBytes())
            }
        }
    }

    @Test fun stereo24RetainsPolarity() {
        val raw = byteArrayOf(0,0,-128,-1,-1,127,1,2,3,4,5,6)
        val input = folder.newFile().also { it.writeBytes(wav(48000,2,raw,24)) }
        PcmSink(folder.root,"Стерео").use { sink ->
            assertTrue(PcmFileReader.tryRead(input,sink) {})
            sink.finish().use { track ->
                assertEquals(2,track.meta.channels)
                assertArrayEquals(byteArrayOf(0,-128,-1,127,2,3,5,6),track.file.readBytes())
            }
        }
    }

    @Test fun invalidRiffIsDeterministicallyRejected() {
        val raw = wav(raw=ByteArray(20))
        for (n in 12 until raw.size) {
            val file = folder.newFile().apply { writeBytes(raw.copyOf(n)) }
            PcmSink(folder.root,"label").use { sink ->
                assertThrows(AudioProblem::class.java) { PcmFileReader.tryRead(file,sink) {} }
            }
        }
    }

    @Test fun pcmFloatIsClippedAndNonFiniteSamplesBecomeSilence() {
        val input = little(20).putFloat(4f).putFloat(-2f).putFloat(Float.NaN).putFloat(Float.POSITIVE_INFINITY).putFloat(.5f)
        input.flip()
        PcmSink(folder.root,"test").use { sink ->
            sink.push(input,44100,1,Samples.FLOAT)
            sink.finish().use { track ->
                val data = ByteBuffer.wrap(track.file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                assertEquals(listOf(32767,-32767,0,0,16384),List(5) { data.get().toInt() })
            }
        }
    }

    @Test fun noSilentFormatChangeMidSong() {
        PcmSink(folder.root,"x").use {
            it.push(little(8),44100,2,Samples.S16)
            assertThrows(AudioProblem::class.java) { it.push(little(8),48000,2,Samples.S16) }
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun checkSignalTransferWithPartialLastBlockAndCleanup() = runBlocking {
        val source = PcmSink(folder.root,CheckSignal.TITLE).use { CheckSignal.write(it); it.finish() }
        source.use { track ->
            assertEquals(30*SECOND,track.meta.durationNs)
            assertEquals(48000,track.meta.rate)
            assertEquals(5_760_000L,track.meta.bytes)
            assertTrue(track.waveform().any { it > .15f })
            var progress = 0L
            var end = false
            FileTransfer(folder.root,track.meta).use { receiver ->
                FileTransfer.send(track, { packet ->
                    when (packet) {
                        is Message.Data -> receiver.put(packet.bytes)
                        Message.End -> end = true
                        else -> fail("unexpected record")
                    }
                }, { assertTrue(it > progress); progress=it })
                assertTrue(end)
                assertEquals(track.meta.bytes,progress)
                receiver.finish().use { copy ->
                    assertNotEquals(track.file,copy.file)
                    assertArrayEquals(track.file.readBytes(),copy.file.readBytes())
                }
            }
        }
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun titleCannotSelectAnOutputPath() {
        val data = byteArrayOf(1,2,3,4)
        val track = Track("../../x",48000,1,data.size.toLong(),data.sha256())
        FileTransfer(folder.root,track).use { f ->
            f.put(data)
            f.finish().use {
                assertEquals(folder.root.canonicalFile,requireNotNull(it.file.parentFile).canonicalFile)
                assertNotEquals("x",it.file.name)
            }
        }
    }

    @Test fun interruptedAndCorruptedTransfersDoNotLeaveFiles() {
        val data = byteArrayOf(1,2,3,4)
        val track = Track("X",48000,1,4,data.sha256())
        for (raw in listOf(data.copyOf(2),data.copyOf(5),data.reversedArray())) {
            FileTransfer(folder.root,track).use {
                assertThrows(ProtocolError::class.java) { it.put(raw); it.finish() }
            }
            assertTrue(folder.root.listFiles()!!.isEmpty())
        }
    }
}
