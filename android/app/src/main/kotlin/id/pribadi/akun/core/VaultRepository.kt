package id.pribadi.akun.core

import android.content.Context
import id.pribadi.akun.security.AkunPrefs
import id.pribadi.akun.security.KeystoreBioManager
import id.pribadi.akun.security.KeystoreBridgeManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId
import java.util.Arrays

data class AkunEnvelope(
    val ok: Boolean,
    val data: JSONObject?,
    val errorCode: String?,
    val errorMessage: String?
)

/**
 * Single-flight repository mediating all Rust FFI calls, manifest Mutex serialization,
 * Keystore wrappers, and session handle lifecycle.
 */
class VaultRepository(private val context: Context) {

    val vaultDir: File = File(context.filesDir, "akun").apply { mkdirs() }
    val vaultFile: File = File(vaultDir, "vault.akun")
    val manifestFile: File = File(vaultDir, "reminder_manifest.json")
    val prefs = AkunPrefs(context)
    val bioManager = KeystoreBioManager(context)
    val bridgeKeyManager = KeystoreBridgeManager(context)

    val manifestMutex = Mutex()

    @Volatile
    private var activeHandle: Long = 0L

    val isUnlocked: Boolean
        get() = activeHandle > 0L

    fun currentHandle(): Long = activeHandle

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
            if (env.ok) {
                activeHandle = env.data?.optLong("handle", 0L) ?: 0L
                syncSettingsToCore()
            }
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
            if (env.ok) {
                activeHandle = env.data?.optLong("handle", 0L) ?: 0L
                syncSettingsToCore()
            }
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
            if (env.ok) {
                activeHandle = env.data?.optLong("handle", 0L) ?: 0L
                syncSettingsToCore()
            }
            env
        } finally {
            Arrays.fill(dekBytes, 0.toByte())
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
        activeHandle = 0L
        return parseEnvelope(AkunNative.nativeLock(h))
    }

    fun autoLockIfExpired(): Boolean {
        val h = activeHandle
        if (h <= 0L) return true
        AkunNative.ensureLoaded()
        val expired = AkunNative.nativeAutoLockIfExpired(h, nowUtcMs())
        if (expired) {
            activeHandle = 0L
        }
        return expired
    }

    fun queryRecords(
        recordType: String? = null,
        query: String? = null,
        limit: Int = 200,
        offset: Int = 0
    ): AkunEnvelope {
        AkunNative.ensureLoaded()
        val filter = JSONObject().apply {
            if (!recordType.isNullOrBlank() && recordType != "all") put("record_type", recordType)
            if (!query.isNullOrBlank()) put("query", query)
            put("limit", limit)
            put("offset", offset)
        }
        return parseEnvelope(AkunNative.nativeQueryRecords(activeHandle, filter.toString()))
    }

    fun getRecordDetail(recordId: String): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseEnvelope(AkunNative.nativeGetRecordDetail(activeHandle, recordId))
    }

    fun revealSecret(recordId: String, fieldName: String): Result<SecretBuffer> {
        AkunNative.ensureLoaded()
        val raw = AkunNative.nativeRevealSecret(activeHandle, recordId, fieldName)
        return SecretBuffer.fromBinaryEnvelope(raw)
    }

    fun upsertRecord(recordJson: JSONObject): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseEnvelope(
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
        return parseEnvelope(AkunNative.nativeDeleteRecord(activeHandle, recordId, hardDelete))
    }

    fun evaluateExpiryQueue(): AkunEnvelope {
        AkunNative.ensureLoaded()
        return parseEnvelope(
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
        return parseEnvelope(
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
        return parseEnvelope(AkunNative.nativeDrainConflicts(activeHandle))
    }

    fun resolveConflict(conflictId: String, resolution: String, acceptFields: List<String> = emptyList()): AkunEnvelope {
        AkunNative.ensureLoaded()
        val payload = JSONObject().apply {
            put("conflict_id", conflictId)
            put("resolution", resolution)
            put("accept_fields", JSONArray(acceptFields))
        }
        return parseEnvelope(AkunNative.nativeResolveConflict(activeHandle, payload.toString()))
    }

    fun manageBridgePeers(actionJson: JSONObject): AkunEnvelope {
        AkunNative.ensureLoaded()
        val current = bridgeKeyManager.readDecryptedPeersJson()
        val env = parseEnvelope(AkunNative.nativeManageBridgePeers(current, actionJson.toString()))
        if (env.ok) {
            val updated = env.data?.optString("updated_peers_json", "") ?: ""
            if (updated.isNotBlank()) {
                bridgeKeyManager.writeEncryptedPeersJson(updated)
            }
        }
        return env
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

    suspend fun evaluateLockedManifestAtomic(): AkunEnvelope = manifestMutex.withLock {
        AkunNative.ensureLoaded()
        if (!manifestFile.exists()) {
            return@withLock AkunEnvelope(false, null, "MANIFEST_MISSING", "No reminder manifest.")
        }
        val raw = manifestFile.readText(StandardCharsets.UTF_8)
        val genBefore = try {
            JSONObject(raw).optLong("generation", 0L)
        } catch (_: Exception) {
            0L
        }
        val env = parseEnvelope(
            AkunNative.nativeEvaluateLockedManifest(
                raw,
                localDateIso(),
                localOffsetMinutes(),
                nowUtcMs()
            )
        )
        if (env.ok) {
            val updated = env.data?.optString("updated_manifest_json", "") ?: ""
            if (updated.isNotBlank()) {
                // Verify generation did not advance concurrently before replacing
                val genCurrent = try {
                    JSONObject(manifestFile.readText(StandardCharsets.UTF_8)).optLong("generation", 0L)
                } catch (_: Exception) {
                    genBefore
                }
                if (genCurrent == genBefore) {
                    atomicWriteText(manifestFile, updated)
                }
            }
        }
        env
    }

    fun syncSettingsToCore() {
        if (!isUnlocked) return
        val existingManifest = if (manifestFile.exists()) {
            try {
                JSONObject(manifestFile.readText(StandardCharsets.UTF_8))
            } catch (_: Exception) {
                JSONObject()
            }
        } else {
            JSONObject()
        }
        existingManifest.put("auto_lock_timeout_ms", prefs.autoLockTimeoutMs)
        existingManifest.put("lockscreen_private", prefs.lockscreenPrivate)
        existingManifest.put("global_lead_days", JSONArray(prefs.parsedLeadDays()))
        AkunNative.nativeReconcileManifest(activeHandle, existingManifest.toString())
    }

    fun wipeAllLocalData() {
        lock()
        bioManager.clearEnrollment()
        bridgeKeyManager.wipePeers()
        vaultDir.listFiles()?.forEach { it.delete() }
        prefs.biometricInvalidatedNotice = false
    }

    private fun atomicWriteText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(text.toByteArray(StandardCharsets.UTF_8))
            fos.fd.sync()
        }
        if (target.exists()) target.delete()
        tmp.renameTo(target)
    }

    companion object {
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
