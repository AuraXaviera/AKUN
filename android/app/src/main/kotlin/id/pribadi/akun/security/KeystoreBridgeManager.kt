package id.pribadi.akun.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Owns non-auth-gated Android Keystore AES-256-GCM key (`akun_bridge_peers_key`)
 * encrypting `bridge_peers.bin` so PC peers can be verified via HMAC even when vault.akun is locked.
 */
class KeystoreBridgeManager(context: Context) {

    private val vaultDir: File = File(context.filesDir, "akun")
    private val peersFile: File = File(vaultDir, PEERS_FILE)

    /**
     * Returns "" when no PC is paired. Throws when the Keystore is only temporarily unavailable:
     * treating that as "no peers" would let the next write erase every pairing.
     */
    @Synchronized
    fun readDecryptedPeersJson(): String {
        if (!peersFile.exists()) return ""
        val raw = peersFile.readBytes()
        val key = existingKey()
        if (raw.size <= 12 || key == null) {
            setAsideUnreadableFile()
            return ""
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
            }
            String(cipher.doFinal(raw, 12, raw.size - 12), StandardCharsets.UTF_8)
        } catch (_: AEADBadTagException) {
            setAsideUnreadableFile()
            ""
        } catch (_: KeyPermanentlyInvalidatedException) {
            setAsideUnreadableFile()
            ""
        }
    }

    /** This file can never be decrypted again, so keep it out of the way and allow new pairings. */
    private fun setAsideUnreadableFile() {
        peersFile.renameTo(File(vaultDir, "$PEERS_FILE.unreadable"))
    }

    @Synchronized
    fun writeEncryptedPeersJson(peersJson: String) {
        vaultDir.mkdirs()
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        }
        val iv = cipher.iv
        val ct = cipher.doFinal(peersJson.toByteArray(StandardCharsets.UTF_8))

        val tmp = File(vaultDir, "$PEERS_FILE.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(iv)
            fos.write(ct)
            fos.fd.sync()
        }
        if (!tmp.renameTo(peersFile)) throw IOException("Could not replace $PEERS_FILE")
    }

    @Synchronized
    fun wipePeers() {
        if (peersFile.exists()) peersFile.delete()
        try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        } catch (_: Exception) {
        }
    }

    private fun existingKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "akun_bridge_peers_key"
        private const val PEERS_FILE = "bridge_peers.bin"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
