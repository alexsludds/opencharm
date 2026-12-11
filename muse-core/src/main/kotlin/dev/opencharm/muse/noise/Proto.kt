package dev.opencharm.muse.noise

import java.io.ByteArrayOutputStream

class ProtoException(msg: String) : IllegalArgumentException(msg)

/** Minimal protobuf wire encoding for the Muse Noise envelopes. Port of noise/_proto.py. */
internal object Proto {
    const val VARINT = 0
    const val FIXED64 = 1
    const val DELIMITED = 2
    const val FIXED32 = 5

    private fun validField(n: Int) = n != 0 && n <= (1 shl 29) - 1 && n !in 19000..19999

    /** Encodes [value] as an unsigned 64-bit varint (negative longs are their two's complement). */
    fun varint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v != 0L) out.write(b or 0x80) else { out.write(b); return }
        }
    }

    fun key(out: ByteArrayOutputStream, field: Int, wire: Int) {
        if (!validField(field)) throw ProtoException("invalid field number")
        varint(out, (field.toLong() shl 3) or wire.toLong())
    }

    fun varintField(out: ByteArrayOutputStream, field: Int, value: Long) { key(out, field, VARINT); varint(out, value) }
    /** int32 fields sign-extend to 64 bits on the wire. */
    fun int32Field(out: ByteArrayOutputStream, field: Int, value: Int) = varintField(out, field, value.toLong())
    fun boolField(out: ByteArrayOutputStream, field: Int, value: Boolean) = varintField(out, field, if (value) 1 else 0)
    fun bytesField(out: ByteArrayOutputStream, field: Int, value: ByteArray) {
        key(out, field, DELIMITED); varint(out, value.size.toLong()); out.write(value)
    }
    fun stringField(out: ByteArrayOutputStream, field: Int, value: String) = bytesField(out, field, value.toByteArray(Charsets.UTF_8))

    class Reader(private val data: ByteArray) {
        var offset = 0
        val more get() = offset < data.size

        fun varint(): Long {
            var value = 0L
            var shift = 0
            for (i in 0 until 10) {
                if (offset >= data.size) throw ProtoException("truncated varint")
                val b = data[offset++].toInt() and 0xff
                if (i == 9 && (b and 0xFE) != 0) throw ProtoException("malformed varint")
                value = value or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return value
                shift += 7
            }
            throw ProtoException("malformed varint")
        }

        /** Returns (field, wireType). */
        fun key(): Pair<Int, Int> {
            val k = varint()
            val field = k ushr 3
            val wire = (k and 7).toInt()
            if (field > Int.MAX_VALUE || !validField(field.toInt())) throw ProtoException("invalid field number")
            if (wire !in setOf(VARINT, FIXED64, DELIMITED, FIXED32)) throw ProtoException("invalid wire type")
            return field.toInt() to wire
        }

        fun delimited(): ByteArray {
            val len = varint()
            if (len < 0 || offset + len > data.size) throw ProtoException("truncated delimited field")
            val out = data.copyOfRange(offset, offset + len.toInt())
            offset += len.toInt()
            return out
        }

        fun string(): String = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(delimited())).toString()
        } catch (e: java.nio.charset.CharacterCodingException) { throw ProtoException("invalid utf-8 string") }

        fun skip(wire: Int) {
            when (wire) {
                VARINT -> varint()
                FIXED64 -> { if (offset + 8 > data.size) throw ProtoException("truncated fixed64 field"); offset += 8 }
                DELIMITED -> delimited()
                FIXED32 -> { if (offset + 4 > data.size) throw ProtoException("truncated fixed32 field"); offset += 4 }
                else -> throw ProtoException("invalid wire type")
            }
        }

        fun expect(wire: Int, actual: Int, what: String) { if (wire != actual) throw ProtoException("$what wrong wire type") }
    }

    fun decodeInt32(raw: Long): Int {
        if (raw < Int.MIN_VALUE || raw > Int.MAX_VALUE) throw ProtoException("int32 value out of range")
        return raw.toInt()
    }

    fun decodeUint32(raw: Long): Int {
        if (raw < 0 || raw > 0xFFFFFFFFL) throw ProtoException("uint32 value out of range")
        return raw.toInt()
    }
}

internal inline fun proto(block: (ByteArrayOutputStream) -> Unit): ByteArray = ByteArrayOutputStream().also(block).toByteArray()
