package id.pribadi.akun.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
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

    @Synchronized
    fun readDecryptedPeersJson(): String {
        if (!peersFile.exists() || peersFile.length() <= 12L) {
            return ""
        }
        return try {
            val raw = peersFile.readBytes()
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            }
            val plain = cipher.doFinal(ct)
            String(plain, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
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
        if (peersFile.exists()) peersFile.delete()
        tmp.renameTo(peersFile)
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

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) {
            (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        }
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
