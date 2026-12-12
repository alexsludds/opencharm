package dev.opencharm.otp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OtpTest {
    // RFC 6238 appendix B test vectors (8 digits).
    private val sha1 = "12345678901234567890".toByteArray()
    private val sha256 = "12345678901234567890123456789012".toByteArray()
    private val sha512 = "1234567890123456789012345678901234567890123456789012345678901234".toByteArray()

    @Test fun rfc6238() {
        val cases = listOf(59L to Triple("94287082", "46119246", "90693936"),
            1111111109L to Triple("07081804", "68084774", "25091201"),
            20000000000L to Triple("65353130", "77737706", "47863826"))
        for ((t, want) in cases) {
            assertEquals(want.first, Totp.code(sha1, t / 30, 8, "SHA1"))
            assertEquals(want.second, Totp.code(sha256, t / 30, 8, "SHA256"))
            assertEquals(want.third, Totp.code(sha512, t / 30, 8, "SHA512"))
        }
    }

    @Test fun base32RoundTrip() {
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", Base32.encode(sha1))
        assertEquals(sha1.toList(), Base32.decode("gezd gnbv gy3t qojq gezd gnbv gy3t qojq").toList())
    }

    @Test fun otpauthAndExport() {
        val a = OtpImport.uri("otpauth://totp/Example:alice%40example.com?secret=JBSWY3DPEHPK3PXP&issuer=Example&period=30")
        assertEquals("Example", a.issuer); assertEquals("alice@example.com", a.name); assertEquals(6, a.digits)
        assertEquals(a, OtpImport.uri(a.toUri()))
        val list = OtpImport.parse("junk\n" + a.toUri() + "\n\notpauth://totp/Solo?secret=GEZDGNBVGY3TQOJQ\n")
        assertEquals(2, list.size); assertEquals("Solo", list[1].label)
        val twofas = """{"services":[{"name":"GitHub","secret":"JBSWY3DPEHPK3PXP","otp":{"account":"me","issuer":"GitHub","digits":6,"period":30,"algorithm":"SHA1","tokenType":"TOTP"}}],"schemaVersion":4}"""
        assertEquals("GitHub (me)", OtpImport.parse(twofas).single().label)
    }

    @Test fun smsCodes() {
        assertEquals("123456", SmsCode.find("Your verification code is 123456. Don't share it."))
        assertEquals("482913", SmsCode.find("G-482913 is your Google verification code."))
        assertEquals("123456", SmsCode.find("Your login code: 123 456"))
        assertNull(SmsCode.find("Dinner at 7? Table for 4, booking 55512"))
    }
}
