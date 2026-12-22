package id.pribadi.akun.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import id.pribadi.akun.security.AkunPrefs
import id.pribadi.akun.security.AutoLock
import id.pribadi.akun.security.KeystoreBioManager
import id.pribadi.akun.security.KeystoreBridgeManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId
import java.util.Arrays
import java.util.concurrent.CopyOnWriteArraySet

data class AkunEnvelope(
    val ok: Boolean,
    val data: JSONObject?,
    val errorCode: String?,
    val errorMessage: String?
)

/**
 * Mediates all Rust FFI calls, Keystore wrappers, and the session handle. The Rust core
 * serializes every call on its own lock.
 */
class VaultRepository(private val context: Context) {

    val vaultDir: File = File(context.filesDir, "akun").apply { mkdirs() }
    val vaultFile: File = File(vaultDir, "vault.akun")
    val manifestFile: File = File(vaultDir, "reminder_manifest.json")
    val prefs = AkunPrefs(context)
    val bioManager = KeystoreBioManager(context)
    val bridgeKeyManager = KeystoreBridgeManager(context)

    val autoLock = AutoLock(this)

    @Volatile
    private var activeHandle: Long = 0L

    val isUnlocked: Boolean
        get() = activeHandle > 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lockListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    /** [listener] runs on the main thread with the current state after every lock or unlock. */
    fun addLockListener(listener: (Boolean) -> Unit) {
        lockListeners.add(listener)
    }

    fun removeLockListener(listener: (Boolean) -> Unit) {
        lockListeners.remove(listener)
    }

    private fun setHandle(handle: Long) {
        activeHandle = handle
        val notify = Runnable { lockListeners.forEach { it(isUnlocked) } }
        if (Looper.myLooper() == Looper.getMainLooper()) notify.run() else mainHandler.post(notify)
    }

    private fun onOpened(env: AkunEnvelope) {
        if (!env.ok) return
        activeHandle = env.data?.optLong("handle", 0L) ?: 0L
        syncSettingsToCore()
        setHandle(activeHandle)
        // The app may have gone to the background while the key was being derived.
        autoLock.enforce()
    }

    /** Parses a session reply. If the core has already locked, the app follows it. */
    private fun parseSession(handle: Long, raw: ByteArray): AkunEnvelope {
        val env = parseEnvelope(raw)
        val coreLocked = env.errorCode == "VAULT_LOCKED" || env.errorCode == "INVALID_HANDLE"
        if (coreLocked && handle > 0L && handle == activeHandle) setHandle(0L)
        return env
    }

    fun nowUtcMs(): Long = System.currentTimeMillis()

    fun localDateIso(): String = LocalDate.now().toString()

    fun localOffsetMinutes(): Int {
        val offset = ZoneId.systemDefault().rules.getOffset(java.time.Instant.now())
        return offset.totalSeconds / 60
    }

