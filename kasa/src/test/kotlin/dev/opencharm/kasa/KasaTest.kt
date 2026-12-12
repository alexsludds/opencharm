package dev.opencharm.kasa

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

class KasaTest {
    @Test fun codecMatchesKnownVector() {
        // python-kasa's well-known encoding of {"system":{"get_sysinfo":{}}} starts d0 f2 81 f8 8b ff 9a f7 d5 ef 94 b6.
        val e = KasaCodec.encrypt(KasaLocal.SYSINFO)
        assertEquals("d0f281f88bff9af7d5ef94b6", e.copyOf(12).joinToString("") { "%02x".format(it.toInt() and 0xff) })
        assertEquals(KasaLocal.SYSINFO, KasaCodec.decrypt(e))
    }

    @Test fun talksToAFakePlug() {
        val server = ServerSocket(0)
        var got = ""
        val t = thread {
            repeat(2) {
                server.accept().use { s ->
                    val inp = DataInputStream(s.getInputStream()); val n = inp.readInt(); val b = ByteArray(n); inp.readFully(b)
                    got = KasaCodec.decrypt(b)
                    val reply = if ("get_sysinfo" in got)
                        """{"system":{"get_sysinfo":{"alias":"Living Room Lamp","model":"HS103","type":"IOT.SMARTPLUGSWITCH","relay_state":0,"err_code":0}}}"""
                    else """{"system":{"set_relay_state":{"err_code":0}}}"""
                    DataOutputStream(s.getOutputStream()).write(KasaCodec.frame(reply))
                }
            }
        }
        // The fake listens on a random port; talk to it with a local helper that targets that port.
        val k = object { fun send(json: String): String {
            java.net.Socket("127.0.0.1", server.localPort).use { s ->
                s.getOutputStream().write(KasaCodec.frame(json))
                val inp = DataInputStream(s.getInputStream()); val n = inp.readInt(); val b = ByteArray(n); inp.readFully(b)
                return KasaCodec.decrypt(b)
            }
        } }
        val dev = KasaLocal.parseSysinfo("127.0.0.1", Json.parseToJsonElement(k.send(KasaLocal.SYSINFO)).jsonObject)!!
        assertEquals("Living Room Lamp", dev.alias)
        k.send("""{"system":{"set_relay_state":{"state":1}}}""")
        t.join(2000)
        assertTrue(got.contains("\"state\":1"))
        assertEquals(dev to null, KasaLocal.match(listOf(dev), "living room light"))
    }
}
