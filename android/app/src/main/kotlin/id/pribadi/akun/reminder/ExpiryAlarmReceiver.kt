package id.pribadi.akun.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ExpiryAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ExpiryScheduler.enqueueImmediateSweep(context)
    }

    companion object {
        const val ACTION_EXPIRY_TRIGGER = "id.pribadi.akun.ACTION_EXPIRY_TRIGGER"
        const val EXTRA_RECORD_ID = "extra_record_id"
    }
}
