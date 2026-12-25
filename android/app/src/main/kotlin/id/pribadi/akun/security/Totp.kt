package id.pribadi.akun.security

import java.net.URLDecoder
import java.util.Arrays
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Time-based one-time codes (RFC 6238), worked out on the device from a stored key.
 * Accepts the plain Base32 key a website shows, or the full `otpauth://totp/` address.
 */
class Totp private constructor(
    private val key: ByteArray,
    private val algorithm: String,
    private val digits: Int,
    val periodSec: Int
) : AutoCloseable {

    fun codeAt(utcMs: Long): String {
        val step = Math.floorDiv(utcMs, periodSec * 1000L)
        val message = ByteArray(8) { i -> (step ushr (56 - 8 * i)).toByte() }
        val hash = Mac.getInstance(algorithm).run {
            init(SecretKeySpec(key, algorithm))
            doFinal(message)
        }
        val at = hash.last().toInt() and 0x0F
        val number = ((hash[at].toInt() and 0x7F) shl 24) or
            ((hash[at + 1].toInt() and 0xFF) shl 16) or
            ((hash[at + 2].toInt() and 0xFF) shl 8) or
            (hash[at + 3].toInt() and 0xFF)
        var modulus = 1
        repeat(digits) { modulus *= 10 }
        return (number % modulus).toString().padStart(digits, '0')
    }

    fun secondsLeft(utcMs: Long): Int =
        periodSec - Math.floorMod(Math.floorDiv(utcMs, 1000L), periodSec.toLong()).toInt()

    override fun close() = Arrays.fill(key, 0.toByte())

    companion object {
        private const val PREFIX = "otpauth://totp/"

        /** Returns null when [input] is not a usable TOTP key. */
        fun parse(input: CharSequence): Totp? {
            val text = input.trim().toString()
            if (!text.contains("://")) return create(text, "SHA1", 6, 30)
            if (!text.startsWith(PREFIX, ignoreCase = true)) return null
            val params = try {
                text.substringAfter('?', "").substringBefore('#').split('&')
                    .filter { '=' in it }
                    .associate {
                        it.substringBefore('=').lowercase(Locale.ROOT) to
                            URLDecoder.decode(it.substringAfter('='), "UTF-8")
                    }
            } catch (_: IllegalArgumentException) {
                return null
            }
            val digits = params["digits"].let { if (it == null) 6 else it.toIntOrNull() ?: return null }
            val period = params["period"].let { if (it == null) 30 else it.toIntOrNull() ?: return null }
            return create(params["secret"].orEmpty(), params["algorithm"] ?: "SHA1", digits, period)
        }

        private fun create(secret: String, algorithm: String, digits: Int, period: Int): Totp? {
            val mac = when (algorithm.uppercase(Locale.ROOT).replace("-", "")) {
                "SHA1" -> "HmacSHA1"
                "SHA256" -> "HmacSHA256"
                "SHA512" -> "HmacSHA512"
                else -> return null
            }
            if (digits !in 6..8 || period !in 5..300) return null
            val key = decodeBase32(secret) ?: return null
            return Totp(key, mac, digits, period)
        }

        private fun decodeBase32(text: String): ByteArray? {
            val clean = text.filterNot { it.isWhitespace() || it == '-' }.trimEnd('=')
            val out = ByteArray(clean.length * 5 / 8)
            if (out.isEmpty()) return null
            var buffer = 0
            var bits = 0
            var n = 0
            for (c in clean) {
                val value = when (c) {
                    in 'A'..'Z' -> c - 'A'
                    in 'a'..'z' -> c - 'a'
                    in '2'..'7' -> c - '2' + 26
                    else -> {
                        Arrays.fill(out, 0.toByte())
                        return null
                    }
                }
                buffer = (buffer shl 5) or value
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out[n++] = (buffer shr bits).toByte()
                    buffer = buffer and ((1 shl bits) - 1)
                }
            }
            return out
        }
    }
}
