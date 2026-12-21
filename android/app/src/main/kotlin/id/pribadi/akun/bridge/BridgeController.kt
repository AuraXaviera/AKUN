package id.pribadi.akun.bridge

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import id.pribadi.akun.reminder.NotificationPrivacy
import java.util.concurrent.CopyOnWriteArraySet

object BridgeController {
    private const val SECRET_READ_TTL_MS = 5 * 60 * 1000L

    @Volatile
    var isRunning: Boolean = false
        internal set

    @Volatile
    private var secretReadUntilMs: Long = 0L

    @Volatile
    var lastActivityMs: Long = 0L
        internal set

    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    internal fun notifyStateChanged() {
        mainHandler.post {
            listeners.forEach { it.invoke() }
        }
    }

    fun startBridge(context: Context) {
        val intent = Intent(context.applicationContext, AkunBridgeService::class.java).apply {
            action = AkunBridgeService.ACTION_START_BRIDGE
        }
        ContextCompat.startForegroundService(context.applicationContext, intent)
    }

    fun stopBridge(context: Context) {
        val intent = Intent(context.applicationContext, AkunBridgeService::class.java).apply {
            action = AkunBridgeService.ACTION_STOP_BRIDGE
        }
        context.applicationContext.startService(intent)
        disableSecretRead()
    }

    fun enableSecretRead() {
        secretReadUntilMs = System.currentTimeMillis() + SECRET_READ_TTL_MS
        notifyStateChanged()
    }

    fun disableSecretRead() {
        secretReadUntilMs = 0L
        notifyStateChanged()
    }

    fun isSecretReadActive(): Boolean {
        val exp = secretReadUntilMs
        if (exp <= 0L) return false
        if (System.currentTimeMillis() >= exp) {
            secretReadUntilMs = 0L
            return false
        }
        return true
    }

    fun secretReadRemainingSec(): Long {
        if (!isSecretReadActive()) return 0L
        return ((secretReadUntilMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
    }

    fun shouldShowInAppStopBanner(context: Context): Boolean {
        return isRunning && !NotificationPrivacy.hasNotificationPermission(context)
    }
}
