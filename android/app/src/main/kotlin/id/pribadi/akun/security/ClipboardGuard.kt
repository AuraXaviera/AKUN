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
 * Dual-strategy clipboard privacy manager (03_STORAGE_AND_EXPIRY.md § 3.4):
 * 1) Marks ClipData with EXTRA_IS_SENSITIVE = true on API 33+.
 * 2) Tracks SHA-256 of copied secret and clears ONLY if clipboard still matches, via
 *    foreground timer, window-focus return sweep, and best-effort WorkManager fallback.
 */
object ClipboardGuard {
    @Volatile
    private var lastCopiedSha256: String? = null

    @Volatile
    private var clearAtUtcMs: Long = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var pendingRunnable: Runnable? = null

    fun copySensitive(context: Context, label: String, secretChars: CharSequence, clearAfterSec: Int) {
        val appCtx = context.applicationContext
        val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return

        val clip = ClipData.newPlainText(label, secretChars)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)

        val hash = sha256OfCharSequence(secretChars)
        lastCopiedSha256 = hash

        pendingRunnable?.let { handler.removeCallbacks(it) }
        pendingRunnable = null

        if (clearAfterSec > 0) {
            clearAtUtcMs = System.currentTimeMillis() + clearAfterSec * 1000L
            val r = Runnable { tryClearIfMatches(appCtx) }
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
            clearAtUtcMs = 0L
        }
    }

    fun checkExpiredOnFocus(context: Context) {
        val exp = clearAtUtcMs
        if (exp > 0L && System.currentTimeMillis() >= exp) {
            tryClearIfMatches(context.applicationContext)
        }
    }

    fun tryClearIfMatches(context: Context) {
        val expected = lastCopiedSha256 ?: return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        try {
            if (!cm.hasPrimaryClip()) {
                resetState()
                return
            }
            val currentText = cm.primaryClip?.getItemAt(0)?.text
            if (currentText == null) {
                return
            }
            val currentHash = sha256OfCharSequence(currentText)
            if (currentHash == expected) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
                resetState()
            } else {
                // User copied unrelated text in another app: NEVER overwrite it!
                resetState()
            }
        } catch (_: SecurityException) {
            // Android 10+ background clipboard read denied: keep hash until foreground focus return
        }
    }

    private fun resetState() {
        lastCopiedSha256 = null
        clearAtUtcMs = 0L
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
            tryClearIfMatches(applicationContext)
            return Result.success()
        }
    }

    private const val WORK_NAME = "akun_clipboard_clear"
}
