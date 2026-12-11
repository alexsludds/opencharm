package dev.opencharm.muse

import dev.opencharm.muse.noise.Envelope
import dev.opencharm.muse.noise.FrameValue
import dev.opencharm.muse.noise.Header
import dev.opencharm.muse.noise.NoiseTransport
import dev.opencharm.muse.noise.NoiseXXInitiator
import dev.opencharm.muse.noise.NoiseXXResponder
import dev.opencharm.muse.noise.ServiceType
import dev.opencharm.muse.noise.X25519KeyPair
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.MessageDigest

class NoiseTest {
    private val n = Vectors.root["noise"]!!.o
    private fun key(name: String) = X25519KeyPair(Vectors.hex(n[name]!!.s))

    private fun handshake(): Pair<NoiseTransport, NoiseTransport> {
        val iKeys = ArrayDeque(listOf(key("initiator_ephemeral"), key("initiator_static")))
        val rKeys = ArrayDeque(listOf(key("responder_ephemeral"), key("responder_static")))
        val ini = NoiseXXInitiator { iKeys.removeFirst() }
        val resp = NoiseXXResponder { rKeys.removeFirst() }
        val m1 = ini.writeMessage1()
        assertEquals(n["msg1"]!!.s, Vectors.hex(m1))
        val m2 = resp.readMessage1WriteMessage2(m1)
        assertEquals(n["msg2"]!!.s, Vectors.hex(m2))
        ini.readMessage2(m2)
        val m3 = ini.writeMessage3()
        assertEquals(n["msg3"]!!.s, Vectors.hex(m3))
        resp.readMessage3(m3)
        assertEquals(n["handshake_hash"]!!.s, Vectors.hex(ini.handshakeHash))
        val ids = ArrayDeque(n["chunk_ids"]!!.a.map { it.jsonPrimitive.long })
        val (iSend, iRecv) = ini.split()
        val (rSend, rRecv) = resp.split()
        return NoiseTransport(iSend, iRecv) { ids.removeFirst() } to NoiseTransport(rSend, rRecv)
    }

    @Test fun handshakeAndClientFramesMatchSdk() {
        val (client, _) = handshake()
        val cf = n["client_frames"]!!.o
        val req = client.encryptHttpRequest("POST", "/chat/stream", """{"message":"hi"}""".toByteArray(), ServiceType.DAEMON,
            listOf(Header("Content-Type", "application/json"), Header("x-app-id", "musegadget")))
        assertEquals(cf["request"]!!.o["stream_id"]!!.jsonPrimitive.long, req.streamId)
        assertEquals(cf["request"]!!.o["frames"]!!.a.map { it.s }, req.frames.map(Vectors::hex))
        val ctl = client.startStreamRequest("POST", "/api/gadget/control", ServiceType.GADGET)
        assertEquals(cf["control_open"]!!.o["frames"]!!.a.map { it.s }, ctl.frames.map(Vectors::hex))
        val chunk = client.encryptBodyChunk(ctl.streamId, byteArrayOf(5, 0, 0, 0) + "hello".toByteArray(), ServiceType.GADGET)
        assertEquals(cf["control_chunk"]!!.a.map { it.s }, chunk.map(Vectors::hex))
        val rst = client.encryptReset(req.streamId, reason = "request ended")
        assertEquals(cf["reset"]!!.a.map { it.s }, rst.map(Vectors::hex))
    }

    @Test fun decryptsServerFramesFromSdk() {
        val (client, _) = handshake()
        // Advance the send side as the vector generator did, so nonces line up (send and receive are independent anyway).
        for (sf in n["server_frames"]!!.a) {
            val o = sf.o
            val frames = o["frames"]!!.a.map { Vectors.hex(it.s) }
            var frame: dev.opencharm.muse.noise.ServiceFrame? = null
            frames.forEachIndexed { i, f ->
                val out = client.decryptFrame(f)
                if (i < frames.size - 1) assertNull(out) else frame = out
            }
            val fr = frame!!
            assertEquals(o["stream_id"]!!.jsonPrimitive.long, fr.streamId)
            when (o["kind"]!!.s) {
                "response" -> {
                    val r = (fr.value as FrameValue.Response).value
                    assertEquals(o["status"]!!.jsonPrimitive.int, r.status)
                    assertEquals(o["body"]!!.s, Vectors.hex(r.body))
                    assertEquals(o["end"]!!.jsonPrimitive.boolean, r.endBody)
                    assertEquals(Header("content-type", "application/json"), r.headers.single())
                }
                "body_chunk" -> {
                    val c = (fr.value as FrameValue.Chunk).value
                    assertEquals(o["body_sha256"]!!.s, Vectors.hex(MessageDigest.getInstance("SHA-256").digest(c.data)))
                }
                "reset" -> {
                    val r = (fr.value as FrameValue.ResetFrame).value
                    assertEquals(o["code"]!!.jsonPrimitive.int, r.code.wire)
                    assertEquals(o["reason"]!!.s, r.reason)
                }
            }
        }
    }

    @Test fun envelopeEdgeCases() {
        for (c in Vectors.root["envelope"]!!.a) {
            val o = c.o
            val bytes = Vectors.hex(o["hex"]!!.s)
            when (o["name"]!!.s) {
                "negative status" -> {
                    val f = Envelope.decodeFrame(bytes)
                    assertEquals(-1, (f.value as FrameValue.Response).value.status)
                    assertArrayEquals(bytes, Envelope.encodeFrame(f))
                }
                "large stream id" -> {
                    val f = Envelope.decodeFrame(bytes)
                    assertEquals(o["stream_id"]!!.jsonPrimitive.long, f.streamId)
                    assertArrayEquals(bytes, Envelope.encodeFrame(f))
                }
                "service request gadget" -> {
                    assertArrayEquals(bytes, Envelope.encodeServiceRequest(ServiceType.GADGET, "abc".toByteArray()))
                }
            }
        }
    }
}
