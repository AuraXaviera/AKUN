package id.pribadi.akun.security

import android.app.Activity
import android.view.WindowManager

object WindowSecurity {
    fun apply(activity: Activity, secureEnabled: Boolean) {
        if (secureEnabled) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
