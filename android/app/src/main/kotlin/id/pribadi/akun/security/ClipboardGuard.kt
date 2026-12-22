package id.pribadi.akun.security

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Clears copied secrets after a timeout (03_STORAGE_AND_EXPIRY.md section 3.4).
 *
 * While AKUN has focus the clipboard can be read, so it is cleared only if it still holds our
 * secret. Android 10+ blocks reads without focus, which is the usual case after switching to the
 * app where the secret is pasted. The clipboard is then cleared without looking, because leaving
 * a password there is worse than losing something copied within the timeout.
 */
object ClipboardGuard {
    @Volatile
    private var lastCopiedSha256: String? = null

    /** Set by the activity. Android 10+ allows clipboard reads only while this is true. */
    @Volatile
    var hasFocus: Boolean = false

    private val handler = Handler(Looper.getMainLooper())
    private var pendingRunnable: Runnable? = null

    fun copySensitive(context: Context, label: String, secretChars: CharSequence, clearAfterSec: Int) {
        val appCtx = context.applicationContext
        val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return

        val clip = ClipData.newPlainText(label, secretChars)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(EXTRA_FROM_AKUN, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)

        val hash = sha256OfCharSequence(secretChars)
        lastCopiedSha256 = hash

        pendingRunnable?.let { handler.removeCallbacks(it) }
        pendingRunnable = null

        if (clearAfterSec > 0) {
            // Survives process death, so the worker still knows there is something to clear.
            AkunPrefs(appCtx).clipboardClearAtUtcMs =
                System.currentTimeMillis() + clearAfterSec * 1000L
            val r = Runnable { clearNow(appCtx) }
            pendingRunnable = r
            handler.postDelayed(r, clearAfterSec * 1000L)

            try {
                val work = OneTimeWorkRequestBuilder<ClipboardClearWorker>()
                    .setInitialDelay(clearAfterSec.toLong(), TimeUnit.SECONDS)
                    .build()
                WorkManager.getInstance(appCtx).enqueueUniqueWork(
                    WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    work
                )
            } catch (_: Exception) {
            }
        } else {
            AkunPrefs(appCtx).clipboardClearAtUtcMs = 0L
            WorkManager.getInstance(appCtx).cancelUniqueWork(WORK_NAME)
        }
    }

    fun checkExpiredOnFocus(context: Context) {
        val exp = AkunPrefs(context).clipboardClearAtUtcMs
        if (exp > 0L && System.currentTimeMillis() >= exp) {
            clearNow(context.applicationContext)
        }
    }

    /** Clears the clipboard if a clear is pending. See the class comment for the two cases. */
    fun clearNow(context: Context) {
        if (AkunPrefs(context).clipboardClearAtUtcMs <= 0L) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        try {
            val canRead = hasFocus || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
            if (!canRead || isOurClip(cm)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
            resetState(context)
        } catch (_: SecurityException) {
            // Still pending: retried when the app regains focus.
        }
    }

    private fun isOurClip(cm: ClipboardManager): Boolean {
        if (cm.primaryClipDescription?.extras?.getBoolean(EXTRA_FROM_AKUN) == true) return true
        val text = cm.primaryClip?.getItemAt(0)?.text ?: return false
        return sha256OfCharSequence(text) == lastCopiedSha256
    }

    private fun resetState(context: Context) {
        AkunPrefs(context).clipboardClearAtUtcMs = 0L
        lastCopiedSha256 = null
        pendingRunnable?.let { handler.removeCallbacks(it) }
        pendingRunnable = null
    }

    private fun sha256OfCharSequence(seq: CharSequence): String {
        val md = MessageDigest.getInstance("SHA-256")
        val sb = StringBuilder(seq.length)
        sb.append(seq)
        val bytes = sb.toString().toByteArray(StandardCharsets.UTF_8)
        val digest = md.digest(bytes)
        bytes.fill(0)
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            hex.append(String.format("%02x", b))
        }
        return hex.toString()
    }

    class ClipboardClearWorker(
        appContext: Context,
        params: WorkerParameters
    ) : Worker(appContext, params) {
        override fun doWork(): Result {
            clearNow(applicationContext)
            return Result.success()
        }
    }

    private const val EXTRA_FROM_AKUN = "id.pribadi.akun.FROM_AKUN"
    private const val WORK_NAME = "akun_clipboard_clear"
}
