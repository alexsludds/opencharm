package dev.opencharm.muse.noise

import com.google.crypto.tink.subtle.X25519
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class NoiseProtocolException(msg: String, cause: Throwable? = null) : RuntimeException(msg, cause)

/** Noise_XX_25519_AESGCM_SHA256, initiator side (and a test responder). Port of noise/noise_xx.py. */
class CipherState {
    private var key: SecretKeySpec? = null
    private var nonce = 0L
    private var poisoned = false

    fun initializeKey(k: ByteArray) {
        check(!poisoned) { "CipherState: poisoned after prior failure" }
        if (k.size != 32) throw NoiseProtocolException("CipherState: AES-GCM key must be 32 bytes")
        key = SecretKeySpec(k, "AES"); nonce = 0
    }

    val hasKey get() = key != null

    @Synchronized fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray = run(Cipher.ENCRYPT_MODE, ad, plaintext)
    @Synchronized fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray = run(Cipher.DECRYPT_MODE, ad, ciphertext)

    private fun run(mode: Int, ad: ByteArray, input: ByteArray): ByteArray {
        if (poisoned) throw NoiseProtocolException("CipherState: poisoned after prior failure")
        val k = key ?: return input
        if (nonce >= MAX_SAFE_NONCE) { poisoned = true; throw NoiseProtocolException("CipherState: nonce exhausted") }
        val n = nonce++
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(mode, k, GCMParameterSpec(128, nonceIv(n)))
            if (ad.isNotEmpty()) c.updateAAD(ad)
            return c.doFinal(input)
        } catch (e: AEADBadTagException) {
            poisoned = true; throw NoiseProtocolException("CipherState: decrypt failed", e)
        } catch (e: Exception) {
            poisoned = true; throw e
        }
    }

    companion object {
        const val MAX_SAFE_NONCE = (1L shl 53) - 1
        fun nonceIv(n: Long): ByteArray = ByteArray(4) + java.nio.ByteBuffer.allocate(8).putLong(n).array()
    }
}

/** An X25519 key pair; [generate] is replaceable so tests can pin keys. */
class X25519KeyPair(val privateKey: ByteArray) {
    val publicKey: ByteArray = X25519.publicFromPrivate(privateKey)
    companion object {
        fun generate() = X25519KeyPair(X25519.generatePrivateKey())
    }
}

internal object Noise {
    val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256".toByteArray()
    const val DH_LEN = 32
    const val TAG_LEN = 16
    const val MIN_MSG2_LEN = DH_LEN + (DH_LEN + TAG_LEN) + TAG_LEN
    const val MIN_MSG3_LEN = DH_LEN + TAG_LEN + TAG_LEN

