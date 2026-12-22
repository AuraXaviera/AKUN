package id.pribadi.akun.core

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.util.Arrays

/**
 * Short-lived AutoCloseable wrapper around secret bytes returned in binary envelope
 * `[0x00][secret bytes]` from `nativeRevealSecret` and `nativeExportDekForBio`.
 * Avoids JVM immutable String heap pinning and zeroes backing memory on close().
 */
class SecretBuffer private constructor(
    private val backing: ByteArray
) : AutoCloseable {

    @Volatile
    private var closed = false
    private var decodedChars: CharArray? = null

    fun bytes(): ByteArray {
        checkOpen()
        return backing
    }

    fun asCharSequence(): CharSequence {
        checkOpen()
        val chars = decodedChars ?: run {
            val cb: CharBuffer = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(backing))
            val arr = CharArray(cb.remaining())
            cb.get(arr)
            Arrays.fill(cb.array(), '\u0000')
            decodedChars = arr
            arr
        }
        return CharBuffer.wrap(chars)
    }

    val isClosed: Boolean
        get() = closed

    private fun checkOpen() {
        if (closed) {
            throw IllegalStateException("SecretBuffer has already been closed and zeroed.")
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            Arrays.fill(backing, 0.toByte())
            decodedChars?.let { Arrays.fill(it, '\u0000') }
            decodedChars = null
        }
    }

    companion object {
        const val TAG_OK: Byte = 0x00
        const val TAG_ERR: Byte = 0x01

        fun fromBinaryEnvelope(envelope: ByteArray): Result<SecretBuffer> {
            return try {
                if (envelope.isEmpty()) {
                    return Result.failure(IllegalStateException("Empty binary secret envelope."))
                }
                when (envelope[0]) {
                    TAG_OK -> {
                        val payload = envelope.copyOfRange(1, envelope.size)
                        Arrays.fill(envelope, 0.toByte())
                        Result.success(SecretBuffer(payload))
                    }
                    TAG_ERR -> {
                        val errText = String(envelope, 1, envelope.size - 1, StandardCharsets.UTF_8)
                        val msg = try {
                            JSONObject(errText).optJSONObject("error")?.optString("message")
                                ?: "Failed to read secret."
                        } catch (_: Exception) {
                            "Failed to read secret."
                        }
                        Result.failure(IllegalStateException(msg))
                    }
                    else -> Result.failure(IllegalStateException("Unknown binary secret envelope tag."))
                }
            } finally {
                Arrays.fill(envelope, 0.toByte())
            }
        }

        /** Number of characters in UTF-8 [bytes], counted without creating a String. */
        fun charCount(bytes: ByteArray): Int = bytes.count { (it.toInt() and 0xC0) != 0x80 }

        /**
         * Reads an EditText Editable char-by-char into a UTF-8 ByteArray without calling `.toString()`,
         * then immediately clears the Editable. Caller MUST zero the returned ByteArray in `finally`.
         */
        fun extractAndClearEditable(editable: android.text.Editable?): ByteArray {
            if (editable == null || editable.isEmpty()) return ByteArray(0)
            val len = editable.length
            val chars = CharArray(len)
            try {
                editable.getChars(0, len, chars, 0)
                editable.clear()
                val bb = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars))
                val out = ByteArray(bb.remaining())
                bb.get(out)
                if (bb.hasArray()) Arrays.fill(bb.array(), 0.toByte())
                return out
            } finally {
                Arrays.fill(chars, '\u0000')
            }
        }
    }
}
