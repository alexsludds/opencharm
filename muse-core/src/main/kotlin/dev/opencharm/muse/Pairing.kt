package dev.opencharm.muse

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.contentOrNull
import java.security.KeyPair
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey

class PairingException(val status: String) : Exception(status)

/**
 * Device side of Muse Gadget BLE pairing, protocol v5, community mode
 * (pairing_auth "none", policy confirm_app). Port of musegadget/pairing.py;
 * the transcript, key schedule and records match byte for byte.
 *
 * Community pairing hides setup secrets from passive listeners. It does not
 * authenticate the peer, so it can't stop an active man in the middle.
 */
class PairingSession(
    private val nodeId: String,
    private val deviceId: String,
    private val mac: String,
    firmwareVersion: String,
    private val sdkToken: String? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val generateKey: () -> KeyPair = { P256.generate() },
    private val randomBytes: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } },
) {
    enum class State { IDLE, WAIT_CLIENT_FINISHED, READY, PROVISIONING }

    private val firmwareVersion = firmwareVersion.ifEmpty { "unknown" }
    private val lock = Any()
    private var generation = 0
    private var state = State.IDLE
    private var deadline = 0L
    private var rxKey: ByteArray? = null
    private var txKey: ByteArray? = null
    private var sessionIdB64 = ""
    private var rxCounter = 0L
    private var txCounter = 0L

    init { synchronized(lock) { resetLocked() } }

    fun deviceInfo(): JsonObject = buildJsonObject {
        put("device_id", deviceId); put("mac", mac); put("model", MODEL)
        put("pairing_protocol", VERSION); put("pairing_auth", AUTH_COMMUNITY)
        put("pairing_auth_epoch", 0); put("pairing_policy", POLICY_APP)
    }

    val currentState: State get() = synchronized(lock) { expireLocked(); state }
    val confirmed: Boolean get() = currentState.let { it == State.READY || it == State.PROVISIONING }
    fun isCurrent(gen: Int) = synchronized(lock) { gen != 0 && gen == generation }
    fun reset() = synchronized(lock) { resetLocked() }

    fun handleHello(message: JsonObject): JsonObject {
        val v = message["version"] as? JsonPrimitive
        val versionOk = v != null && !v.isString && v.booleanOrNull == null && v.doubleOrNull == VERSION.toDouble()
        if (!versionOk || message.str("pairing_auth") != AUTH_COMMUNITY || message.str("pairing_policy") != POLICY_APP) {
            throw PairingException(ERROR_INVALID_HELLO)
        }
        synchronized(lock) {
            resetLocked()
            val mobilePub: ByteArray
            val mobileNonce: ByteArray
            val peer: ECPublicKey
            try {
                mobilePub = B64Url.decode(message.str("mobile_pub"))
                mobileNonce = B64Url.decode(message.str("mobile_nonce"))
                require(mobilePub.size == 65 && mobilePub[0].toInt() == 4 && mobileNonce.size == 16)
                peer = P256.decodePoint(mobilePub)
            } catch (e: IllegalArgumentException) {
                resetLocked(); throw PairingException(ERROR_INVALID_HELLO)
            } catch (e: java.security.GeneralSecurityException) {
                resetLocked(); throw PairingException(ERROR_INVALID_HELLO)
            }
            val deviceKey = generateKey()
            val devicePub = P256.encodePoint(deviceKey.public as ECPublicKey)
            val deviceNonce = randomBytes(16)
            val transcript = buildTranscript(
                deviceId, nodeId, mac, firmwareVersion,
                B64Url.encode(mobilePub), B64Url.encode(devicePub),
                B64Url.encode(mobileNonce), B64Url.encode(deviceNonce),
            )
            val transcriptHash = Crypto.sha256(transcript.toByteArray())
            val ecdh = P256.ecdh(deviceKey.private, peer)
            val keys = deriveSessionKeys(ecdh, mobileNonce, deviceNonce, transcriptHash)
            rxKey = keys.mobileTx
            txKey = keys.mobileRx
            sessionIdB64 = B64Url.encode(keys.sessionId)
            rxCounter = 0; txCounter = 0
            state = State.WAIT_CLIENT_FINISHED
            deadline = clock() + CLIENT_FINISHED_TIMEOUT_MS
            return buildJsonObject {
                put("type", "pairing_ready"); put("version", VERSION)
                put("device_id", deviceId); put("node_id", nodeId); put("mac", mac)
                put("model", MODEL); put("firmware_version", firmwareVersion)
                put("pairing_auth", AUTH_COMMUNITY); put("pairing_auth_epoch", 0)
                put("pairing_policy", POLICY_APP)
                put("device_pub", B64Url.encode(devicePub))
                put("device_nonce", B64Url.encode(deviceNonce))
                put("transcript_hash", B64Url.encode(transcriptHash))
                put("session_id", sessionIdB64)
            }
        }
    }

    /** Opens one mobile-to-device record. Any failure clears the session. */
    fun decrypt(envelope: JsonObject): String = synchronized(lock) {
        if (expireLocked() || state == State.IDLE) { resetLocked(); throw PairingException(ERROR_DECRYPT) }
        try {
            require(envelope.str("session_id") == sessionIdB64)
            val counter = parseCounter(envelope.str("counter"))
            require(counter == rxCounter)
            val ct = B64Url.decode(envelope.str("ciphertext"), 16384)
            val tag = B64Url.decode(envelope.str("tag"))
            require(tag.size == 16)
            val plain = Crypto.aesGcmDecrypt(rxKey!!, recordNonce(TO_DEVICE, counter), ct + tag, recordAad(sessionIdB64, TO_DEVICE, counter))
            val text = java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(plain)).toString()
            rxCounter++
            text
        } catch (e: Exception) {
            resetLocked(); throw PairingException(ERROR_DECRYPT)
        }
    }

    /** Confirms the session: the first record must be exactly {"action":"pairing_client_finished"}. */
    fun handleClientFinished(command: JsonObject): Int = synchronized(lock) {
        val ok = command.size == 1 && command.str("action") == "pairing_client_finished" &&
            (command["action"] as? JsonPrimitive)?.isString == true &&
            !expireLocked() && state == State.WAIT_CLIENT_FINISHED && rxCounter == 1L
        if (!ok) { resetLocked(); return 0 }
        generation++
        state = State.READY
        deadline = clock() + CONFIRMED_TIMEOUT_MS
        generation
    }

    fun markProvisioning(): Int = synchronized(lock) {
        if (!expireLocked() && state == State.READY) {
            generation++; state = State.PROVISIONING; deadline = clock() + PROVISIONING_TIMEOUT_MS
        }
        if (state == State.PROVISIONING) generation else 0
    }

    fun extendProvisioning(gen: Int): Boolean = synchronized(lock) {
        provisioningLocked(gen).also { if (it) deadline = clock() + PROVISIONING_TIMEOUT_MS }
    }

    fun commitProvisioning(gen: Int, commit: () -> Boolean): Boolean = synchronized(lock) { provisioningLocked(gen) && commit() }

    fun encryptJson(plaintext: String, gen: Int = 0): JsonObject? = synchronized(lock) {
        if ((gen != 0 && gen != generation) || expireLocked() || state == State.IDLE) return null
        val counter = txCounter
        val sealed = Crypto.aesGcmEncrypt(txKey!!, recordNonce(FROM_DEVICE, counter), plaintext.toByteArray(), recordAad(sessionIdB64, FROM_DEVICE, counter))
        txCounter++
        buildJsonObject {
            put("type", "pairing_encrypted"); put("session_id", sessionIdB64)
            put("counter", counter.toString())
            put("ciphertext", B64Url.encode(sealed.copyOfRange(0, sealed.size - 16)))
            put("tag", B64Url.encode(sealed.copyOfRange(sealed.size - 16, sealed.size)))
        }
    }

    fun encryptStatus(status: String, gen: Int = 0): JsonObject? {
        val msg = buildJsonObject {
            put("type", "status"); put("status", status)
            if (!sdkToken.isNullOrEmpty() && status == "pairing_confirmed") put("sdk_token", sdkToken)
        }
        return encryptJson(Json.encodeToString(JsonObject.serializer(), msg), gen)
    }

    private fun provisioningLocked(gen: Int) = gen != 0 && gen == generation && !expireLocked() && state == State.PROVISIONING
    private fun resetLocked() { generation++; clearLocked() }
    private fun clearLocked() {
        state = State.IDLE; deadline = 0; rxKey = null; txKey = null; sessionIdB64 = ""; rxCounter = 0; txCounter = 0
    }
    private fun expireLocked(): Boolean {
        if (state == State.IDLE || clock() <= deadline) return false
        clearLocked(); return true
    }

    data class SessionKeys(val mobileTx: ByteArray, val mobileRx: ByteArray, val sessionId: ByteArray)

    companion object {
        const val VERSION = 5
        const val MODEL = "hatch_link"
        const val SUITE = "p256-hkdf-sha256-aes-gcm-v1"
        const val POLICY_APP = "confirm_app"
        const val AUTH_COMMUNITY = "none"
        const val RECORD_LABEL = "hatch-link ble setup v1"
        const val ERROR_INVALID_HELLO = "error_pairing_invalid_hello"
        const val ERROR_DECRYPT = "error_pairing_decrypt"
        const val CLIENT_FINISHED_TIMEOUT_MS = 60_000L
        const val CONFIRMED_TIMEOUT_MS = 120_000L
        const val PROVISIONING_TIMEOUT_MS = 120_000L
        private const val TO_DEVICE = 0
        private const val FROM_DEVICE = 1
        private val DECIMAL = Regex("[0-9]+")

        fun buildTranscript(
            deviceId: String, nodeId: String, mac: String, firmwareVersion: String,
            mobilePub: String, devicePub: String, mobileNonce: String, deviceNonce: String,
        ): String {
            require(listOf(deviceId, nodeId, mac, firmwareVersion, mobilePub, devicePub, mobileNonce, deviceNonce).all { it.isNotEmpty() })
            return listOf(
                "hatch-link-pairing-v$VERSION", "version=$VERSION",
                "initiator_role=mobile", "responder_role=link",
                "device_id=$deviceId", "node_id=$nodeId", "mac=$mac", "model=$MODEL",
                "firmware_version=$firmwareVersion", "selected_cipher_suite=$SUITE",
                "pairing_auth=$AUTH_COMMUNITY", "pairing_auth_epoch=0",
                "pairing_policy=$POLICY_APP", "confirm_timeout_seconds=0",
                "mobile_pub=$mobilePub", "device_pub=$devicePub",
                "mobile_nonce=$mobileNonce", "device_nonce=$deviceNonce",
            ).joinToString("\n")
        }

        fun deriveSessionKeys(ecdh: ByteArray, mobileNonce: ByteArray, deviceNonce: ByteArray, transcriptHash: ByteArray): SessionKeys {
            val salt = Crypto.sha256(mobileNonce, deviceNonce, transcriptHash)
            val secret = Crypto.hkdfExpand(Crypto.hkdfExtract(salt, ecdh), RECORD_LABEL.toByteArray(), 32)
            return SessionKeys(
                Crypto.hkdfExpand(secret, "mobile->device".toByteArray(), 32),
                Crypto.hkdfExpand(secret, "device->mobile".toByteArray(), 32),
                Crypto.sha256("hatch-link session id v1".toByteArray(), transcriptHash, ecdh).copyOf(16),
            )
        }

        fun recordNonce(direction: Int, counter: Long): ByteArray =
            byteArrayOf(direction.toByte(), 0, 0, 0) + java.nio.ByteBuffer.allocate(8).putLong(counter).array()

        fun recordAad(sessionIdB64: String, direction: Int, counter: Long): ByteArray =
            "$RECORD_LABEL|$sessionIdB64|${if (direction == TO_DEVICE) "m2d" else "d2m"}|${java.lang.Long.toUnsignedString(counter)}".toByteArray()

        fun parseCounter(text: String?): Long {
            require(text != null && DECIMAL.matches(text))
            val v = java.math.BigInteger(text)
            require(v.bitLength() <= 63) { "counter overflow" }
            return v.toLong()
        }
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
