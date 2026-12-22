package id.pribadi.akun

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import id.pribadi.akun.core.VaultRepository
import id.pribadi.akun.reminder.NotificationPrivacy

class AkunApp : Application() {

    lateinit var repository: VaultRepository
        private set

    override fun onCreate() {
        super.onCreate()
        repository = VaultRepository(this)
        NotificationPrivacy.ensureChannels(this)

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                repository.autoLock.onForeground()
            }

            override fun onStop(owner: LifecycleOwner) {
                repository.autoLock.onBackground()
            }
        })
    }
}
