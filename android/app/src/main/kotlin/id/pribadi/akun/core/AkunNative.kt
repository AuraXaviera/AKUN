package id.pribadi.akun.core

object AkunNative {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("akun_core")
                    loaded = true
                }
            }
        }
    }

    // Must match the JNI entrypoints in rust/akun-ffi/src/lib.rs
    @JvmStatic external fun nativeInitEnv(vaultDir: String): ByteArray
    @JvmStatic external fun nativeVaultExists(vaultDir: String): Boolean
    @JvmStatic external fun nativeCreateVault(
        vaultDir: String,
        passphraseBytes: ByteArray,
        nowUtcMs: Long,
        localOffsetMinutes: Int
    ): ByteArray
    @JvmStatic external fun nativeUnlockWithPassphrase(
        vaultDir: String,
        passphraseBytes: ByteArray,
        nowUtcMs: Long,
        localOffsetMinutes: Int
    ): ByteArray
    @JvmStatic external fun nativeUnlockWithDek(
        vaultDir: String,
        dekBytes: ByteArray,
        nowUtcMs: Long,
        localOffsetMinutes: Int
    ): ByteArray
    @JvmStatic external fun nativeImportVault(
        vaultDir: String,
        backupBytes: ByteArray,
        passphraseBytes: ByteArray,
        nowUtcMs: Long,
        localOffsetMinutes: Int
    ): ByteArray
    @JvmStatic external fun nativeExportDekForBio(handle: Long): ByteArray
    @JvmStatic external fun nativeChangePassphrase(
        handle: Long,
        oldPassphraseBytes: ByteArray,
        newPassphraseBytes: ByteArray
    ): ByteArray
    @JvmStatic external fun nativeLock(handle: Long): ByteArray
    @JvmStatic external fun nativeQueryRecords(handle: Long, filterJson: String): ByteArray
    @JvmStatic external fun nativeGetRecordDetail(handle: Long, recordId: String): ByteArray
    @JvmStatic external fun nativeRevealSecret(
        handle: Long,
        recordId: String,
        fieldName: String
    ): ByteArray
    @JvmStatic external fun nativeUpsertRecord(
        handle: Long,
        recordJson: String,
        nowUtcMs: Long,
        localOffsetMinutes: Int
    ): ByteArray
    @JvmStatic external fun nativeDeleteRecord(
        handle: Long,
        recordId: String,
        hardDelete: Boolean,
        nowUtcMs: Long,
        localOffsetMinutes: Int
    ): ByteArray
    @JvmStatic external fun nativeEvaluateExpiryQueue(
        handle: Long,
        localDateIso: String,
        localOffsetMinutes: Int,
        nowUtcMs: Long
    ): ByteArray
    @JvmStatic external fun nativeAckExpiryReminder(
        handle: Long,
        recordId: String,
        actionJson: String,
        localDateIso: String,
        localOffsetMinutes: Int,
        nowUtcMs: Long
    ): ByteArray
    @JvmStatic external fun nativeReconcileManifest(handle: Long, manifestJson: String): ByteArray
    @JvmStatic external fun nativeHandleBridgeRpc(
        vaultDir: String,
        rpcRequestJson: String,
        bridgeContextJson: String
    ): ByteArray
    @JvmStatic external fun nativeManageBridgePeers(
        currentPeersJson: String,
        actionJson: String
    ): ByteArray
    @JvmStatic external fun nativeDrainConflicts(handle: Long): ByteArray
    @JvmStatic external fun nativeResolveConflict(
        handle: Long,
        resolutionJson: String,
        nowUtcMs: Long,
        localOffsetMinutes: Int
    ): ByteArray
    @JvmStatic external fun nativeSweepReminders(
        vaultDir: String,
        localDateIso: String,
        localOffsetMinutes: Int,
        nowUtcMs: Long
    ): ByteArray
}
