package id.pribadi.akun.bridge

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import id.pribadi.akun.AkunApp
import id.pribadi.akun.R
import id.pribadi.akun.core.VaultRepository
import id.pribadi.akun.reminder.ExpiryScheduler
import id.pribadi.akun.reminder.NotificationPrivacy
import id.pribadi.akun.ui.MainActivity
import org.json.JSONObject

/**
 * Android 14/15 compliant `dataSync` Foreground Service hosting LocalServerSocket("akun_bridge_v1").
 * Enforces START_NOT_STICKY, 30-minute idle TTL, AdvanceNonceFloor on start, and Android 15 onTimeout().
 */
class AkunBridgeService : Service() {

    private var rpcServer: LocalRpcServer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleShutdownRunnable = Runnable {
        stopBridgeAndSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_BRIDGE) {
            stopBridgeAndSelf()
            return START_NOT_STICKY
        }

        val repo = (application as? AkunApp)?.repository ?: VaultRepository(this)
        NotificationPrivacy.ensureChannels(this)

        val notif = buildBridgeNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NotificationPrivacy.NOTIF_ID_BRIDGE, notif, fgsType)

        if (rpcServer == null) {
            // Advance nonce window floor with 30s clock-skew grace on bridge startup
            val nowSec = System.currentTimeMillis() / 1000L
            repo.manageBridgePeers(
                JSONObject()
                    .put("action", "AdvanceNonceFloor")
                    .put("now_utc_sec", nowSec)
            )
            val server = LocalRpcServer(repo) { vaultChanged ->
                if (vaultChanged) ExpiryScheduler.enqueueImmediateSweep(this)
                BridgeController.lastActivityMs = System.currentTimeMillis()
                resetIdleTimer()
                BridgeController.notifyStateChanged()
            }
            try {
                server.start()
                rpcServer = server
                BridgeController.isRunning = true
                BridgeController.lastActivityMs = System.currentTimeMillis()
                resetIdleTimer()
                BridgeController.notifyStateChanged()
            } catch (_: Exception) {
                stopBridgeAndSelf()
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 mandatory cleanup before OS 6-hour dataSync quota terminates the process
        stopBridgeAndSelf()
    }

    override fun onDestroy() {
        cleanupResources()
        super.onDestroy()
    }

    private fun resetIdleTimer() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
        mainHandler.postDelayed(idleShutdownRunnable, IDLE_TIMEOUT_MS)
    }

    private fun stopBridgeAndSelf() {
        cleanupResources()
        stopSelf()
    }

    private fun cleanupResources() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
        try {
            rpcServer?.close()
        } catch (_: Exception) {
        }
        rpcServer = null
        BridgeController.isRunning = false
        BridgeController.disableSecretRead()
        BridgeController.notifyStateChanged()
    }

    private fun buildBridgeNotification() = run {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(NotificationPrivacy.EXTRA_TARGET_TAB, "bridge")
        }
        val openPi = PendingIntent.getActivity(
            this,
            4201,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AkunBridgeService::class.java).apply {
            action = ACTION_STOP_BRIDGE
        }
        val stopPi = PendingIntent.getService(
            this,
            4202,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        NotificationCompat.Builder(this, NotificationPrivacy.CHANNEL_BRIDGE)
            .setSmallIcon(R.drawable.ic_tab_bridge)
            .setContentTitle(getString(R.string.notif_bridge_title))
            .setContentText(getString(R.string.notif_bridge_body))
            .setContentIntent(openPi)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, getString(R.string.action_stop_bridge), stopPi)
            .build()
    }

    companion object {
        const val ACTION_START_BRIDGE = "id.pribadi.akun.ACTION_START_BRIDGE"
        const val ACTION_STOP_BRIDGE = "id.pribadi.akun.ACTION_STOP_BRIDGE"
        private const val IDLE_TIMEOUT_MS = 30L * 60L * 1000L // 30 minutes
    }
}
