package dev.opencharm.muse

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Executors

/** Credentials the Muse app sends in provision_v2. */
data class Credentials(
    val accessToken: String, val refreshToken: String, val username: String,
    val apiUrl: String, val apiUrlV2: String, val noiseHost: String, val preferredVmId: String = "",
) { override fun toString() = "Credentials(user=$username)" }

class ProvisionFailed(val status: String) : Exception(status)

/**
 * BLE setup commands behind the GATT characteristics. Independent of the
 * Bluetooth stack: the transport hands in writes and sends framed
 * notifications. Port of musegadget/ble_setup.py.
 */
class SetupController(
    private val pairing: PairingSession,
    private val identity: Identity,
    private val version: String,
    private val transport: Transport,
    private val network: Network,
    /** Verifies and saves; runs [commit] with the save. Throws [ProvisionFailed]. */
    private val provision: (Credentials, commit: (save: () -> Boolean) -> Boolean) -> Unit,
    private val onComplete: () -> Unit = {},
) {
    interface Transport {
        fun sendPackets(packets: List<ByteArray>)
        fun mtu(): Int
        fun disconnect(delayMs: Long)
    }
    interface Network {
        fun isOnline(): Boolean
        /** The connected Wi-Fi network's name as Android reports it (it may be quoted), or null when not on Wi-Fi. */
        fun wifiSsid(): String? = null
        /**
         * The one "network" offered in a scan when already online, marked open so the app skips the password.
         * It carries the real Wi-Fi name: the Muse app fails at this step when given a made-up one
         * (facebookincubator/muse-gadget-sdk#79).
         */
        fun currentConnectionEntry(): JsonObject = buildJsonObject {
            put("ssid", cleanSsid(wifiSsid()) ?: CURRENT_CONNECTION_LABEL); put("rssi", -40); put("secure", false)
        }
    }

    private val assembler = ChunkAssembler()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ble-setup").apply { isDaemon = true } }
    private val txLock = Any()
    private val stateLock = Any()
    private var plaintextBlocked = false
    private var provisioning = false

    fun onWrite(packet: ByteArray) {
        val message = assembler.feed(packet) ?: return
        worker.execute { try { handleMessage(message, false) } catch (_: Exception) {} }
    }

    fun onDisconnect() {
        assembler.reset()
        synchronized(stateLock) { plaintextBlocked = false }
        pairing.reset()
    }

    fun stop() = worker.shutdownNow()

    fun handleMessage(raw: ByteArray, decrypted: Boolean) {
        val command = try { Json.parseToJsonElement(raw.decodeToString(throwOnInvalidSequence = true)) as? JsonObject } catch (e: Exception) { null }
        if (command == null) { sendStatus("error_invalid_command"); return }
        val action = command.str("action") ?: ""
        val blocked = synchronized(stateLock) { plaintextBlocked }
        when {
            !decrypted && action == "pairing_client_hello" -> handleHello(command)
            !decrypted && action == "pairing_encrypted" -> handleRecord(command)
            action == "get_device_info" -> sendJson(deviceInfo())
            !decrypted && blocked -> {}
            !decrypted && action in SENSITIVE -> sendStatus("error_encryption_required")
            decrypted && action == "pairing_client_finished" -> handleClientFinished(command)
            decrypted && action in SENSITIVE && !pairing.confirmed -> sendStatus("error_pairing_confirm_required")
            decrypted && action == "wifi_scan" -> sendEncryptedJson(buildJsonObject {
                put("type", "wifi_scan_result")
                put("networks", buildJsonArray { if (network.isOnline()) add(network.currentConnectionEntry()) })
            })
            decrypted && action == "provision_v2" -> handleProvision(command)
            else -> sendStatus("error_unknown_action")
        }
    }

    fun deviceInfo(): JsonObject = JsonObject(
        mapOf("type" to JsonPrimitive("device_info"), "node_id" to JsonPrimitive(identity.setupNodeId), "version" to JsonPrimitive(version)) +
            pairing.deviceInfo() + mapOf("build_sha" to JsonPrimitive(""), "network_ready" to JsonPrimitive(network.isOnline())),
    )

    private fun handleHello(command: JsonObject) {
        val ready = try { pairing.handleHello(command) } catch (e: PairingException) { sendStatus(e.status); return }
        synchronized(stateLock) { plaintextBlocked = true }
        sendJson(ready)
    }

    private fun handleRecord(envelope: JsonObject) {
        val plain = try { pairing.decrypt(envelope) } catch (e: PairingException) {
            sendStatus(e.status); transport.disconnect(300); return
        }
        handleMessage(plain.toByteArray(), true)
    }

    private fun handleClientFinished(command: JsonObject) {
        val gen = pairing.handleClientFinished(command)
        if (gen == 0) { sendStatus("error_pairing_decrypt"); transport.disconnect(300); return }
        sendStatus("pairing_confirmed", gen)
    }

    private fun handleProvision(command: JsonObject) {
        fun text(k: String) = command.str(k) ?: ""
        val ssidOk = (command["ssid"] as? JsonPrimitive)?.isString == true && (command["password"] as? JsonPrimitive)?.isString == true
        if (!ssidOk || text("access_token").isEmpty() || text("refresh_token").isEmpty() || text("token_type") != "device") {
            sendStatus("error_missing_credentials"); return
        }
        if (!(ServerHosts.apiAllowed(text("api_url")) && ServerHosts.apiAllowed(text("api_url_v2")) && ServerHosts.noiseAllowed(text("noise_host")))) {
            sendStatus("error_invalid_host"); return
        }
        var gen = 0
        val refusal = synchronized(stateLock) {
            if (provisioning) "error_operation_in_progress"
            else {
                gen = pairing.markProvisioning()
                provisioning = gen != 0
                if (gen != 0) null else "error_pairing_confirm_required"
            }
        }
        if (refusal != null) { sendStatus(refusal); return }
        val vm = text("preferred_vm_id").takeIf { it.length in 1..64 && it.all { c -> c in '!'..'~' } } ?: ""
        val creds = Credentials(text("access_token"), text("refresh_token"), text("username"), text("api_url"), text("api_url_v2"), text("noise_host"), vm)
        Thread({ runProvision(creds, gen) }, "provision").apply { isDaemon = true }.start()
    }

    private fun runProvision(creds: Credentials, gen: Int) {
        try {
            sendStatus("wifi_connecting", gen)
            if (!network.isOnline()) { pairing.extendProvisioning(gen); sendStatus("wifi_failed", gen); return }
            sendStatus("wifi_connected", gen)
            try {
                provision(creds) { save -> pairing.commitProvisioning(gen, save) }
            } catch (e: ProvisionFailed) {
                sendStatus(e.status, gen); transport.disconnect(500); return
            }
            sendStatus("auth_ok", gen)
            onComplete()
        } finally {
            synchronized(stateLock) { provisioning = false }
        }
    }

    fun sendStatus(status: String, gen: Int = 0) = synchronized(txLock) {
        val env = pairing.encryptStatus(status, gen)
        if (env != null) { sendLocked(env.toString()); return@synchronized }
        val blocked = synchronized(stateLock) { plaintextBlocked }
        if (gen != 0 || blocked || status !in PLAINTEXT_STATUSES) return@synchronized
        transport.sendPackets(listOf(status.toByteArray()))
    }

    private fun sendJson(obj: JsonObject) = synchronized(txLock) { sendLocked(obj.toString()) }
    private fun sendEncryptedJson(obj: JsonObject, gen: Int = 0) = synchronized(txLock) {
        pairing.encryptJson(obj.toString(), gen)?.let { sendLocked(it.toString()) }
    }
    private fun sendLocked(text: String) = transport.sendPackets(BleFraming.encodeChunks(text.toByteArray(), transport.mtu()))

    companion object {
        /** Offered when online without Wi-Fi (LTE); the same label as Meta's Linux SDK. */
        const val CURRENT_CONNECTION_LABEL = "Use current connection"

        /** Drops Android's quotes around an SSID; null for a blank or hidden ("<unknown ssid>") one. */
        fun cleanSsid(raw: String?): String? {
            val s = if (raw != null && raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else raw
            return s?.takeIf { it.isNotBlank() && it != "<unknown ssid>" && it != "0x" }
        }

        val SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c"
        val RX_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01"
        val TX_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c"
        private val SENSITIVE = setOf("provision", "provision_v2", "wifi_scan", "ota", "device.ota", "unpair", "set_wifi", "set_auth")
        private val PLAINTEXT_STATUSES = setOf("error_encryption_required", "error_pairing_invalid_hello", "error_pairing_unavailable", "error_pairing_decrypt")
    }
}
