package id.pribadi.akun

import id.pribadi.akun.core.AkunNative
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Stands in for the Rust library, which cannot be loaded in JVM tests. */
@Implements(AkunNative::class)
class ShadowAkunNative {

    @Implementation
    fun ensureLoaded() = Unit

    companion object {
        /** `data` JSON per native method. Anything not listed answers with a valid handle. */
        val data = HashMap<String, String>()
        val calls = ArrayList<Pair<String, String>>()

        fun reset() {
            data.clear()
            calls.clear()
        }

        private fun reply(method: String, input: String = ""): ByteArray {
            synchronized(calls) { calls.add(method to input) }
            return """{"ok":true,"data":${data[method] ?: """{"handle":7,"vault_exists":true}"""}}""".toByteArray()
        }

        private val secret get() = byteArrayOf(0) + "hunter2".toByteArray()

        @JvmStatic @Implementation
        fun nativeInitEnv(dir: String) = reply("initEnv")

        @JvmStatic @Implementation
        fun nativeVaultExists(dir: String) = true

        @JvmStatic @Implementation
        fun nativeUnlockWithPassphrase(dir: String, pass: ByteArray, now: Long, offset: Int) = reply("unlock")

        @JvmStatic @Implementation
        fun nativeLock(handle: Long) = reply("lock")

        @JvmStatic @Implementation
        fun nativeQueryRecords(handle: Long, filter: String) = reply("query", filter)

        @JvmStatic @Implementation
        fun nativeGetRecordDetail(handle: Long, id: String) = reply("detail", id)

        @JvmStatic @Implementation
        fun nativeRevealSecret(handle: Long, id: String, field: String) = secret

        @JvmStatic @Implementation
        fun nativeUpsertRecord(handle: Long, json: String, now: Long, offset: Int) = reply("upsert", json)

        @JvmStatic @Implementation
        fun nativeEvaluateExpiryQueue(handle: Long, date: String, offset: Int, now: Long) = reply("queue")

        @JvmStatic @Implementation
        fun nativeReconcileManifest(handle: Long, json: String) = reply("reconcile", json)

        @JvmStatic @Implementation
        fun nativeManageBridgePeers(peers: String, action: String) = reply("peers", action)

        @JvmStatic @Implementation
        fun nativeDrainConflicts(handle: Long) = reply("conflicts")

        @JvmStatic @Implementation
        fun nativeResolveConflict(handle: Long, json: String, now: Long, offset: Int) = reply("resolve", json)
    }
}
