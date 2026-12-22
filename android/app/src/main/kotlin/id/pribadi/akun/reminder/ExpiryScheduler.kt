package id.pribadi.akun.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object ExpiryScheduler {
    private const val PERIODIC_WORK_NAME = "akun_daily_expiry_sweep"
    private const val IMMEDIATE_WORK_NAME = "akun_immediate_expiry_sweep"

    fun ensurePeriodicSweep(context: Context) {
        val work = PeriodicWorkRequestBuilder<ExpiryWorker>(24, TimeUnit.HOURS).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            work
        )
    }

    fun enqueueImmediateSweep(context: Context) {
        val work = OneTimeWorkRequestBuilder<ExpiryWorker>().build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            work
        )
    }

    /** Sets the single alarm for the next due reminder, or removes it when [triggerAtUtcMs] is null. */
    fun setNextAlarm(context: Context, triggerAtUtcMs: Long?) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = sweepPendingIntent(context)
        if (triggerAtUtcMs == null) {
            am.cancel(pi)
            return
        }
        val safeTrigger = maxOf(triggerAtUtcMs, System.currentTimeMillis() + 60_000L)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTrigger, pi)
                return
            } catch (_: SecurityException) {
                // Fall back to inexact idle-safe alarm
            }
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTrigger, pi)
    }

    private fun sweepPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context.applicationContext, ExpiryAlarmReceiver::class.java).apply {
            action = ExpiryAlarmReceiver.ACTION_EXPIRY_TRIGGER
            data = Uri.parse("akun://expiry/next_sweep")
        }
        return PendingIntent.getBroadcast(
            context.applicationContext,
            "next_sweep".hashCode(), // same alarm identity as earlier versions
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
