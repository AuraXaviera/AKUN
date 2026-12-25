package id.pribadi.akun.security

import java.security.SecureRandom
import java.util.Arrays

/** Random passwords from the system's secure generator. Look-alikes such as l, I, 1, O and 0 are left out. */
object PasswordGenerator {
    const val DEFAULT_LENGTH = 20
    val LENGTHS = listOf(12, 16, 20, 32)

    private const val LOWER = "abcdefghijkmnpqrstuvwxyz"
    private const val UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val DIGITS = "23456789"
    private const val SYMBOLS = "!@#$%&*-_=+?"

    private val random = SecureRandom()

    /** The caller must zero the result. */
    fun generate(length: Int, symbols: Boolean): CharArray {
        val groups = listOfNotNull(LOWER, UPPER, DIGITS, SYMBOLS.takeIf { symbols })
        require(length >= groups.size)
        val alphabet = groups.joinToString("")
        val out = CharArray(length)
        // Drawing again until every group is present keeps all remaining passwords equally likely.
        do {
            for (i in out.indices) out[i] = alphabet[random.nextInt(alphabet.length)]
        } while (!groups.all { group -> out.any { it in group } })
        return out
    }

    fun zero(chars: CharArray) = Arrays.fill(chars, '\u0000')
}
