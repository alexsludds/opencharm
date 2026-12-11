package dev.opencharm.muse

/**
 * Chunked framing for BLE setup messages: 0xFE, chunk index, total chunks,
 * then a fragment. A packet that doesn't start with 0xFE is a whole message.
 * Port of musegadget/ble_framing.py.
 */
object BleFraming {
    const val CHUNK_MAGIC = 0xFE
    const val HEADER_BYTES = 3
    const val MAX_PACKET_BYTES = 160
    const val MAX_CHUNKS = 255
    const val MAX_MESSAGE_BYTES = 8192
    const val DEFAULT_ATT_MTU = 23

    fun encodeChunks(data: ByteArray, mtu: Int = DEFAULT_ATT_MTU): List<ByteArray> {
        val notifyMax = minOf(if (mtu > 3) mtu - 3 else 20, MAX_PACKET_BYTES)
        val usable = notifyMax - HEADER_BYTES
        val fragments = if (data.isEmpty()) listOf(ByteArray(0))
        else (data.indices step usable).map { data.copyOfRange(it, minOf(it + usable, data.size)) }
        require(fragments.size <= MAX_CHUNKS) { "message needs ${fragments.size} chunks (max $MAX_CHUNKS)" }
        return fragments.mapIndexed { i, frag ->
            byteArrayOf(CHUNK_MAGIC.toByte(), i.toByte(), fragments.size.toByte()) + frag
        }
    }
}

/** Reassembles chunked writes strictly in order, as the firmware does. */
class ChunkAssembler(private val maxBytes: Int = BleFraming.MAX_MESSAGE_BYTES) {
    private var buf = java.io.ByteArrayOutputStream()
    private var total = 0
    private var next = 0

    fun reset() {
        buf = java.io.ByteArrayOutputStream(); total = 0; next = 0
    }

    fun feed(packet: ByteArray): ByteArray? {
        if (packet.size < BleFraming.HEADER_BYTES || (packet[0].toInt() and 0xff) != BleFraming.CHUNK_MAGIC) return packet.copyOf()
        val index = packet[1].toInt() and 0xff
        val t = packet[2].toInt() and 0xff
        if (t == 0) { reset(); return null }
        if (index == 0 || t != total) { reset(); total = t }
        if (index != next || index >= total) { reset(); return null }
        val fragSize = packet.size - BleFraming.HEADER_BYTES
        if (buf.size() + fragSize > maxBytes) { reset(); return null }
        buf.write(packet, BleFraming.HEADER_BYTES, fragSize)
        next = index + 1
        if (next < total) return null
        val message = buf.toByteArray()
        reset()
        return message
    }
}