    private val LOW_ORDER = listOf(
        ByteArray(32),
        byteArrayOf(1) + ByteArray(31),
        hex("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800"),
        hex("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157"),
        hex("ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
        hex("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
        hex("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
    )

    fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun dh(priv: ByteArray, pub: ByteArray): ByteArray {
        if (pub.size != DH_LEN) throw NoiseProtocolException("x25519: invalid public key length")
        if (LOW_ORDER.any { MessageDigest.isEqual(it, pub) }) throw NoiseProtocolException("x25519: rejected low-order public key")
        val shared = try { X25519.computeSharedSecret(priv, pub) } catch (e: Exception) {
            throw NoiseProtocolException("x25519: DH failed", e)
        }
        if (MessageDigest.isEqual(shared, ByteArray(32))) throw NoiseProtocolException("x25519: DH produced all-zeros output")
        return shared
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    fun hkdf(ck: ByteArray, ikm: ByteArray, n: Int): List<ByteArray> {
        val temp = hmac(ck, ikm)
        val o1 = hmac(temp, byteArrayOf(1))
        val o2 = hmac(temp, o1 + byteArrayOf(2))
        if (n == 2) return listOf(o1, o2)
        return listOf(o1, o2, hmac(temp, o2 + byteArrayOf(3)))
    }
}

internal class SymmetricState {
    var ck = ByteArray(32); private set
    var h = ByteArray(32); private set
    private var cipher = CipherState()

    fun initialize() {
        h = Noise.PROTOCOL_NAME.copyOf(32); ck = h.copyOf(); mixHash(ByteArray(0))
    }
    fun mixHash(data: ByteArray) { h = MessageDigest.getInstance("SHA-256").run { update(h); update(data); digest() } }
    fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = Noise.hkdf(ck, ikm, 2)
        ck = newCk; cipher = CipherState().apply { initializeKey(tempK) }
    }
    fun encryptAndHash(p: ByteArray) = cipher.encryptWithAd(h, p).also { mixHash(it) }
    fun decryptAndHash(c: ByteArray) = cipher.decryptWithAd(h, c).also { mixHash(c) }
    fun split(): Pair<CipherState, CipherState> {
        val (k1, k2) = Noise.hkdf(ck, ByteArray(0), 2)
        ck = ByteArray(32); h = ByteArray(32)
        return CipherState().apply { initializeKey(k1) } to CipherState().apply { initializeKey(k2) }
    }
}

class NoiseXXInitiator(private val newKeyPair: () -> X25519KeyPair = X25519KeyPair::generate) {
    private enum class Phase { CREATED, MSG1_SENT, MSG2_READ, MSG3_SENT, SPLIT, DEAD }
    private val ss = SymmetricState().apply { initialize() }
    private var e: X25519KeyPair? = null
    private var re: ByteArray? = null
    private var rs: ByteArray? = null
    private var phase = Phase.CREATED

    val handshakeHash: ByteArray get() = ss.h.copyOf()
    val remoteStaticKey: ByteArray? get() = rs?.copyOf()

    private fun require(p: Phase, method: String) {
        if (phase == Phase.DEAD) throw NoiseProtocolException("NoiseXX: $method called on dead handshake")
        if (phase != p) throw NoiseProtocolException("NoiseXX: $method called in wrong phase")
    }

    private inline fun <T> guarded(block: () -> T): T = try { block() } catch (t: Throwable) { phase = Phase.DEAD; throw t }

    fun writeMessage1(): ByteArray { require(Phase.CREATED, "writeMessage1"); return guarded {
        val kp = newKeyPair().also { e = it }
        ss.mixHash(kp.publicKey)
        ss.encryptAndHash(ByteArray(0))
        phase = Phase.MSG1_SENT
        kp.publicKey
    } }

    fun readMessage2(msg: ByteArray): ByteArray {
        require(Phase.MSG1_SENT, "readMessage2")
        if (msg.size < Noise.MIN_MSG2_LEN) { phase = Phase.DEAD; throw NoiseProtocolException("NoiseXX: message 2 too short") }
        return guarded {
            val reKey = msg.copyOfRange(0, 32).also { re = it }
            ss.mixHash(reKey)
            ss.mixKey(Noise.dh(e!!.privateKey, reKey))
            val rsKey = ss.decryptAndHash(msg.copyOfRange(32, 32 + 48)).also { rs = it }
            ss.mixKey(Noise.dh(e!!.privateKey, rsKey))
            val payload = ss.decryptAndHash(msg.copyOfRange(80, msg.size))
            phase = Phase.MSG2_READ
            payload
        }
    }

    fun writeMessage3(): ByteArray { require(Phase.MSG2_READ, "writeMessage3"); return guarded {
        // The reference uses a fresh static key per connection; the VM authenticates the bearer token instead.
        val s = newKeyPair()
        val encS = ss.encryptAndHash(s.publicKey)
        ss.mixKey(Noise.dh(s.privateKey, re!!))
        val encPayload = ss.encryptAndHash(ByteArray(0))
        phase = Phase.MSG3_SENT
        encS + encPayload
    } }

    /** Returns (send, receive). */
    fun split(): Pair<CipherState, CipherState> {
        require(Phase.MSG3_SENT, "split"); phase = Phase.SPLIT
        e = null; re = null
        return ss.split()
    }
}

/** Responder, for tests and a local fake VM. */
class NoiseXXResponder(private val payload: ByteArray = ByteArray(0), private val newKeyPair: () -> X25519KeyPair = X25519KeyPair::generate) {
    private val ss = SymmetricState().apply { initialize() }
    private var e: X25519KeyPair? = null

    fun readMessage1WriteMessage2(msg1: ByteArray): ByteArray {
        if (msg1.size < 32) throw NoiseProtocolException("NoiseXX: message 1 too short")
        val re = msg1.copyOfRange(0, 32)
        ss.mixHash(re)
        ss.decryptAndHash(msg1.copyOfRange(32, msg1.size))
        val ek = newKeyPair().also { e = it }
        ss.mixHash(ek.publicKey)
        ss.mixKey(Noise.dh(ek.privateKey, re))
        val s = newKeyPair()
        val encS = ss.encryptAndHash(s.publicKey)
        ss.mixKey(Noise.dh(s.privateKey, re))
        return ek.publicKey + encS + ss.encryptAndHash(payload)
    }

    fun readMessage3(msg3: ByteArray) {
        if (msg3.size < Noise.MIN_MSG3_LEN) throw NoiseProtocolException("NoiseXX: message 3 too short")
        val rs = ss.decryptAndHash(msg3.copyOfRange(0, 48))
        ss.mixKey(Noise.dh(e!!.privateKey, rs))
        ss.decryptAndHash(msg3.copyOfRange(48, msg3.size))
    }

    /** Returns (send, receive) from the responder's side. */
    fun split(): Pair<CipherState, CipherState> = ss.split().let { (c1, c2) -> c2 to c1 }
}
