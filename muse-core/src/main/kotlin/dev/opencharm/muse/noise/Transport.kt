package dev.opencharm.muse.noise

/** Encrypts service frames into WebSocket messages and back. Port of noise/transport.py. */
class NoiseTransport(
    private val send: CipherState,
    private val recv: CipherState,
    private val chunkIds: () -> Long = { rng.nextLong() },
) {
    class Encrypted(val streamId: Long, val frames: List<ByteArray>)

    private val decoder = NoiseFrameDecoder()
    private var nextStreamId = 1L
    private var dead = false

    @Synchronized
    fun encryptHttpRequest(method: String, path: String, body: ByteArray = ByteArray(0), service: ServiceType = ServiceType.DAEMON, headers: List<Header> = emptyList()) =
        appRequest(method, path, body, service, headers, endBody = true)

    @Synchronized
    fun startStreamRequest(method: String, path: String, service: ServiceType = ServiceType.DAEMON, headers: List<Header> = emptyList()) =
        appRequest(method, path, ByteArray(0), service, headers, endBody = false)

    private fun appRequest(method: String, path: String, body: ByteArray, service: ServiceType, headers: List<Header>, endBody: Boolean): Encrypted = alive {
        val id = nextStreamId++
        Encrypted(id, encrypt(service, ServiceFrame(id, FrameValue.Request(ApplicationRequest(method, path, headers, body, endBody)))))
    }

    @Synchronized
    fun encryptBodyChunk(streamId: Long, data: ByteArray, service: ServiceType = ServiceType.DAEMON, endBody: Boolean = false) = alive {
        encrypt(service, ServiceFrame(streamId, FrameValue.Chunk(BodyChunk(data, endBody))))
    }

    @Synchronized
    fun encryptReset(streamId: Long, service: ServiceType = ServiceType.DAEMON, reason: String = "", code: ResetCode = ResetCode.CANCELLED) = alive {
        encrypt(service, ServiceFrame(streamId, FrameValue.ResetFrame(Reset(code, reason))))
    }

    /** Returns a whole service frame, or null while chunks are still arriving. */
    @Synchronized
    fun decryptFrame(ciphertext: ByteArray): ServiceFrame? = alive {
        val plain = recv.decryptWithAd(ByteArray(0), ciphertext)
        val whole = decoder.decode(plain) ?: return@alive null
        val payload = Envelope.decodeServiceResponse(whole)
        if (payload.isEmpty()) throw NoiseProtocolException("empty ServiceResponse payload")
        val frame = Envelope.decodeFrame(payload)
        when (frame.value) {
            is FrameValue.Request -> throw NoiseProtocolException("NoiseTransport: unexpected request frame from server")
            null -> null
            else -> frame
        }
    }

    private fun encrypt(service: ServiceType, frame: ServiceFrame): List<ByteArray> {
        val req = Envelope.encodeServiceRequest(service, Envelope.encodeFrame(frame))
        return NoiseFraming.encodeFrames(req, chunkIds()).map { send.encryptWithAd(ByteArray(0), it) }
    }

    private companion object { val rng = java.security.SecureRandom() }

    private inline fun <T> alive(block: () -> T): T {
        if (dead) throw NoiseProtocolException("NoiseTransport: dead after prior failure")
        try { return block() } catch (t: Throwable) { dead = true; throw t }
    }
}
