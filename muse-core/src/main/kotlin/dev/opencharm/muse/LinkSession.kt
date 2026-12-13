package dev.opencharm.muse

import dev.opencharm.muse.noise.FrameValue
import dev.opencharm.muse.noise.Header
import dev.opencharm.muse.noise.NoiseTransport
import dev.opencharm.muse.noise.NoiseXXInitiator
import dev.opencharm.muse.noise.ServiceFrame
import dev.opencharm.muse.noise.ServiceType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What the device tells Muse about itself in link.register. */
data class DeviceDescription(
    val nodeId: String,
    val displayName: String,
    val version: String,
    /** commands_v2: name -> {description, required, optional}. */
    val commands: JsonObject,
    val modelId: String = "opencharm-watch",
    val modelName: String = "opencharm watch",
    val platform: String = "android",
) {
    fun registerMessage(id: String) = buildJsonObject {
        put("type", "req"); put("id", id); put("method", "link.register")
        put("params", buildJsonObject {
            put("node_id", nodeId); put("display_name", displayName); put("platform", platform)
            put("version", version); put("device_family", "gadget"); put("model_id", modelId)
            put("metadata", buildJsonObject { put("model_name", modelName) })
            put("is_wakeup_supported", false)
            put("commands_v2", commands)
        })
    }
}

enum class Outcome { CLOSED, AUTH_REJECTED, FORBIDDEN, UNPAIRED, STOPPED }

class HttpReply(val status: Int, val body: ByteArray) {
    val ok get() = status in 200..299
    fun json(): JsonElement? = try { if (body.isEmpty()) null else Json.parseToJsonElement(body.decodeToString()) } catch (e: Exception) { null }
}

/** Handles a link.invoke from Muse: command, params, timeout. Returns {"ok":…, "payload"/"error":…}. */
typealias InvokeHandler = suspend (command: String, params: JsonObject, timeoutMs: Long?) -> JsonObject

/**
 * One control session with a Muse VM, port of link_client.py: WebSocket to
 * /v1/noise with the VM bearer, Noise XX, then a long-lived
 * POST /api/gadget/control stream carrying u32-LE length-prefixed JSON.
 */