    fun initEnv(): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseEnvelope(AkunNative.nativeInitEnv(vaultDir.absolutePath))
    }

    fun vaultExists(): Boolean {
        AkunNative.ensureLoaded()
        return AkunNative.nativeVaultExists(vaultDir.absolutePath)
    }

    fun createVault(passphraseBytes: ByteArray): AkunEnvelope {
        AkunNative.ensureLoaded()
        return try {
            val env = parseEnvelope(
                AkunNative.nativeCreateVault(
                    vaultDir.absolutePath,
                    passphraseBytes,
                    nowUtcMs(),
                    localOffsetMinutes()
                )
            )
            onOpened(env)
            env
        } finally {
            Arrays.fill(passphraseBytes, 0.toByte())
        }
    }

    fun unlockWithPassphrase(passphraseBytes: ByteArray): AkunEnvelope {
        AkunNative.ensureLoaded()
        return try {
            val env = parseEnvelope(
                AkunNative.nativeUnlockWithPassphrase(
                    vaultDir.absolutePath,
                    passphraseBytes,
                    nowUtcMs(),
                    localOffsetMinutes()
                )
            )
            onOpened(env)
            env
        } finally {
            Arrays.fill(passphraseBytes, 0.toByte())
        }
    }

    fun unlockWithDek(dekBytes: ByteArray): AkunEnvelope {
        AkunNative.ensureLoaded()
        return try {
            val env = parseEnvelope(
                AkunNative.nativeUnlockWithDek(
                    vaultDir.absolutePath,
                    dekBytes,
                    nowUtcMs(),
                    localOffsetMinutes()
                )
            )
            onOpened(env)
            env
        } finally {
            Arrays.fill(dekBytes, 0.toByte())
        }
    }

    /** Restores an exported vault. Fails without changes if a vault already exists. */
    fun importVault(backupBytes: ByteArray, passphraseBytes: ByteArray): AkunEnvelope {
        AkunNative.ensureLoaded()
        return try {
            val env = parseEnvelope(
                AkunNative.nativeImportVault(
                    vaultDir.absolutePath,
                    backupBytes,
                    passphraseBytes,
                    nowUtcMs(),
                    localOffsetMinutes()
                )
            )
            onOpened(env)
            env
        } finally {
            Arrays.fill(passphraseBytes, 0.toByte())
        }
    }

    fun exportDekForBio(): Result<SecretBuffer> {
        AkunNative.ensureLoaded()
        val raw = AkunNative.nativeExportDekForBio(activeHandle)
        return SecretBuffer.fromBinaryEnvelope(raw)
    }

    fun changePassphrase(oldBytes: ByteArray, newBytes: ByteArray): AkunEnvelope {
        AkunNative.ensureLoaded()
        return try {
            parseEnvelope(AkunNative.nativeChangePassphrase(activeHandle, oldBytes, newBytes))
        } finally {
            Arrays.fill(oldBytes, 0.toByte())
            Arrays.fill(newBytes, 0.toByte())
        }
    }

    fun lock(): AkunEnvelope {
        AkunNative.ensureLoaded()
        val h = activeHandle
        if (h <= 0L) return AkunEnvelope(true, null, null, null)
        val env = parseEnvelope(AkunNative.nativeLock(h))
        setHandle(0L)
        return env
    }

    /** Returns every matching record, reading the core's pages until the last one. */
    fun queryRecords(recordType: String? = null, query: String? = null): AkunEnvelope {
        AkunNative.ensureLoaded()
        val all = JSONArray()
        while (true) {
            val filter = JSONObject().apply {
                if (!recordType.isNullOrBlank() && recordType != "all") put("record_type", recordType)
                if (!query.isNullOrBlank()) put("query", query)
                put("limit", QUERY_PAGE_SIZE)
                put("offset", all.length())
            }
            val h = activeHandle
            val env = parseSession(h, AkunNative.nativeQueryRecords(h, filter.toString()))
            if (!env.ok) return env
            val page = env.data?.optJSONArray("records") ?: JSONArray()
            for (i in 0 until page.length()) all.put(page.get(i))
            if (page.length() < QUERY_PAGE_SIZE) {
                return AkunEnvelope(true, JSONObject().put("records", all), null, null)
            }
        }
    }

    fun getRecordDetail(recordId: String): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseSession(activeHandle, AkunNative.nativeGetRecordDetail(activeHandle, recordId))
    }

    fun revealSecret(recordId: String, fieldName: String): Result<SecretBuffer> {
        AkunNative.ensureLoaded()
        val raw = AkunNative.nativeRevealSecret(activeHandle, recordId, fieldName)
        return SecretBuffer.fromBinaryEnvelope(raw)
    }

    fun upsertRecord(recordJson: JSONObject): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseSession(
            activeHandle,
            AkunNative.nativeUpsertRecord(
                activeHandle,
                recordJson.toString(),
                nowUtcMs(),
                localOffsetMinutes()
            )
        )
    }

    fun restoreArchivedRecord(recordId: String): AkunEnvelope {
        val payload = JSONObject().put("restore_archived_id", recordId)
        return upsertRecord(payload)
    }

    fun deleteRecord(recordId: String, hardDelete: Boolean): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseSession(
            activeHandle,
            AkunNative.nativeDeleteRecord(
                activeHandle,
                recordId,
                hardDelete,
                nowUtcMs(),
                localOffsetMinutes()
            )
        )
    }

    fun evaluateExpiryQueue(): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseSession(
            activeHandle,
            AkunNative.nativeEvaluateExpiryQueue(
                activeHandle,
                localDateIso(),
                localOffsetMinutes(),
                nowUtcMs()
            )
        )
    }

    fun ackExpiryReminder(recordId: String, actionJson: JSONObject): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseSession(
            activeHandle,
            AkunNative.nativeAckExpiryReminder(
                activeHandle,
                recordId,
                actionJson.toString(),
                localDateIso(),
                localOffsetMinutes(),
                nowUtcMs()
            )
        )
    }

    fun drainConflicts(): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseSession(activeHandle, AkunNative.nativeDrainConflicts(activeHandle))
    }

    fun resolveConflict(conflictId: String, resolution: String, acceptFields: List<String> = emptyList()): AkunEnvelope {
        AkunNative.ensureLoaded()
        val payload = JSONObject().apply {
            put("conflict_id", conflictId)
            put("resolution", resolution)
            put("accept_fields", JSONArray(acceptFields))
        }
        return parseSession(
            activeHandle,
            AkunNative.nativeResolveConflict(
                activeHandle,
                payload.toString(),
                nowUtcMs(),
                localOffsetMinutes()
            )
        )
    }

    @Synchronized
    fun manageBridgePeers(actionJson: JSONObject): AkunEnvelope {
        AkunNative.ensureLoaded()
        return try {
            val current = bridgeKeyManager.readDecryptedPeersJson()
            val env = parseEnvelope(AkunNative.nativeManageBridgePeers(current, actionJson.toString()))
            val updated = env.data?.text("updated_peers_json").orEmpty()
            if (env.ok && updated.isNotBlank() && updated != current) {
                bridgeKeyManager.writeEncryptedPeersJson(updated)
            }
            env
        } catch (_: Exception) {
            AkunEnvelope(false, null, "KEYSTORE_ERROR", "Could not open the paired PC list. Try again.")
        }
    }

    fun handleBridgeRpc(rpcBody: String, bridgeContextJson: JSONObject): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseEnvelope(
            AkunNative.nativeHandleBridgeRpc(
                vaultDir.absolutePath,
                rpcBody,
                bridgeContextJson.toString()
            )
        )
    }

    /** Finds due reminders and records them as sent. Works whether the vault is open or locked. */
    fun sweepReminders(): AkunEnvelope {
        AkunNative.ensureLoaded()
        if (!manifestFile.exists()) {
            return AkunEnvelope(false, null, "MANIFEST_MISSING", "No reminder manifest.")
        }
        return parseEnvelope(
            AkunNative.nativeSweepReminders(
                vaultDir.absolutePath,
                localDateIso(),
                localOffsetMinutes(),
                nowUtcMs()
            )
        )
    }

    fun syncSettingsToCore() {
        if (!isUnlocked) return
        val manifest = try {
            JSONObject(manifestFile.readText(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return
        }
        manifest.put("lockscreen_private", prefs.lockscreenPrivate)
        manifest.put("global_lead_days", JSONArray(prefs.parsedLeadDays()))
        manifest.put("local_date_iso", localDateIso())
        manifest.put("local_offset_minutes", localOffsetMinutes())
        AkunNative.nativeReconcileManifest(activeHandle, manifest.toString())
    }

    fun wipeAllLocalData() {
        lock()
        bioManager.clearEnrollment()
        bridgeKeyManager.wipePeers()
        vaultDir.listFiles()?.forEach { it.delete() }
        prefs.biometricInvalidatedNotice = false
    }

    companion object {
        private const val QUERY_PAGE_SIZE = 500

        fun parseEnvelope(rawBytes: ByteArray): AkunEnvelope {
            val str = String(rawBytes, StandardCharsets.UTF_8)
            return try {
                val obj = JSONObject(str)
                val ok = obj.optBoolean("ok", false)
                if (ok) {
                    AkunEnvelope(true, obj.optJSONObject("data"), null, null)
                } else {
                    val err = obj.optJSONObject("error")
                    AkunEnvelope(
                        false,
                        null,
                        err?.optString("code", "UNKNOWN_ERROR"),
                        err?.optString("message", "Operation failed.")
                    )
                }
            } catch (_: Exception) {
                AkunEnvelope(false, null, "DECODE_ERROR", "Could not decode native response.")
            }
        }
    }
}
