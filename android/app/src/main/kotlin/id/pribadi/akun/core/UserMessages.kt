package id.pribadi.akun.core

import android.content.Context
import androidx.annotation.StringRes
import id.pribadi.akun.R

/** The failure in the phone's language, or [fallback] when the core gives nothing the user can act on. */
fun AkunEnvelope.userMessage(context: Context, @StringRes fallback: Int): String =
    coreMessage(context, errorCode, errorMessage.orEmpty()) ?: context.getString(fallback)

/** Same for an update that was refused earlier, of which only the core's English text is kept. */
fun rejectedUpdateMessage(context: Context, message: String): String =
    coreMessage(context, null, message) ?: message

private val DUPLICATE = Regex("already saved as \"(.*)\"", RegexOption.DOT_MATCHES_ALL)

private fun coreMessage(context: Context, code: String?, message: String): String? {
    DUPLICATE.find(message)?.let { return context.getString(R.string.err_core_duplicate, it.groupValues[1]) }
    val res = when {
        message.startsWith("Phone number") -> R.string.err_core_phone
        message.startsWith("Invalid ISO-8601 date") || message.startsWith("Duration or date") ->
            R.string.err_core_date
        message.startsWith("Credential requires email") -> R.string.err_core_email
        message.startsWith("Unsupported vault version") -> R.string.err_core_version
        else -> when (code) {
            "INVALID_PASSPHRASE" -> R.string.err_passphrase_wrong
            "HEADER_CORRUPT_OR_TAMPERED", "DEK_INVALID" -> R.string.err_core_corrupt
            "VAULT_ALREADY_EXISTS" -> R.string.err_core_exists
            "VAULT_NOT_FOUND" -> R.string.err_core_missing
            "VAULT_LOCKED", "INVALID_HANDLE" -> R.string.err_core_locked
            "RECORD_NOT_FOUND" -> R.string.err_core_not_found
            "SQLITE_CONSTRAINT_VIOLATION" -> R.string.err_core_constraint
            "STORAGE_IO_ERROR" -> R.string.err_core_storage
            "KEYSTORE_ERROR" -> R.string.err_core_keystore
            else -> return null
        }
    }
    return context.getString(res)
}
