package dev.opencharm.muse.noise

import java.security.SecureRandom

/** Chunking of service requests into NoiseTransportFrames. Port of noise/framing.py. */
class NoiseTransportFrame(val chunkId: Long = 0, val chunkIndex: Int = 0, val totalChunks: Int = 1, val payload: ByteArray = ByteArray(0))

object NoiseFraming {
    const val MAX_CHUNK_PAYLOAD = 65489
    const val MAX_PENDING_ASSEMBLIES = 16
    const val MAX_TOTAL_CHUNKS = 256
    const val MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024
    const val ASSEMBLY_TTL_MS = 60_000L
    private val random = SecureRandom()

    fun encodeFrame(f: NoiseTransportFrame) = proto { o ->
        if (f.chunkId != 0L) Proto.varintField(o, 1, f.chunkId)
        if (f.chunkIndex != 0) Proto.varintField(o, 2, f.chunkIndex.toLong() and 0xFFFFFFFFL)
        if (f.totalChunks != 0) Proto.varintField(o, 3, f.totalChunks.toLong() and 0xFFFFFFFFL)
        if (f.payload.isNotEmpty()) Proto.bytesField(o, 4, f.payload)
    }

    fun decodeFrame(data: ByteArray): NoiseTransportFrame {
        var id = 0L; var index = 0; var total = 1; var payload = ByteArray(0)
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.VARINT, "NoiseTransportFrame.chunk_id"); id = r.varint() }
                2 -> { r.expect(w, Proto.VARINT, "NoiseTransportFrame.chunk_index"); index = Proto.decodeUint32(r.varint()) }
                3 -> { r.expect(w, Proto.VARINT, "NoiseTransportFrame.total_chunks"); total = Proto.decodeUint32(r.varint()) }
                4 -> { r.expect(w, Proto.DELIMITED, "NoiseTransportFrame.payload"); payload = r.delimited() }
                else -> r.skip(w)
            }
        }
        return NoiseTransportFrame(id, index, total, payload)
    }

    fun encodeFrames(data: ByteArray, chunkId: Long? = null): List<ByteArray> {
        val id = chunkId ?: random.nextLong()
        val total = maxOf(1, (data.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD)
        require(total <= MAX_TOTAL_CHUNKS) { "payload too large for noise framing (${data.size} bytes)" }
        if (data.isEmpty()) return listOf(encodeFrame(NoiseTransportFrame(id, 0, 1, ByteArray(0))))
        return (0 until total).map { i ->
            val start = i * MAX_CHUNK_PAYLOAD
            encodeFrame(NoiseTransportFrame(id, i, total, data.copyOfRange(start, minOf(start + MAX_CHUNK_PAYLOAD, data.size))))
        }
    }
}

/** Reassembles frames; poisons itself after any failure, like the reference. */
class NoiseFrameDecoder(private val clock: () -> Long = { System.currentTimeMillis() }) {
    private class Assembly(val total: Int, val createdAt: Long) {
        val chunks = HashMap<Int, ByteArray>(); var bytes = 0
    }
    private val pending = LinkedHashMap<Long, Assembly>()
    private var poisoned = false

    fun decode(frameBytes: ByteArray): ByteArray? {
        check(!poisoned) { "NoiseFrameDecoder: poisoned after prior failure" }
        try {
            val f = NoiseFraming.decodeFrame(frameBytes)
            require(f.totalChunks in 1..NoiseFraming.MAX_TOTAL_CHUNKS) { "invalid totalChunks: ${f.totalChunks}" }
            require(f.chunkIndex >= 0 && f.chunkIndex < f.totalChunks) { "chunkIndex out of range" }
            require(f.payload.size <= NoiseFraming.MAX_CHUNK_PAYLOAD) { "payload too large for noise frame" }
            val now = clock()
            pending.entries.removeAll { now - it.value.createdAt > NoiseFraming.ASSEMBLY_TTL_MS }
            val a = pending[f.chunkId] ?: run {
                require(pending.size < NoiseFraming.MAX_PENDING_ASSEMBLIES) { "too many pending noise frame assemblies" }
                Assembly(f.totalChunks, now).also { pending[f.chunkId] = it }
            }
            if (a.total != f.totalChunks) { pending.remove(f.chunkId); throw IllegalArgumentException("inconsistent totalChunks") }
            if (a.chunks.containsKey(f.chunkIndex)) { pending.remove(f.chunkId); throw IllegalArgumentException("duplicate chunkIndex") }
            a.bytes += f.payload.size
            if (a.bytes > NoiseFraming.MAX_ASSEMBLY_BYTES) { pending.remove(f.chunkId); throw IllegalArgumentException("assembly exceeded byte budget") }
            a.chunks[f.chunkIndex] = f.payload
            if (a.chunks.size < a.total) return null
            pending.remove(f.chunkId)
            if (a.total == 1) return a.chunks[0]
            val out = java.io.ByteArrayOutputStream(a.bytes)
            for (i in 0 until a.total) out.write(a.chunks[i]!!)
            return out.toByteArray()
        } catch (e: Exception) {
            poisoned = true
            throw e
        }
    }
}
