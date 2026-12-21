package id.pribadi.akun

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import id.pribadi.akun.bridge.BridgeController
import id.pribadi.akun.core.VaultRepository
import id.pribadi.akun.reminder.NotificationPrivacy
import id.pribadi.akun.security.ClipboardGuard

class AkunApp : Application() {

    lateinit var repository: VaultRepository
        private set

    override fun onCreate() {
        super.onCreate()
        repository = VaultRepository(this)
        NotificationPrivacy.ensureChannels(this)

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (repository.isUnlocked && repository.autoLockIfExpired()) {
                    BridgeController.disableSecretRead()
                }
                ClipboardGuard.checkExpiredOnFocus(this@AkunApp)
            }
        })
    }
}
