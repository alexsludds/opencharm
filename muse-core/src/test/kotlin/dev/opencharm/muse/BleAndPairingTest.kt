package dev.opencharm.muse

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleAndPairingTest {
    private val v = Vectors.root

    @Test fun bleFramingMatchesSdk() {
        for (case in v["ble_framing"]!!.a) {
            val data = Vectors.hex(case.o["data"]!!.s)
            val mtu = case.o["mtu"]!!.jsonPrimitive.long.toInt()
            val packets = BleFraming.encodeChunks(data, mtu).map(Vectors::hex)
            assertEquals(case.o["packets"]!!.a.map { it.s }, packets)
            val asm = ChunkAssembler()
            var out: ByteArray? = null
            packets.forEach { out = asm.feed(Vectors.hex(it)) }
            assertArrayEquals(data, out)
        }
    }

    @Test fun base64UrlRoundTrip() {
        for (n in 0..40) {
            val b = ByteArray(n) { (it * 37 + 11).toByte() }
            val enc = B64Url.encode(b)
            assertEquals(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b), enc)
            if (n > 0) assertArrayEquals(b, B64Url.decode(enc))
        }
    }

    @Test fun pairingMatchesSdkByteForByte() {
        val p = v["pairing"]!!.o
        val id = p["identity"]!!.o
        val key = P256.keyPair(Vectors.hex(p["device_scalar"]!!.s), Vectors.hex(p["device_point"]!!.s))
        val nonce = Vectors.hex(p["device_nonce"]!!.s)
        val session = PairingSession(
            nodeId = id["node_id"]!!.s, deviceId = id["device_id"]!!.s, mac = id["mac"]!!.s,
            firmwareVersion = id["firmware_version"]!!.s, sdkToken = p["sdk_token"]!!.s,
            clock = { 0L }, generateKey = { key }, randomBytes = { n -> nonce.copyOf(n) },
        )
        assertEquals(p["device_info"]!!.o, session.deviceInfo())
        val ready = session.handleHello(p["hello"]!!.o)
        assertEquals(p["ready"]!!.o, ready)

        val toDevice = p["records_to_device"]!!.a
        assertEquals(toDevice[0].o["plaintext"]!!.s, session.decrypt(toDevice[0].o["envelope"]!!.o))
        val gen = session.handleClientFinished(JsonObject(mapOf("action" to kotlinx.serialization.json.JsonPrimitive("pairing_client_finished"))))
        assertTrue(gen != 0)
        assertEquals(p["records_from_device"]!!.a[0].o["envelope"]!!.o, session.encryptStatus("pairing_confirmed", gen))
        assertEquals(toDevice[1].o["plaintext"]!!.s, session.decrypt(toDevice[1].o["envelope"]!!.o))
        val provGen = session.markProvisioning()
        assertEquals(p["records_from_device"]!!.a[1].o["envelope"]!!.o, session.encryptStatus("wifi_connecting", provGen))
    }

    @Test fun replayedRecordClearsSession() {
        val p = v["pairing"]!!.o
        val id = p["identity"]!!.o
        val key = P256.keyPair(Vectors.hex(p["device_scalar"]!!.s), Vectors.hex(p["device_point"]!!.s))
        val nonce = Vectors.hex(p["device_nonce"]!!.s)
        val session = PairingSession(id["node_id"]!!.s, id["device_id"]!!.s, id["mac"]!!.s, id["firmware_version"]!!.s,
            clock = { 0L }, generateKey = { key }, randomBytes = { n -> nonce.copyOf(n) })
        session.handleHello(p["hello"]!!.o)
        val rec = p["records_to_device"]!!.a[0].o["envelope"]!!.o
        session.decrypt(rec)
        try { session.decrypt(rec); throw AssertionError("replay accepted") } catch (e: PairingException) {
            assertEquals(PairingSession.ERROR_DECRYPT, e.status)
        }
        assertEquals(PairingSession.State.IDLE, session.currentState)
        assertNull(session.encryptStatus("x"))
    }

    @Test fun badHelloRejected() {
        val session = PairingSession("gadget-a1b2c3", "hatch-link:02:11:22:a1:b2:c3", "02:11:22:a1:b2:c3", "1")
        val hello = v["pairing"]!!.o["hello"]!!.o.toMutableMap()
        hello["mobile_pub"] = kotlinx.serialization.json.JsonPrimitive(B64Url.encode(byteArrayOf(4) + ByteArray(64) { 1 }))
        try { session.handleHello(JsonObject(hello)); throw AssertionError("off-curve point accepted") } catch (e: PairingException) {
            assertEquals(PairingSession.ERROR_INVALID_HELLO, e.status)
        }
    }

    @Test fun identityNames() {
        val i = Identity("02:11:22:a1:b2:c3")
        assertEquals("gadget-a1b2c3", i.nodeId)
        assertEquals("MuseGadgetA1B2C3", i.bleName)
        assertEquals("hatch-link:02:11:22:a1:b2:c3", i.deviceId)
        val g = Identity.generate()
        assertEquals(2, Integer.parseInt(g.mac.substring(0, 2), 16) and 3)
    }
}
