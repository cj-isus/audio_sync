package ru.audiosynchronizer.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import ru.audiosynchronizer.protocol.Message.*

/** One reader and one writer per TLS stream. Control records have a fixed layout.
 * Variable length fields are bounded before allocation, including under fragmentation.
 */
object MessageCodec {
    const val MAGIC = 0x41535933 // ASY3

    private fun DataOutputStream.label(value: String) {
        val raw = value.toByteArray(Charsets.UTF_8)
        checkWire(raw.size in 1..512)
        writeShort(raw.size)
        write(raw)
    }

    private fun DataInputStream.label(): String {
        val length = readUnsignedShort()
        checkWire(length in 1..512)
        return String(ByteArray(length).also { readFully(it) }, Charsets.UTF_8)
    }

    fun write(out: DataOutputStream, msg: Message) = with(out) {
        when (msg) {
            is Hello -> { writeByte(1); label(msg.name) }
            Confirm -> writeByte(2)
            Leave -> writeByte(3)
            Heartbeat -> writeByte(4)
            is Ping -> { writeByte(5); writeLong(msg.t1) }
            is Pong -> { writeByte(6); writeLong(msg.t1); writeLong(msg.t2); writeLong(msg.t3) }
            is Quality -> { writeByte(7); writeLong(msg.rttNs); writeInt(msg.samples); writeLong(msg.jitterNs) }
            is Offer -> {
                writeByte(8)
                with(msg.track) { label(title); writeInt(rate); writeByte(channels); writeLong(bytes); label(hash) }
            }
            Accept -> writeByte(9)
            is Data -> {
                checkWire(msg.bytes.size in 1..CHUNK_BYTES)
                writeByte(10); writeInt(msg.bytes.size); write(msg.bytes)
            }
            End -> writeByte(11)
            is Ready -> { writeByte(12); label(msg.hash) }
            Clear -> writeByte(13)
            is Prime -> { writeByte(14); writeLong(msg.revision) }
            is Primed -> { writeByte(15); writeLong(msg.revision) }
            is Anchor -> {
                writeByte(16)
                with(msg.timeline) { writeLong(revision); writeLong(atNs); writeLong(fromNs); writeBoolean(playing) }
            }
            is Ack -> { writeByte(17); writeLong(msg.revision) }
            Pause -> writeByte(18)
            is Problem -> { writeByte(19); writeByte(msg.reason.ordinal) }
            is Resume -> { writeByte(20); writeLong(msg.offset) }
        }
        flush()
    }

    fun read(input: DataInputStream): Message = with(input) {
        when (readUnsignedByte()) {
            1 -> Hello(displayTitle(label()).take(48))
            2 -> Confirm
            3 -> Leave
            4 -> Heartbeat
            5 -> Ping(readLong())
            6 -> Pong(readLong(), readLong(), readLong())
            7 -> Quality(readLong(), readInt(), readLong()).also {
                checkWire(it.rttNs in 0..SECOND && it.samples in 0..100 && it.jitterNs in 0..SECOND)
            }
            8 -> Offer(Track(label(), readInt(), readUnsignedByte(), readLong(), label()))
            9 -> Accept
            10 -> {
                val n = readInt()
                checkWire(n in 1..CHUNK_BYTES)
                Data(ByteArray(n).also { readFully(it) })
            }
            11 -> End
            12 -> Ready(label())
            13 -> Clear
            14 -> Prime(readLong())
            15 -> Primed(readLong())
            16 -> Anchor(Timeline(readLong(), readLong(), readLong(), readBoolean()))
            17 -> Ack(readLong())
            18 -> Pause
            19 -> Problem(Fault.entries.getOrNull(readUnsignedByte()) ?: throw ProtocolError())
            20 -> Resume(readLong())
            else -> throw ProtocolError()
        }
    }
}
