package dev.opencharm.kasa

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Kasa through TP-Link's cloud, for when the charm is away from home Wi-Fi.
 * Uses the same passthrough the Kasa app uses: log in with the TP-Link
 * account, list devices, then relay the local-protocol JSON through the
 * device's app server. Not an official API; TP-Link can change it.
 */
class KasaCloud(private val terminalId: String = UUID.randomUUID().toString()) {
    data class CloudDevice(val id: String, val alias: String, val model: String, val serverUrl: String, val online: Boolean)

    var token: String? = null
        private set

    fun login(user: String, password: String) {
        val r = post(BASE, buildJsonObject {
            put("method", "login")
            put("params", buildJsonObject {
                put("appType", "Kasa_Android"); put("cloudUserName", user); put("cloudPassword", password); put("terminalUUID", terminalId)
            })
        })
        token = ((r["result"] as? JsonObject)?.get("token") as? JsonPrimitive)?.content
            ?: throw IOException("TP-Link login failed (${r["error_code"]})")
    }

    fun devices(): List<CloudDevice> {
        val t = token ?: throw IOException("not logged in")
        val r = post("$BASE?token=$t", buildJsonObject { put("method", "getDeviceList") })
        val list = (r["result"] as? JsonObject)?.get("deviceList") as? JsonArray ?: return emptyList()
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.content ?: ""
            CloudDevice(s("deviceId"), s("alias"), s("deviceModel"), s("appServerUrl"), (o["status"] as? JsonPrimitive)?.intOrNull == 1)
        }
    }

    /** Sends local-protocol JSON to a device through the cloud. */
    fun passthrough(dev: CloudDevice, requestJson: String): JsonObject {
        val t = token ?: throw IOException("not logged in")
        val r = post("${dev.serverUrl}?token=$t", buildJsonObject {
            put("method", "passthrough")
            put("params", buildJsonObject { put("deviceId", dev.id); put("requestData", requestJson) })
        })
        val data = ((r["result"] as? JsonObject)?.get("responseData") as? JsonPrimitive)?.content
            ?: throw IOException("passthrough failed (${r["error_code"]})")
        return Json.parseToJsonElement(data).jsonObject
    }

    fun setPower(dev: CloudDevice, on: Boolean, bulb: Boolean) {
        val v = if (on) 1 else 0
        passthrough(dev, if (bulb) """{"smartlife.iot.smartbulb.lightingservice":{"transition_light_state":{"on_off":$v}}}"""
        else """{"system":{"set_relay_state":{"state":$v}}}""")
    }

    private fun post(url: String, body: JsonObject): JsonObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val text = (if (c.responseCode in 200..299) c.inputStream else c.errorStream ?: throw IOException("HTTP ${c.responseCode}")).use { it.readBytes().decodeToString() }
        return Json.parseToJsonElement(text).jsonObject
    }

    companion object { const val BASE = "https://wap.tplinkcloud.com" }
}
