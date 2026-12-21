package id.pribadi.akun

import id.pribadi.akun.core.SecretBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecretBufferTest {

    @Test
    fun ffi02_binaryEnvelopeUnwrapsAndZeroizesOnClose() {
        val secret = "SuperSecret#2026".toByteArray(StandardCharsets.UTF_8)
        val envelope = ByteArray(1 + secret.size)
        envelope[0] = SecretBuffer.TAG_OK
        System.arraycopy(secret, 0, envelope, 1, secret.size)

        val buf = SecretBuffer.fromBinaryEnvelope(envelope).getOrThrow()
        // Source envelope must be zeroed immediately
        assertTrue(envelope.all { it == 0.toByte() })

        val backingRef = buf.bytes()
        assertArrayEquals(secret, backingRef)
        assertEquals("SuperSecret#2026", buf.asCharSequence().toString())

        buf.close()
        assertTrue(buf.isClosed)
        assertTrue(backingRef.all { it == 0.toByte() })

        try {
            buf.bytes()
            fail("Expected IllegalStateException after close()")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun ffi03_errorTagEnvelopeReturnsFailureMessage() {
        val errJson = """{"ok":false,"error":{"code":"VAULT_LOCKED","message":"Vault is locked.","retryable":false}}"""
            .toByteArray(StandardCharsets.UTF_8)
        val envelope = ByteArray(1 + errJson.size)
        envelope[0] = SecretBuffer.TAG_ERR
        System.arraycopy(errJson, 0, envelope, 1, errJson.size)

        val res = SecretBuffer.fromBinaryEnvelope(envelope)
        assertTrue(res.isFailure)
        assertEquals("Vault is locked.", res.exceptionOrNull()?.message)
    }
}
