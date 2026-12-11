package dev.opencharm.muse.noise

/** Service envelopes carried inside Noise transport frames. Port of noise/envelope.py. */
enum class ServiceType(val wire: Int) {
    DAEMON(0), SENTINEL(1), VAULT(2), AUTHD(3), GADGET(6);
    companion object { fun of(v: Long) = values().firstOrNull { it.wire.toLong() == v } ?: throw ProtoException("unknown service type") }
}

enum class ResetCode(val wire: Int) {
    CODE_UNSPECIFIED(0), CANCELLED(1), TIMEOUT(2), PROTOCOL_ERROR(3), REFUSED_STREAM(4), INTERNAL_ERROR(5), SERVICE_UNAVAILABLE(6);
    companion object { fun of(v: Int) = values().firstOrNull { it.wire == v } ?: throw ProtoException("unknown reset code") }
}

data class Header(val key: String = "", val value: String = "")

class ApplicationRequest(
    val verb: String = "", val path: String = "", val headers: List<Header> = emptyList(),
    val body: ByteArray = ByteArray(0), val endBody: Boolean = false,
)

class ApplicationResponse(
    val status: Int = 0, val headers: List<Header> = emptyList(),
    val body: ByteArray = ByteArray(0), val endBody: Boolean = false,
)

class BodyChunk(val data: ByteArray = ByteArray(0), val endBody: Boolean = false)

data class Reset(val code: ResetCode = ResetCode.CODE_UNSPECIFIED, val reason: String = "")

sealed class FrameValue {
    class Request(val value: ApplicationRequest) : FrameValue()
    class Response(val value: ApplicationResponse) : FrameValue()
    class Chunk(val value: BodyChunk) : FrameValue()
    class ResetFrame(val value: Reset) : FrameValue()
}

class ServiceFrame(val streamId: Long = 0, val value: FrameValue? = null)

object Envelope {
    fun encodeHeader(h: Header) = proto { o ->
        if (h.key.isNotEmpty()) Proto.stringField(o, 1, h.key)
        if (h.value.isNotEmpty()) Proto.stringField(o, 2, h.value)
    }

