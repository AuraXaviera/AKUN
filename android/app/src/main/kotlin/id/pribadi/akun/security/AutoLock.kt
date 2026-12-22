package id.pribadi.akun.security

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import id.pribadi.akun.bridge.BridgeController
import id.pribadi.akun.core.VaultRepository

/**
 * Locks the vault once the app has been in the background for the chosen timeout.
 *
 * A timer drops the keys while the app is away. The timer pauses in deep sleep, so [enforce] is
 * also called when the app returns and before each bridge request. Time is measured with
 * `elapsedRealtime`, which cannot be moved by changing the clock.
 */
class AutoLock(private val repo: VaultRepository) {
    private val handler = Handler(Looper.getMainLooper())
    private val timer = Runnable { enforce() }

    /** `elapsedRealtime` when the app left the foreground, or 0 while it is visible. */
    @Volatile
    private var backgroundSince = 0L

    fun onBackground() {
        backgroundSince = SystemClock.elapsedRealtime().coerceAtLeast(1L)
        handler.removeCallbacks(timer)
        val timeout = repo.prefs.autoLockTimeoutMs
        if (timeout <= 0L) enforce() else handler.postDelayed(timer, timeout)
    }

    fun onForeground() {
        enforce()
        backgroundSince = 0L
        handler.removeCallbacks(timer)
    }

    fun enforce() {
        val since = backgroundSince
        if (since == 0L || !repo.isUnlocked) return
        if (SystemClock.elapsedRealtime() - since < repo.prefs.autoLockTimeoutMs) return
        BridgeController.disableSecretRead()
        repo.lock()
    }
}