class LinkSession(
    private val http: OkHttpClient,
    noiseHost: String,
    vmId: String,
    private val vmToken: String,
    private val device: DeviceDescription,
    private val onInvoke: InvokeHandler,
    private val onEvent: (JsonObject) -> Unit = {},
    scheme: String = "wss",
    private val userAgent: String = MuseApi.USER_AGENT,
) {
    private val url = "$scheme://$noiseHost/v1/noise?vm_id=" + URLEncoder.encode(vmId, "UTF-8").replace("+", "%20")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private val sendLock = Mutex()
    private lateinit var ws: WebSocket
    private lateinit var transport: NoiseTransport
    private val opened = CompletableDeferred<Unit>()
    private val ended = CompletableDeferred<Outcome>()
    private var controlStreamId = 0L
    private var registerId = ""
    private val streams = ConcurrentHashMap<Long, Stream>()
    @Volatile private var closed = false

    val registered = CompletableDeferred<Unit>()
    @Volatile var museName: String? = null; private set

    /** One request's response: status, then body chunks. */
    inner class Stream(val streamId: Long) {
        val status = CompletableDeferred<ApplicationHead>()
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        internal fun onFrame(frame: ServiceFrame) {
            when (val v = frame.value) {
                is FrameValue.Response -> {
                    status.complete(ApplicationHead(v.value.status, v.value.headers))
                    if (v.value.body.isNotEmpty()) chunks.trySend(v.value.body)
                    if (v.value.endBody) end(null)
                }
                is FrameValue.Chunk -> {
                    if (v.value.data.isNotEmpty()) chunks.trySend(v.value.data)
                    if (v.value.endBody) end(null)
                }
                is FrameValue.ResetFrame -> end(java.io.IOException("stream reset: ${v.value.reason}"))
                else -> {}
            }
        }
        internal fun end(err: Throwable?) {
            streams.remove(streamId)
            status.completeExceptionally(err ?: java.io.IOException("stream ended without a response"))
            chunks.close(err)
        }
        val endedNormally get() = chunks.isClosedForSend
    }

    data class ApplicationHead(val status: Int, val headers: List<Header>)

    /** Connects, handshakes, registers. Returns how the session ended. */
    suspend fun run(): Outcome {
        val req = Request.Builder().url(url.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://"))
            .header("Authorization", "Bearer $vmToken").header("User-Agent", userAgent).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { incoming.trySend(bytes.toByteArray()) }
            override fun onMessage(webSocket: WebSocket, text: String) { /* text frames are ignored */ }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); finish(Outcome.CLOSED) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { finish(Outcome.CLOSED) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                when (code) {
                    401 -> finish(Outcome.AUTH_REJECTED)
                    403 -> finish(Outcome.FORBIDDEN)
                    else -> finish(Outcome.CLOSED)
                }
                opened.completeExceptionally(t)
            }
        })
        try {
            withTimeout(HANDSHAKE_TIMEOUT_MS) {
                opened.await()
                val ini = NoiseXXInitiator()
                ws.send(ini.writeMessage1().toByteString())
                ini.readMessage2(incoming.receive())
                ws.send(ini.writeMessage3().toByteString())
                val (s, r) = ini.split()
                transport = NoiseTransport(s, r)
            }
            openControlStream()
            scope.launch { readLoop() }
        } catch (e: Exception) {
            if (!ended.isCompleted) finish(Outcome.CLOSED)
        }
        return ended.await()
    }

    fun stop() = finish(Outcome.STOPPED)

    private fun finish(outcome: Outcome) {
        if (!ended.complete(outcome)) return
        closed = true
        streams.values.toList().forEach { it.end(java.io.IOException("session ended")) }
        registered.completeExceptionally(java.io.IOException("session ended: $outcome"))
        if (this::ws.isInitialized) ws.close(1000, null)
        incoming.close()
        scope.cancel()
    }

    private suspend fun sendFrames(encrypt: () -> Any): Any = sendLock.withLock {
        if (closed) throw java.io.IOException("session closed")
        val result = encrypt()
        val frames = if (result is NoiseTransport.Encrypted) result.frames else @Suppress("UNCHECKED_CAST") (result as List<ByteArray>)
        for (f in frames) if (!ws.send(f.toByteString())) { finish(Outcome.CLOSED); throw java.io.IOException("send failed") }
        result
    }

    private suspend fun openControlStream() {
        val enc = sendFrames { transport.startStreamRequest("POST", "/api/gadget/control", ServiceType.GADGET) } as NoiseTransport.Encrypted
        controlStreamId = enc.streamId
        registerId = UUID.randomUUID().toString()
        sendControl(device.registerMessage(registerId))
    }

    /** Sends one control message (length-prefixed JSON) on the control stream. */
    suspend fun sendControl(message: JsonObject) {
        val bytes = encodeMessage(message)
        sendFrames { transport.encryptBodyChunk(controlStreamId, bytes, ServiceType.GADGET) }
    }

    private suspend fun readLoop() {
        val decoder = MessageDecoder()
        for (raw in incoming) {
            val frame = try { transport.decryptFrame(raw) } catch (e: Exception) { finish(Outcome.CLOSED); return } ?: continue
            if (frame.streamId != controlStreamId) {
                streams[frame.streamId]?.onFrame(frame)
                continue
            }
            val (data, end) = when (val v = frame.value) {
                is FrameValue.ResetFrame -> { finish(Outcome.CLOSED); return }
                is FrameValue.Response -> {
                    if (v.value.status !in 200..299) { finish(if (v.value.status == 403) Outcome.FORBIDDEN else Outcome.CLOSED); return }
                    v.value.body to v.value.endBody
                }
                is FrameValue.Chunk -> v.value.data to v.value.endBody
                else -> continue
            }
            for (m in decoder.feed(data)) handle(m)?.let { finish(it); return }
            if (end) { finish(Outcome.CLOSED); return }
        }
    }

    private fun handle(m: JsonObject): Outcome? {
        if (m.str("id") == registerId && m["method"] == null) {
            val err = m["error"]
            if ((err != null && err != JsonNull) || (m["ok"] as? JsonPrimitive)?.booleanOrNull == false) return Outcome.FORBIDDEN
            if (registered.complete(Unit)) scope.launch { readMuseName() }
            return null
        }
        val event = m.str("event")
        if (event == "link.unpaired" || event == "node.unpaired") return Outcome.UNPAIRED
        if (m.str("method") == "link.invoke") { scope.launch { invoke(m) }; return null }
        onEvent(m)
        return null
    }

    private suspend fun invoke(m: JsonObject) {
        val id = m.str("id") ?: return
        val command = m["command"]
        val result: JsonObject = if (command !is JsonPrimitive || !command.isString) {
            buildJsonObject { put("ok", false); put("error", "command must be a string") }
        } else try {
            onInvoke(command.content, m["params"] as? JsonObject ?: JsonObject(emptyMap()),
                (m["timeout_ms"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 })
        } catch (e: Exception) {
            buildJsonObject { put("ok", false); put("error", "command failed") }
        }
        sendControl(JsonObject(mapOf("method" to JsonPrimitive("link.result"), "id" to JsonPrimitive(id)) + result))
    }

    private suspend fun readMuseName() {
        try {
            val r = request("GET", "/api/gadget/me", service = ServiceType.GADGET)
            val name = ((r.json() as? JsonObject)?.get("result") as? JsonObject)?.str("muse_name")
            if (r.ok && !name.isNullOrBlank()) museName = name
        } catch (_: Exception) {}
    }

    private fun httpHeaders(extra: List<Header>) = extra + Header("x-request-id", UUID.randomUUID().toString()) + Header("x-app-id", APP_ID)

    /** Opens a request and returns its response stream. Cancel with [cancel]. */
    suspend fun open(method: String, path: String, body: ByteArray = ByteArray(0), headers: List<Header> = emptyList(),
                     service: ServiceType = ServiceType.DAEMON): Stream {
        var stream: Stream? = null
        val inParts = body.size > MAX_INLINE_REQUEST_BYTES
        val enc = sendFrames {
            val e = if (inParts) transport.startStreamRequest(method, path, service, headers)
            else transport.encryptHttpRequest(method, path, body, service, headers)
            stream = Stream(e.streamId).also { streams[e.streamId] = it }
            e
        } as NoiseTransport.Encrypted
        if (inParts) {
            var off = 0
            while (off < body.size) {
                val part = body.copyOfRange(off, minOf(off + REQUEST_CHUNK_BYTES, body.size))
                off += part.size
                val last = off == body.size
                sendFrames { transport.encryptBodyChunk(enc.streamId, part, service, last) }
            }
        }
        return stream!!
    }

    suspend fun cancel(stream: Stream, service: ServiceType = ServiceType.DAEMON) {
        if (stream.endedNormally || closed) return
        streams.remove(stream.streamId)
        try { sendFrames { transport.encryptReset(stream.streamId, service, "consumer closed") } } catch (_: Exception) {}
    }

    /** A buffered request for small JSON replies. */
    suspend fun request(method: String, path: String, body: ByteArray = ByteArray(0), headers: List<Header> = emptyList(),
                        service: ServiceType = ServiceType.DAEMON, timeoutMs: Long = REQUEST_TIMEOUT_MS): HttpReply {
        val s = open(method, path, body, httpHeaders(headers), service)
        try {
            return withTimeout(timeoutMs) {
                val head = s.status.await()
                val out = java.io.ByteArrayOutputStream()
                for (c in s.chunks) { out.write(c); if (out.size() > MAX_RESPONSE_BYTES) throw java.io.IOException("response too large") }
                HttpReply(head.status, out.toByteArray())
            }
        } catch (e: Exception) {
            cancel(s, service); throw e
        }
    }

    /**
     * Posts a user message to Muse as coming from this device (POST /chat/stream).
     * [sessionId] picks a side chat and must be a UUID; a new one starts a chat.
     */
    suspend fun sendChat(message: String, sessionId: String? = null, outputModality: String = "text", deviceHint: String? = null): HttpReply {
        val body = buildJsonObject {
            put("message", message); put("output_modality", outputModality); put("device_id", device.nodeId)
            if (!sessionId.isNullOrEmpty()) put("session_id", sessionId)
            if (deviceHint != null) put("device", deviceHint)
        }
        return request("POST", "/chat/stream", body.toString().toByteArray(), listOf(Header("Content-Type", "application/json")))
    }

    /** Posts a WAV voice note; Muse replies in its chat. */
    suspend fun sendVoice(wav: ByteArray, sessionId: String? = null, outputModality: String? = null): HttpReply {
        require(wav.isNotEmpty() && wav.size <= 2 * 1024 * 1024) { "voice note must be at most 2 MiB of WAV" }
        val body = buildJsonObject {
            put("message", ""); put("device_id", device.nodeId)
            put("items", kotlinx.serialization.json.buildJsonArray {
                add(buildJsonObject {
                    put("type", "file"); put("mime_type", "audio/wav"); put("filename", "voice_note.wav")
                    put("data_base64", java.util.Base64.getEncoder().encodeToString(wav))
                })
            })
            if (!sessionId.isNullOrEmpty()) put("session_id", sessionId)
            if (outputModality != null) put("output_modality", outputModality)
        }
        return request("POST", "/chat/stream", body.toString().toByteArray(), listOf(Header("Content-Type", "application/json")))
    }

    /** Muse refused /chat/subscribe. 404: the side chat doesn't exist until its first message. */
    class ChatRefused(val status: Int) : java.io.IOException("/chat/subscribe: HTTP $status")

    /**
     * Muse's chat events (NDJSON from /chat/subscribe), only {"type":"event"} objects.
     * [sessionId] must be a UUID.
     */
    fun subscribeChat(sessionId: String? = null): Flow<JsonObject> = flow {
        val body = (if (sessionId != null) buildJsonObject { put("session_id", sessionId) } else JsonObject(emptyMap())).toString().toByteArray()
        val s = open("POST", "/chat/subscribe", body, httpHeaders(listOf(Header("Content-Type", "application/json"), Header("Accept", "application/x-ndjson"))))
        try {
            val head = withTimeout(REQUEST_TIMEOUT_MS) { s.status.await() }
            if (head.status !in 200..299) throw ChatRefused(head.status)
            val buf = java.io.ByteArrayOutputStream()
            for (chunk in s.chunks) {
                for (b in chunk) {
                    buf.write(b.toInt())
                    if (buf.size() > MAX_CHAT_EVENT_BYTES) throw java.io.IOException("chat event exceeds 256 KiB")
                    if (b == '\n'.code.toByte()) { chatEvent(buf.toByteArray())?.let { emit(it) }; buf.reset() }
                }
            }
            if (buf.size() > 0) chatEvent(buf.toByteArray())?.let { emit(it) }
        } finally {
            cancel(s)
        }
    }

    /** MP3 for a voice-modality assistant reply. */
    fun streamTts(messageId: String): Flow<ByteArray> = flow {
        val id = URLEncoder.encode(messageId, "UTF-8").replace("+", "%20")
        for (prefix in listOf("/api/voice/tts-stream", "/voice/tts-stream")) {
            val s = open("GET", "$prefix?message_id=$id", headers = httpHeaders(listOf(Header("Accept", "audio/mpeg"))))
            try {
                val head = withTimeout(REQUEST_TIMEOUT_MS) { s.status.await() }
                if (head.status == 404 && prefix == "/api/voice/tts-stream") continue
                if (head.status !in 200..299) throw java.io.IOException("$prefix: HTTP ${head.status}")
                for (c in s.chunks) emit(c)
                return@flow
            } finally { cancel(s) }
        }
    }

    private fun chatEvent(raw: ByteArray): JsonObject? {
        val text = raw.decodeToString().trim()
        if (text.isEmpty()) return null
        val o = try { Json.parseToJsonElement(text) as? JsonObject } catch (e: Exception) { null }
        return o?.takeIf { it.str("type") == "event" }
    }

    companion object {
        const val APP_ID = "musegadget"
        const val HANDSHAKE_TIMEOUT_MS = 20_000L
        const val REQUEST_TIMEOUT_MS = 60_000L
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        const val MAX_CHAT_EVENT_BYTES = 256 * 1024
        const val MAX_INLINE_REQUEST_BYTES = 64 * 1024
        const val REQUEST_CHUNK_BYTES = 16 * 1024
        const val MAX_INBOUND_MESSAGE = 4 * 1024 * 1024

        fun encodeMessage(obj: JsonObject): ByteArray {
            val data = obj.toString().toByteArray()
            return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array() + data
        }
    }
}

/** Splits the control stream into length-prefixed JSON messages. */
class MessageDecoder {
    private var buf = ByteArray(0)
    fun feed(data: ByteArray): List<JsonObject> {
        buf += data
        val out = mutableListOf<JsonObject>()
        while (buf.size >= 4) {
            val len = ByteBuffer.wrap(buf, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            if (len > LinkSession.MAX_INBOUND_MESSAGE) throw IllegalArgumentException("inbound message too large: $len")
            if (buf.size < 4 + len) break
            val raw = buf.copyOfRange(4, 4 + len.toInt())
            buf = buf.copyOfRange(4 + len.toInt(), buf.size)
            if (raw.isEmpty()) continue
            (try { Json.parseToJsonElement(raw.decodeToString()) } catch (e: Exception) { null } as? JsonObject)?.let { out += it }
        }
        return out
    }
}