    fun decodeHeader(data: ByteArray): Header {
        var key = ""; var value = ""
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.DELIMITED, "Header.key"); key = r.string() }
                2 -> { r.expect(w, Proto.DELIMITED, "Header.value"); value = r.string() }
                else -> r.skip(w)
            }
        }
        return Header(key, value)
    }

    fun encodeRequest(q: ApplicationRequest) = proto { o ->
        if (q.verb.isNotEmpty()) Proto.stringField(o, 1, q.verb)
        if (q.path.isNotEmpty()) Proto.stringField(o, 2, q.path)
        q.headers.forEach { Proto.bytesField(o, 3, encodeHeader(it)) }
        if (q.body.isNotEmpty()) Proto.bytesField(o, 4, q.body)
        if (q.endBody) Proto.boolField(o, 5, true)
    }

    fun decodeRequest(data: ByteArray): ApplicationRequest {
        var verb = ""; var path = ""; val headers = mutableListOf<Header>(); var body = ByteArray(0); var end = false
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.DELIMITED, "ApplicationRequest.verb"); verb = r.string() }
                2 -> { r.expect(w, Proto.DELIMITED, "ApplicationRequest.path"); path = r.string() }
                3 -> { r.expect(w, Proto.DELIMITED, "ApplicationRequest.headers"); headers += decodeHeader(r.delimited()) }
                4 -> { r.expect(w, Proto.DELIMITED, "ApplicationRequest.body"); body = r.delimited() }
                5 -> { r.expect(w, Proto.VARINT, "ApplicationRequest.end_body"); end = r.varint() != 0L }
                else -> r.skip(w)
            }
        }
        return ApplicationRequest(verb, path, headers, body, end)
    }

    fun encodeResponse(s: ApplicationResponse) = proto { o ->
        if (s.status != 0) Proto.int32Field(o, 1, s.status)
        s.headers.forEach { Proto.bytesField(o, 2, encodeHeader(it)) }
        if (s.body.isNotEmpty()) Proto.bytesField(o, 3, s.body)
        if (s.endBody) Proto.boolField(o, 4, true)
    }

    fun decodeResponse(data: ByteArray): ApplicationResponse {
        var status = 0; val headers = mutableListOf<Header>(); var body = ByteArray(0); var end = false
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.VARINT, "ApplicationResponse.status"); status = Proto.decodeInt32(r.varint()) }
                2 -> { r.expect(w, Proto.DELIMITED, "ApplicationResponse.headers"); headers += decodeHeader(r.delimited()) }
                3 -> { r.expect(w, Proto.DELIMITED, "ApplicationResponse.body"); body = r.delimited() }
                4 -> { r.expect(w, Proto.VARINT, "ApplicationResponse.end_body"); end = r.varint() != 0L }
                else -> r.skip(w)
            }
        }
        return ApplicationResponse(status, headers, body, end)
    }

    fun encodeBodyChunk(c: BodyChunk) = proto { o ->
        if (c.data.isNotEmpty()) Proto.bytesField(o, 1, c.data)
        if (c.endBody) Proto.boolField(o, 2, true)
    }

    fun decodeBodyChunk(data: ByteArray): BodyChunk {
        var d = ByteArray(0); var end = false
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.DELIMITED, "BodyChunk.data"); d = r.delimited() }
                2 -> { r.expect(w, Proto.VARINT, "BodyChunk.end_body"); end = r.varint() != 0L }
                else -> r.skip(w)
            }
        }
        return BodyChunk(d, end)
    }

    fun encodeReset(x: Reset) = proto { o ->
        if (x.code != ResetCode.CODE_UNSPECIFIED) Proto.int32Field(o, 1, x.code.wire)
        if (x.reason.isNotEmpty()) Proto.stringField(o, 2, x.reason)
    }

    fun decodeReset(data: ByteArray): Reset {
        var code = ResetCode.CODE_UNSPECIFIED; var reason = ""
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.VARINT, "Reset.code"); code = ResetCode.of(Proto.decodeInt32(r.varint())) }
                2 -> { r.expect(w, Proto.DELIMITED, "Reset.reason"); reason = r.string() }
                else -> r.skip(w)
            }
        }
        return Reset(code, reason)
    }

    fun encodeFrame(fr: ServiceFrame) = proto { o ->
        if (fr.streamId != 0L) Proto.varintField(o, 1, fr.streamId)
        when (val v = fr.value) {
            null -> {}
            is FrameValue.Request -> Proto.bytesField(o, 2, encodeRequest(v.value))
            is FrameValue.Response -> Proto.bytesField(o, 3, encodeResponse(v.value))
            is FrameValue.Chunk -> Proto.bytesField(o, 4, encodeBodyChunk(v.value))
            is FrameValue.ResetFrame -> Proto.bytesField(o, 5, encodeReset(v.value))
        }
    }

    fun decodeFrame(data: ByteArray): ServiceFrame {
        var sid = 0L; var value: FrameValue? = null
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.VARINT, "ServiceFrame.stream_id"); sid = r.varint() }
                2 -> { r.expect(w, Proto.DELIMITED, "ServiceFrame.request"); value = FrameValue.Request(decodeRequest(r.delimited())) }
                3 -> { r.expect(w, Proto.DELIMITED, "ServiceFrame.response"); value = FrameValue.Response(decodeResponse(r.delimited())) }
                4 -> { r.expect(w, Proto.DELIMITED, "ServiceFrame.body_chunk"); value = FrameValue.Chunk(decodeBodyChunk(r.delimited())) }
                5 -> { r.expect(w, Proto.DELIMITED, "ServiceFrame.reset"); value = FrameValue.ResetFrame(decodeReset(r.delimited())) }
                else -> r.skip(w)
            }
        }
        return ServiceFrame(sid, value)
    }

    fun encodeServiceRequest(service: ServiceType, payload: ByteArray) = proto { o ->
        if (service != ServiceType.DAEMON) Proto.varintField(o, 1, service.wire.toLong())
        if (payload.isNotEmpty()) Proto.bytesField(o, 2, payload)
    }

    fun decodeServiceRequest(data: ByteArray): Pair<ServiceType, ByteArray> {
        var service = ServiceType.DAEMON; var payload = ByteArray(0)
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            when (f) {
                1 -> { r.expect(w, Proto.VARINT, "ServiceRequest.service"); service = ServiceType.of(r.varint()) }
                2 -> { r.expect(w, Proto.DELIMITED, "ServiceRequest.payload"); payload = r.delimited() }
                else -> r.skip(w)
            }
        }
        return service to payload
    }

    fun encodeServiceResponse(payload: ByteArray) = if (payload.isEmpty()) ByteArray(0) else proto { Proto.bytesField(it, 1, payload) }

    fun decodeServiceResponse(data: ByteArray): ByteArray {
        var payload = ByteArray(0)
        val r = Proto.Reader(data)
        while (r.more) {
            val (f, w) = r.key()
            if (f == 1) { r.expect(w, Proto.DELIMITED, "ServiceResponse.payload"); payload = r.delimited() } else r.skip(w)
        }
        return payload
    }
}
