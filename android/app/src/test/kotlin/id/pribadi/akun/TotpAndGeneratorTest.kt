package id.pribadi.akun

import id.pribadi.akun.security.PasswordGenerator
import id.pribadi.akun.security.Totp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TotpAndGeneratorTest {

    private fun base32(ascii: String): String {
        val bits = ascii.toByteArray().joinToString("") { it.toInt().toString(2).padStart(8, '0') }
        return bits.chunked(5).joinToString("") {
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"[it.padEnd(5, '0').toInt(2)].toString()
        }
    }

    private fun code(algorithm: String, keyLength: Int, utcSec: Long): String {
        val key = base32("1234567890".repeat(7).take(keyLength))
        return Totp.parse("otpauth://totp/Test:me?secret=$key&algorithm=$algorithm&digits=8&period=30")!!
            .codeAt(utcSec * 1000)
    }

    /** Test vectors from RFC 6238, appendix B. */
    @Test
    fun matchesTheStandard() {
        assertEquals("94287082", code("SHA1", 20, 59))
        assertEquals("07081804", code("SHA1", 20, 1111111109))
        assertEquals("69279037", code("SHA1", 20, 2000000000))
        assertEquals("65353130", code("SHA1", 20, 20000000000))
        assertEquals("46119246", code("SHA256", 32, 59))
        assertEquals("90698825", code("SHA256", 32, 2000000000))
        assertEquals("90693936", code("SHA512", 64, 59))
        assertEquals("38618901", code("SHA512", 64, 2000000000))
    }

    @Test
    fun readsKeysTheWayWebsitesWriteThem() {
        val key = base32("12345678901234567890")
        val spaced = key.lowercase().chunked(4).joinToString(" ")
        assertEquals("287082", Totp.parse(key)!!.codeAt(59_000))
        assertEquals("287082", Totp.parse(" $spaced== ")!!.codeAt(59_000))
        assertEquals("287082", Totp.parse("otpauth://totp/A%3Ab?issuer=A&secret=$key")!!.codeAt(59_000))
        assertEquals(1, Totp.parse(key)!!.secondsLeft(59_000))
        assertEquals(30, Totp.parse(key)!!.secondsLeft(60_000))
    }

    @Test
    fun refusesWhatItCannotUse() {
        listOf(
            "", "A", "not a key!", "123456", "steam://ABCDEFGH", "otpauth://hotp/A?secret=ABCDEFGH&counter=1",
            "otpauth://totp/A", "otpauth://totp/A?secret=ABCDEFGH&digits=99", "otpauth://totp/A?secret=ABCDEFGH&digits=x",
            "otpauth://totp/A?secret=ABCDEFGH&period=0", "otpauth://totp/A?secret=ABCDEFGH&algorithm=MD5",
            "otpauth://totp/A?secret=%zz"
        ).forEach { assertNull(it, Totp.parse(it)) }
    }

    @Test
    fun passwordsHaveEveryKindOfCharacterAndNoLookAlikes() {
        val seen = HashSet<String>()
        for (length in PasswordGenerator.LENGTHS) {
            repeat(300) { n ->
                val symbols = n % 2 == 0
                val p = String(PasswordGenerator.generate(length, symbols))
                assertEquals(length, p.length)
                assertTrue(p.any { it.isLowerCase() } && p.any { it.isUpperCase() } && p.any { it.isDigit() })
                assertEquals(symbols, p.any { !it.isLetterOrDigit() })
                assertFalse(p.any { it in "lI1O0" })
                assertTrue("never repeats", seen.add(p))
            }
        }
    }
}
