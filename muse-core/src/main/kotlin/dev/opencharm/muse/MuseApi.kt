package dev.opencharm.muse

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** A VM leased to the device, from fetch_vms. */
data class MuseVm(val url: String, val authToken: String, val name: String, val id: String, val isDefault: Boolean) {
    /** The id a session names: vm_id, else the first host label of the URL. Never the name. */
    val sessionId: String get() {
        if (id.isNotEmpty()) return id
        val idx = url.indexOf("://")
        if (idx < 0) return ""
        val host = url.substring(idx + 3)
        val dot = host.indexOf('.')
        if (dot < 0) return ""
        val label = host.substring(0, dot)
        return if (LABEL.matches(label)) label else ""
    }
    override fun toString() = "MuseVm(name=$name, id=$id)" // never log the token

    companion object { private val LABEL = Regex("[A-Za-z0-9-]+") }
}

data class DeviceTokens(val accessToken: String, val refreshToken: String) {
    override fun toString() = "DeviceTokens(…)"
}

/** Muse device API: VM lookup and token refresh. Port of muse_api.py. */
class MuseApi(private val http: OkHttpClient, private val root: String, private val userAgent: String = USER_AGENT) {
    class Result<T>(val value: T?, val status: Int?) // status null: no HTTP answer, worth retrying

    fun fetchVms(accessToken: String): Result<List<MuseVm>> {
        val req = Request.Builder().url(root + "/fetch_vms")
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", userAgent).get().build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return Result(emptyList(), resp.code)
                val data = Json.parseToJsonElement(resp.body!!.string()) as? JsonObject ?: return Result(emptyList(), resp.code)
                if (!data.str("error_title").isNullOrEmpty() || data["backend_error_code"].let { it != null && it.toString() != "null" && it.toString() != "\"\"" }) {
                    return Result(emptyList(), resp.code)
                }
                val list = data["vm_list"] as? JsonArray ?: return Result(emptyList(), resp.code)
                val vms = list.mapNotNull { e ->
                    val o = e as? JsonObject ?: return@mapNotNull null
                    val url = o.str("vm_ws_url").takeUnless { it.isNullOrEmpty() } ?: o.str("vm_url")
                    val tok = o.str("vm_auth_token")
                    if (url.isNullOrEmpty() || tok.isNullOrEmpty()) null
                    else MuseVm(url, tok, o.str("vm_name") ?: "", o.str("vm_id") ?: "",
                        (o["default"] as? JsonPrimitive)?.booleanOrNull ?: false)
                }
                Result(vms, resp.code)
            }
        } catch (e: IOException) { Result(emptyList(), null) } catch (e: IllegalArgumentException) { Result(emptyList(), null) }
    }

    /** Rotates the token pair. Presents only the refresh token, as the firmware does. A 401: pair again. */
    fun refresh(refreshToken: String, deviceId: String, sdkToken: String?): Result<DeviceTokens> {
        val raw = refreshToken.substringAfterLast(':')
        val body = buildJsonObject {
            put("device_id", deviceId)
            if (!sdkToken.isNullOrEmpty()) put("sdk_token", sdkToken)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url(root + "/device_token/refresh")
            .header("Authorization", "Bearer hatch_refresh:$raw")
            .header("User-Agent", userAgent).post(body).build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return Result(null, resp.code)
                var data = Json.parseToJsonElement(resp.body!!.string()) as? JsonObject
                (data?.get("payload") as? JsonObject)?.let { data = it }
                val a = data?.str("access_token"); val r = data?.str("refresh_token")
                Result(if (!a.isNullOrEmpty() && !r.isNullOrEmpty()) DeviceTokens(a, r) else null, resp.code)
            }
        } catch (e: IOException) { Result(null, null) } catch (e: IllegalArgumentException) { Result(null, null) }
    }

    companion object {
        const val USER_AGENT = "opencharm/0.1 (Android)"

        /** The VM setup named if still listed, else the account default, else the first. */
        fun selectVm(vms: List<MuseVm>, preferred: String?): MuseVm? {
            if (!preferred.isNullOrEmpty()) vms.firstOrNull { it.sessionId == preferred }?.let { return it }
            return vms.firstOrNull { it.isDefault } ?: vms.firstOrNull()
        }
    }
}
