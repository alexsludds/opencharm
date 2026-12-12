package dev.opencharm.otp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One authenticator account (RFC 6238 TOTP). */
data class OtpAccount(
    val issuer: String,
    val name: String,
    val secret: ByteArray,
    val digits: Int = 6,
    val period: Int = 30,
    val algorithm: String = "SHA1",
) {
    val label: String get() = if (issuer.isNotBlank() && name.isNotBlank() && issuer != name) "$issuer ($name)" else issuer.ifBlank { name }

    fun code(nowMs: Long): String = Totp.code(secret, nowMs / 1000 / period, digits, algorithm)
    fun secondsLeft(nowMs: Long): Int = period - ((nowMs / 1000) % period).toInt()

    /** Back to an otpauth:// URI, for storing. */
    fun toUri(): String = "otpauth://totp/" + enc(if (issuer.isNotBlank()) "$issuer:$name" else name) +
        "?secret=" + Base32.encode(secret) + "&issuer=" + enc(issuer) + "&digits=$digits&period=$period&algorithm=$algorithm"

    override fun equals(other: Any?) = other is OtpAccount && other.toUri() == toUri()
    override fun hashCode() = toUri().hashCode()

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

object Totp {
    /** RFC 4226 HOTP over [counter]. */
    fun code(secret: ByteArray, counter: Long, digits: Int, algorithm: String = "SHA1"): String {
        val mac = Mac.getInstance("Hmac" + algorithm.uppercase())
        mac.init(SecretKeySpec(secret, "RAW"))
        val msg = ByteArray(8) { i -> (counter ushr (56 - 8 * i)).toByte() }
        val h = mac.doFinal(msg)
        val o = h[h.size - 1].toInt() and 0xf
        val bin = ((h[o].toInt() and 0x7f) shl 24) or ((h[o + 1].toInt() and 0xff) shl 16) or
            ((h[o + 2].toInt() and 0xff) shl 8) or (h[o + 3].toInt() and 0xff)
        var mod = 1L; repeat(digits) { mod *= 10 }
        return (bin % mod).toString().padStart(digits, '0')
    }
}

object Base32 {
    private const val A = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    fun decode(s: String): ByteArray {
        val clean = s.uppercase().filter { it != '=' && !it.isWhitespace() && it != '-' }
        val out = java.io.ByteArrayOutputStream()
        var buf = 0; var bits = 0
        for (ch in clean) {
            val v = A.indexOf(ch); require(v >= 0) { "not base32: $ch" }
            buf = (buf shl 5) or v; bits += 5
            if (bits >= 8) { out.write((buf ushr (bits - 8)) and 0xff); bits -= 8 }
        }
        return out.toByteArray()
    }
    fun encode(b: ByteArray): String {
        val sb = StringBuilder(); var buf = 0; var bits = 0
        for (x in b) {
            buf = (buf shl 8) or (x.toInt() and 0xff); bits += 8
            while (bits >= 5) { sb.append(A[(buf ushr (bits - 5)) and 31]); bits -= 5 }
        }
        if (bits > 0) sb.append(A[(buf shl (5 - bits)) and 31])
        return sb.toString()
    }
}

/** Reads authenticator exports: otpauth:// lines (Ente Auth plain text, most apps) or a 2FAS .2fas JSON backup. */
object OtpImport {
    fun parse(text: String): List<OtpAccount> {
        val t = text.trim()
        if (t.startsWith("{")) return parse2fas(t)
        return t.lines().map { it.trim() }.filter { it.startsWith("otpauth://totp/", ignoreCase = true) }.mapNotNull { runCatching { uri(it) }.getOrNull() }
    }

    fun uri(u: String): OtpAccount {
        val rest = u.substringAfter("otpauth://totp/", "").ifEmpty { u.substringAfter("OTPAUTH://TOTP/") }
        val label = dec(rest.substringBefore('?'))
        val q = rest.substringAfter('?', "").split('&').filter { '=' in it }.associate { dec(it.substringBefore('=')).lowercase() to dec(it.substringAfter('=')) }
        val issuer = q["issuer"] ?: label.substringBefore(':', "")
        val name = if (':' in label) label.substringAfter(':').trim() else label
        return OtpAccount(issuer.trim(), name, Base32.decode(q["secret"] ?: error("no secret")),
            q["digits"]?.toIntOrNull() ?: 6, q["period"]?.toIntOrNull() ?: 30, (q["algorithm"] ?: "SHA1").uppercase())
    }

    private fun parse2fas(json: String): List<OtpAccount> {
        val root = Json.parseToJsonElement(json).jsonObject
        require(root["servicesEncrypted"] == null || root["services"] != null) { "This 2FAS backup is password-protected; export it without a password." }
        return root["services"]?.jsonArray?.mapNotNull { e ->
            runCatching {
                val s = e.jsonObject
                val otp = s["otp"] as? JsonObject
                fun str(o: JsonObject?, k: String) = o?.get(k)?.jsonPrimitive?.contentOrNull
                if ((str(otp, "tokenType") ?: "TOTP").uppercase() != "TOTP") return@runCatching null
                OtpAccount(str(otp, "issuer") ?: str(s, "name") ?: "", str(otp, "account") ?: str(otp, "label") ?: "",
                    Base32.decode(str(s, "secret")!!), otp?.get("digits")?.jsonPrimitive?.intOrNull ?: 6,
                    otp?.get("period")?.jsonPrimitive?.intOrNull ?: 30, (str(otp, "algorithm") ?: "SHA1").uppercase())
            }.getOrNull()
        } ?: emptyList()
    }

    private fun dec(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
}

/** Finds a one-time code in a text message ("Your code is 123456", "G-123456 is your Google code"). */
object SmsCode {
    private val hint = Regex("(?i)\\b(code|verification|verify|otp|passcode|password|pin|2fa|one[- ]time|login|sign[- ]in|security)\\b")
    private val code = Regex("(?<![\\d-])(?:[A-Z]-)?(\\d{4,8}|\\d{3}[ -]\\d{3})(?![\\d])")
    fun find(text: String): String? {
        if (!hint.containsMatchIn(text)) return null
        return code.find(text)?.groupValues?.get(1)?.replace(" ", "")?.replace("-", "")
    }
}
