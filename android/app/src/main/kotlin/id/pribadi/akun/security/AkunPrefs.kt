package id.pribadi.akun.security

import android.content.Context
import android.content.SharedPreferences

class AkunPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("akun_prefs", Context.MODE_PRIVATE)

    var flagSecureEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLAG_SECURE, true)
        set(value) = prefs.edit().putBoolean(KEY_FLAG_SECURE, value).apply()

    var autoLockTimeoutMs: Long
        get() = prefs.getLong(KEY_AUTO_LOCK_MS, 120_000L) // 2 minutes default
        set(value) = prefs.edit().putLong(KEY_AUTO_LOCK_MS, value).apply()

    var clipboardClearSec: Int
        get() = prefs.getInt(KEY_CLIPBOARD_SEC, 30) // 30s default
        set(value) = prefs.edit().putInt(KEY_CLIPBOARD_SEC, value).apply()

    /** When a copied secret must leave the clipboard, or 0 when nothing is pending. */
    var clipboardClearAtUtcMs: Long
        get() = prefs.getLong(KEY_CLIPBOARD_CLEAR_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_CLIPBOARD_CLEAR_AT, value).apply()

    var lockscreenPrivate: Boolean
        get() = prefs.getBoolean(KEY_LOCKSCREEN_PRIVATE, true)
        set(value) = prefs.edit().putBoolean(KEY_LOCKSCREEN_PRIVATE, value).apply()

    var leadDaysCsv: String
        get() = prefs.getString(KEY_LEAD_DAYS, "30,7,3,1,0") ?: "30,7,3,1,0"
        set(value) = prefs.edit().putString(KEY_LEAD_DAYS, value).apply()

    var biometricInvalidatedNotice: Boolean
        get() = prefs.getBoolean(KEY_BIO_INVALIDATED, false)
        set(value) = prefs.edit().putBoolean(KEY_BIO_INVALIDATED, value).apply()

    fun parsedLeadDays(): List<Int> {
        return leadDaysCsv.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .ifEmpty { listOf(30, 7, 3, 1, 0) }
    }

    companion object {
        private const val KEY_FLAG_SECURE = "flag_secure"
        private const val KEY_AUTO_LOCK_MS = "auto_lock_ms"
        private const val KEY_CLIPBOARD_SEC = "clipboard_sec"
        private const val KEY_CLIPBOARD_CLEAR_AT = "clipboard_clear_at"
        private const val KEY_LOCKSCREEN_PRIVATE = "lockscreen_private"
        private const val KEY_LEAD_DAYS = "lead_days"
        private const val KEY_BIO_INVALIDATED = "bio_invalidated_notice"
    }
}
