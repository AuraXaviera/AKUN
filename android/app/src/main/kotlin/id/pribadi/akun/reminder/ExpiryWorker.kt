package id.pribadi.akun.reminder

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import id.pribadi.akun.AkunApp
import id.pribadi.akun.core.VaultRepository

class ExpiryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repo = (applicationContext as? AkunApp)?.repository ?: VaultRepository(applicationContext)
        return try {
            val env = repo.sweepReminders()
            if (env.ok && env.data != null) {
                val triggers = env.data.optJSONArray("triggers_to_fire")
                val count = triggers?.length() ?: 0
                if (count > 0) {
                    var anyUrgent = false
                    for (i in 0 until count) {
                        if (triggers?.optJSONObject(i)?.optBoolean("urgent", false) == true) {
                            anyUrgent = true
                            break
                        }
                    }
                    NotificationPrivacy.postExpiryAlert(
                        applicationContext,
                        count,
                        anyUrgent,
                        lockscreenPrivate = env.data.optBoolean("lockscreen_private", true)
                    )
                }
                val nextAlarm = env.data.optLong("next_alarm_utc_ms", -1L)
                ExpiryScheduler.setNextAlarm(applicationContext, nextAlarm.takeIf { it > 0L })
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
