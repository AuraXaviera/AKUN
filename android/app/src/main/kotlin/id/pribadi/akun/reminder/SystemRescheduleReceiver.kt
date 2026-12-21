package id.pribadi.akun.reminder

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles BOOT_COMPLETED, TIME_SET, TIMEZONE_CHANGED, MY_PACKAGE_REPLACED, and
 * SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED using goAsync() without unlocking vault.akun.
 */
class SystemRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val relevant = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        if (!relevant) return

        val pending = goAsync()
        try {
            ExpiryScheduler.ensurePeriodicSweep(context)
            ExpiryScheduler.enqueueImmediateSweep(context)
        } finally {
            pending.finish()
        }
    }
}
