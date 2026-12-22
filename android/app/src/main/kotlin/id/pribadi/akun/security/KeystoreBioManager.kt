package id.pribadi.akun.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class KeystoreBioManager(private val context: Context) {

    private val vaultDir: File = File(context.filesDir, "akun")
    private val wrapFile: File = File(vaultDir, BIO_WRAP_FILE)

    fun isStrongBiometricAvailable(): Boolean {
        val bm = BiometricManager.from(context)
        return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }

    fun hasEnrolledWrap(): Boolean {
        return isStrongBiometricAvailable() && wrapFile.exists() && wrapFile.length() == 60L
    }

    fun clearEnrollment() {
        try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        } catch (_: Exception) {
        }
        if (wrapFile.exists()) {
            wrapFile.delete()
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) {
            (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        }
        return generateBiometricKey()
    }

    private fun generateBiometricKey(): SecretKey {
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                kg.init(buildSpec(strongBox = true))
                return kg.generateKey()
            } catch (_: StrongBoxUnavailableException) {
                // Fall back to TEE hardware keystore
            } catch (_: ProviderException) {
            } catch (_: KeyStoreException) {
            }
        }
        kg.init(buildSpec(strongBox = false))
        return kg.generateKey()
    }

    @Suppress("DEPRECATION")
    private fun buildSpec(strongBox: Boolean): KeyGenParameterSpec {
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        return builder.build()
    }

    fun authenticateForEnroll(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        negativeText: String,
        onAuthenticated: (Cipher) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isStrongBiometricAvailable()) {
            onError("Strong biometric authentication is not available on this device.")
            return
        }
        clearEnrollment()
        val cipher = try {
            val key = generateBiometricKey()
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, key)
            }
        } catch (e: Exception) {
            onError("Could not initialize biometric keystore cipher.")
            return
        }
        launchPrompt(activity, title, subtitle, negativeText, cipher, onAuthenticated, onError)
    }

    fun saveWrappedDek(cipher: Cipher, dekBytes: ByteArray) {
        val iv = cipher.iv
        require(iv.size == 12) { "Expected 12-byte AES-GCM IV" }
        val ct = cipher.doFinal(dekBytes)
        require(ct.size == 48) { "Expected 48-byte AES-GCM wrapped DEK" }
        vaultDir.mkdirs()
        val tmp = File(vaultDir, "$BIO_WRAP_FILE.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(iv)
            fos.write(ct)
            fos.fd.sync()
        }
        if (!tmp.renameTo(wrapFile)) throw IOException("Could not replace $BIO_WRAP_FILE")
    }

    fun authenticateForUnlock(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        negativeText: String,
        onDekUnwrapped: (ByteArray) -> Unit,
        onInvalidated: () -> Unit,
        onFallbackPassphrase: (String?) -> Unit
    ) {
        if (!hasEnrolledWrap()) {
            onFallbackPassphrase(null)
            return
        }
        val raw = wrapFile.readBytes()
        if (raw.size != 60) {
            clearEnrollment()
            onInvalidated()
            return
        }
        val iv = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, 60)

        val cipher = try {
            val key = getOrCreateKey()
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            }
        } catch (_: KeyPermanentlyInvalidatedException) {
            clearEnrollment()
            onInvalidated()
            return
        } catch (_: Exception) {
            onFallbackPassphrase("Could not open biometric key. Enter your master passphrase.")
            return
        }

        launchPrompt(
            activity = activity,
            title = title,
            subtitle = subtitle,
            negativeText = negativeText,
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                try {
                    val dek = authedCipher.doFinal(ct)
                    onDekUnwrapped(dek)
                } catch (_: Exception) {
                    onFallbackPassphrase("Biometric decryption failed. Enter your master passphrase.")
                }
            },
            onError = { msg -> onFallbackPassphrase(msg) }
        )
    }

    private fun launchPrompt(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        negativeText: String,
        cipher: Cipher,
        onAuthenticated: (Cipher) -> Unit,
        onError: (String) -> Unit
    ) {
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authed = result.cryptoObject?.cipher
                    if (authed != null) {
                        onAuthenticated(authed)
                    } else {
                        onError("Biometric CryptoObject missing.")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == BiometricPrompt.ERROR_USER_CANCELED
                    ) {
                        onError("")
                    } else {
                        onError(errString.toString())
                    }
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButtonText(negativeText)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "akun_bio_key"
        private const val BIO_WRAP_FILE = "bio_key_wrap.bin"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
