package dev.opencharm.kasa

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * TP-Link Kasa local protocol (port 9999): JSON "encrypted" with an
 * autokey XOR starting at 171. TCP frames carry a 4-byte big-endian length.
 * This is the protocol of Kasa plugs, switches and bulbs on the older
 * firmware; devices on KLAP firmware need the TP-Link account and are
 * handled by [KasaCloud].
 */
object KasaCodec {
    fun encrypt(plain: String): ByteArray {
        val b = plain.toByteArray()
        var key = 171
        return ByteArray(b.size) { i -> val c = (b[i].toInt() and 0xff) xor key; key = c; c.toByte() }
    }

    fun decrypt(data: ByteArray, from: Int = 0, len: Int = data.size - from): String {
        var key = 171
        val out = ByteArray(len)
        for (i in 0 until len) { val c = data[from + i].toInt() and 0xff; out[i] = (c xor key).toByte(); key = c }
        return out.decodeToString()
    }

    fun frame(plain: String): ByteArray {
        val e = encrypt(plain)
        return byteArrayOf((e.size ushr 24).toByte(), (e.size ushr 16).toByte(), (e.size ushr 8).toByte(), e.size.toByte()) + e
    }
}

/** One Kasa device found on the LAN. */
data class KasaDevice(val host: String, val alias: String, val model: String, val isBulb: Boolean, val on: Boolean, val children: List<Child> = emptyList()) {
    data class Child(val id: String, val alias: String, val on: Boolean)
}

class KasaLocal(private val timeoutMs: Int = 1500) {
    fun send(host: String, json: String): JsonObject {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, 9999), timeoutMs)
            s.soTimeout = timeoutMs
            s.getOutputStream().write(KasaCodec.frame(json))
            val input = DataInputStream(s.getInputStream())
            val len = input.readInt()
            if (len < 0 || len > 1 shl 20) throw IOException("bad Kasa reply length $len")
            val buf = ByteArray(len); input.readFully(buf)
            return Json.parseToJsonElement(KasaCodec.decrypt(buf)).jsonObject
        }
    }

    /** UDP broadcast discovery. */
    fun discover(broadcast: String = "255.255.255.255", waitMs: Int = 1500): List<KasaDevice> {
        val found = LinkedHashMap<String, KasaDevice>()
        DatagramSocket().use { sock ->
            sock.broadcast = true
            sock.soTimeout = 250
            val q = KasaCodec.encrypt(SYSINFO)
            repeat(2) { sock.send(DatagramPacket(q, q.size, InetAddress.getByName(broadcast), 9999)) }
            val end = System.currentTimeMillis() + waitMs
            val buf = ByteArray(8192)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try { sock.receive(p) } catch (e: SocketTimeoutException) { continue }
                val host = p.address.hostAddress ?: continue
                val o = try { Json.parseToJsonElement(KasaCodec.decrypt(p.data, 0, p.length)).jsonObject } catch (e: Exception) { continue }
                parseSysinfo(host, o)?.let { found[host] = it }
            }
        }
        return found.values.toList()
    }

    fun info(host: String): KasaDevice? = parseSysinfo(host, send(host, SYSINFO))

    /** Switches a plug, a strip outlet ([childId]) or a bulb. */
    fun setPower(dev: KasaDevice, on: Boolean, childId: String? = null) {
        val v = if (on) 1 else 0
        val cmd = when {
            dev.isBulb -> """{"smartlife.iot.smartbulb.lightingservice":{"transition_light_state":{"on_off":$v,"transition_period":300}}}"""
            childId != null -> """{"context":{"child_ids":["$childId"]},"system":{"set_relay_state":{"state":$v}}}"""
            else -> """{"system":{"set_relay_state":{"state":$v}}}"""
        }
        val r = send(dev.host, cmd)
        val err = r.toString().let { Regex("\"err_code\":(-?\\d+)").findAll(it).map { m -> m.groupValues[1].toInt() }.firstOrNull { c -> c != 0 } }
        if (err != null) throw IOException("Kasa error $err")
    }

    /** Bulb brightness 1..100. */
    fun setBrightness(dev: KasaDevice, pct: Int) {
        require(dev.isBulb)
        send(dev.host, """{"smartlife.iot.smartbulb.lightingservice":{"transition_light_state":{"on_off":1,"brightness":${pct.coerceIn(1, 100)},"transition_period":300}}}""")
    }

    companion object {
        const val SYSINFO = """{"system":{"get_sysinfo":{}}}"""

        fun parseSysinfo(host: String, o: JsonObject): KasaDevice? {
            val si = (o["system"] as? JsonObject)?.get("get_sysinfo") as? JsonObject ?: return null
            fun s(k: String) = (si[k] as? JsonPrimitive)?.content ?: ""
            val type = s("type").ifEmpty { s("mic_type") }.lowercase()
            val bulb = "bulb" in type
            val on = if (bulb) ((si["light_state"] as? JsonObject)?.get("on_off") as? JsonPrimitive)?.intOrNull == 1
            else (si["relay_state"] as? JsonPrimitive)?.intOrNull == 1
            val children = (si["children"] as? JsonArray)?.mapNotNull { c ->
                val co = c as? JsonObject ?: return@mapNotNull null
                val id = (co["id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                val fullId = if (id.length <= 2) s("deviceId") + id else id
                KasaDevice.Child(fullId, (co["alias"] as? JsonPrimitive)?.content ?: id, (co["state"] as? JsonPrimitive)?.intOrNull == 1)
            } ?: emptyList()
            return KasaDevice(host, s("alias"), s("model"), bulb, on, children)
        }

        /** Finds the device or outlet whose name best matches what was said. */
        fun match(devices: List<KasaDevice>, name: String): Pair<KasaDevice, String?>? {
            val q = norm(name)
            val all = devices.flatMap { d -> listOf(Triple(d, null as String?, d.alias)) + d.children.map { Triple(d, it.id, it.alias) } }
            return (all.firstOrNull { norm(it.third) == q }
                ?: all.firstOrNull { norm(it.third).contains(q) || q.contains(norm(it.third)) }
                ?: all.maxByOrNull { overlap(norm(it.third), q) }?.takeIf { overlap(norm(it.third), q) > 0 })
                ?.let { it.first to it.second }
        }

        private fun norm(s: String) = s.lowercase().replace(Regex("\\b(the|light|lights|lamp|plug)\\b"), " ").replace(Regex("[^a-z0-9 ]"), " ").trim().replace(Regex("\\s+"), " ")
        private fun overlap(a: String, b: String) = a.split(" ").filter { it.isNotEmpty() }.toSet().intersect(b.split(" ").toSet()).size
    }
}
