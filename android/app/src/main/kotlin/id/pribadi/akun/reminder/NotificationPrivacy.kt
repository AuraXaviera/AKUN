package id.pribadi.akun.reminder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import id.pribadi.akun.R
import id.pribadi.akun.ui.MainActivity

object NotificationPrivacy {
    const val CHANNEL_URGENT = "akun_expiry_urgent"
    const val CHANNEL_UPCOMING = "akun_expiry_upcoming"
    const val CHANNEL_BRIDGE = "akun_bridge_status"
    const val EXTRA_TARGET_TAB = "extra_target_tab"
    const val NOTIF_ID_EXPIRY_GROUP = 4100
    const val NOTIF_ID_BRIDGE = 4200

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val urgent = NotificationChannel(
            CHANNEL_URGENT,
            context.getString(R.string.notif_channel_urgent),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val upcoming = NotificationChannel(
            CHANNEL_UPCOMING,
            context.getString(R.string.notif_channel_upcoming),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val bridge = NotificationChannel(
            CHANNEL_BRIDGE,
            context.getString(R.string.notif_channel_bridge),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(false)
        }
        nm.createNotificationChannel(urgent)
        nm.createNotificationChannel(upcoming)
        nm.createNotificationChannel(bridge)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun buildPrivacyRedactedExpiryNotification(
        context: Context,
        itemCount: Int,
        urgent: Boolean,
        lockscreenPrivate: Boolean = true
    ): Notification {
        ensureChannels(context)
        val channelId = if (urgent) CHANNEL_URGENT else CHANNEL_UPCOMING
        val title = context.getString(R.string.notif_reminder_title)
        val body = if (itemCount <= 1) {
            context.getString(R.string.notif_reminder_single)
        } else {
            context.getString(R.string.notif_reminder_many, itemCount)
        }

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_TARGET_TAB, "expiring")
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIF_ID_EXPIRY_GROUP,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val publicVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_tab_expiring)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.notif_reminder_hidden))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_tab_expiring)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(
                if (urgent) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT
            )
            .setVisibility(
                if (lockscreenPrivate) {
                    NotificationCompat.VISIBILITY_PRIVATE
                } else {
                    NotificationCompat.VISIBILITY_PUBLIC
                }
            )
            .setPublicVersion(publicVersion)
            .build()
    }

    fun postExpiryAlert(
        context: Context,
        itemCount: Int,
        urgent: Boolean,
        lockscreenPrivate: Boolean
    ) {
        if (itemCount <= 0 || !hasNotificationPermission(context)) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(
            NOTIF_ID_EXPIRY_GROUP,
            buildPrivacyRedactedExpiryNotification(context, itemCount, urgent, lockscreenPrivate)
        )
    }
}
