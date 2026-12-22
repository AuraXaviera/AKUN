pub mod envelope;
pub mod secret_jni;

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock};

use akun_core::error::{AkunError, AkunResult};
use akun_core::model::{
    BridgeRequestContext, ConflictResolutionRequest, ExpiryAckAction, QueryFilter, SourceOrigin,
    UpsertRecordRequest,
};
use akun_core::sync::rpc::{handle_bridge_rpc, manage_bridge_peers, RateLimiter, ReplayNonceCache};
use akun_core::vault::session::{
    init_env, sweep_reminder_manifest, vault_exists, UnlockSummary, VaultSession,
};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};
use zeroize::Zeroizing;

use crate::envelope::{binary_secret_err, binary_secret_ok, json_err, json_ok};
use crate::secret_jni::{bytes_to_jbytearray, jbytearray_to_zeroizing, jstring_to_rust};

struct ActiveSession {
    handle: i64,
    session: VaultSession,
}

#[derive(Default)]
struct CoreState {
    active: Option<ActiveSession>,
    nonce_cache: ReplayNonceCache,
    rate_limiter: RateLimiter,
}

static CORE_STATE: OnceLock<Mutex<CoreState>> = OnceLock::new();
static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

/// Locks the core state. If a panic interrupted an earlier call, the open session may be half
/// updated, so it is dropped: the vault fails closed (locked) instead of staying unusable.
fn state_lock() -> MutexGuard<'static, CoreState> {
    let mutex = CORE_STATE.get_or_init(|| Mutex::new(CoreState::default()));
    mutex.lock().unwrap_or_else(|poisoned| {
        mutex.clear_poison();
        let mut guard = poisoned.into_inner();
        guard.active = None;
        guard
    })
}

fn next_handle() -> i64 {
    NEXT_HANDLE.fetch_add(1, Ordering::SeqCst)
}

fn guard_json<F>(f: F) -> Vec<u8>
where
    F: FnOnce() -> AkunResult<Value>,
{
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(v)) => json_ok(v),
        Ok(Err(e)) => json_err(&e),
        Err(_) => json_err(&AkunError::InternalPanicPrevented(
            "Internal error prevented across native boundary.".into(),
        )),
    }
}

fn guard_binary<F>(f: F) -> Vec<u8>
where
    F: FnOnce() -> AkunResult<Zeroizing<Vec<u8>>>,
{
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(bytes)) => binary_secret_ok(&bytes),
        Ok(Err(e)) => binary_secret_err(&e),
        Err(_) => binary_secret_err(&AkunError::InternalPanicPrevented(
            "Internal error prevented across native boundary.".into(),
        )),
    }
}

fn with_session<T, F>(handle: i64, f: F) -> AkunResult<T>
where
    F: FnOnce(&mut VaultSession) -> AkunResult<T>,
{
    if handle <= 0 {
        return Err(AkunError::VaultLocked("Vault is locked.".into()));
    }
    let mut guard = state_lock();
    match guard.active.as_mut() {
        Some(active) if active.handle == handle => f(&mut active.session),
        Some(_) => Err(AkunError::InvalidHandle(
            "Session handle is no longer valid.".into(),
        )),
        None => Err(AkunError::VaultLocked("Vault is locked.".into())),
    }
}

// =========================================================================
// Pure-Rust testable dispatch layer (called by JNI and unit tests FFI-01..04)
// =========================================================================

/// Applies to new passphrases only, so existing vaults always stay openable.
pub const MIN_PASSPHRASE_CHARS: usize = 10;

fn require_strong_passphrase(passphrase: &[u8]) -> AkunResult<()> {
    let chars = std::str::from_utf8(passphrase).map_or(0, |s| s.chars().count());
    if chars < MIN_PASSPHRASE_CHARS {
        return Err(AkunError::InvalidPassphrase(format!(
            "Use at least {} characters for your master passphrase.",
            MIN_PASSPHRASE_CHARS
        )));
    }
    Ok(())
}

fn activate(guard: &mut CoreState, session: VaultSession, summary: UnlockSummary) -> Value {
    let handle = next_handle();
    guard.active = Some(ActiveSession { handle, session });
    json!({
        "handle": handle,
        "pending_sealed_count": summary.pending_sealed_count,
        "pending_conflicts": summary.pending_conflicts,
        "warning": summary.warning,
        "sealed_pub_b64": summary.sealed_pub_b64,
        "biometric_flag_set": summary.biometric_flag_set
    })
}

pub fn core_init_env(vault_dir: &str) -> Vec<u8> {
    guard_json(|| {
        let res = init_env(Path::new(vault_dir))?;
        Ok(serde_json::to_value(res).unwrap_or(Value::Null))
    })
}

pub fn core_vault_exists(vault_dir: &str) -> bool {
    catch_unwind(|| vault_exists(Path::new(vault_dir))).unwrap_or(false)
}

pub fn core_create_vault(
    vault_dir: &str,
    passphrase: &[u8],
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> Vec<u8> {
    guard_json(|| {
        require_strong_passphrase(passphrase)?;
        let mut guard = state_lock();
        let session =
            VaultSession::create(Path::new(vault_dir), passphrase, now_utc_ms, local_offset_minutes)?;
        let pub_b64 = base64_encode_pub(&session.header.sealed_pub);
        let handle = next_handle();
        guard.active = Some(ActiveSession { handle, session });
        Ok(json!({
            "handle": handle,
            "sealed_pub_b64": pub_b64
        }))
    })
}

// Unlocking applies and then deletes `sealed_inbox.akun`. The state lock is held for the whole
// step, so the bridge cannot append a write to a queue that is about to be removed.

pub fn core_unlock_with_passphrase(
    vault_dir: &str,
    passphrase: &[u8],
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> Vec<u8> {
    guard_json(|| {
        let mut guard = state_lock();
        let (session, summary) = VaultSession::unlock_with_passphrase(
            Path::new(vault_dir),
            passphrase,
            now_utc_ms,
            local_offset_minutes,
        )?;
        Ok(activate(&mut guard, session, summary))
    })
}

pub fn core_unlock_with_dek(
    vault_dir: &str,
    dek: &[u8],
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> Vec<u8> {
    guard_json(|| {
        let mut guard = state_lock();
        let (session, summary) = VaultSession::unlock_with_dek(
            Path::new(vault_dir),
            dek,
            now_utc_ms,
            local_offset_minutes,
        )?;
        Ok(activate(&mut guard, session, summary))
    })
}

pub fn core_import_vault(
    vault_dir: &str,
    backup: &[u8],
    passphrase: &[u8],
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> Vec<u8> {
    guard_json(|| {
        let mut guard = state_lock();
        let (session, summary) = VaultSession::import_backup(
            Path::new(vault_dir),
            backup,
            passphrase,
            now_utc_ms,
            local_offset_minutes,
        )?;
        Ok(activate(&mut guard, session, summary))
    })
}

pub fn core_export_dek_for_bio(handle: i64) -> Vec<u8> {
    guard_binary(|| {
        with_session(handle, |sess| {
            sess.set_biometric_flag(true)?;
            let dek = sess.export_dek_bytes();
            Ok(Zeroizing::new(dek.to_vec()))
        })
    })
}

pub fn core_change_passphrase(
    handle: i64,
    old_passphrase: &[u8],
    new_passphrase: &[u8],
) -> Vec<u8> {
    guard_json(|| {
        require_strong_passphrase(new_passphrase)?;
        with_session(handle, |sess| {
            sess.change_passphrase(old_passphrase, new_passphrase)?;
            Ok(json!({ "changed": true }))
        })
    })
}

pub fn core_lock(handle: i64) -> Vec<u8> {
    guard_json(|| {
        let mut guard = state_lock();
        if let Some(active) = guard.active.as_ref() {
            if handle <= 0 || active.handle == handle {
                guard.active = None;
            }
        }
        Ok(json!({ "locked": true }))
    })
}

pub fn core_query_records(handle: i64, filter_json: &str) -> Vec<u8> {
    guard_json(|| {
        let filter: QueryFilter = if filter_json.trim().is_empty() {
            QueryFilter {
                record_type: None,
                query: None,
                tag: None,
                include_archived: false,
                limit: 100,
                offset: 0,
            }
        } else {
            serde_json::from_str(filter_json)
                .map_err(|_| AkunError::InvalidRpcRequest("Malformed filterJson.".into()))?
        };
        with_session(handle, |sess| {
            let records = sess.query_records(&filter)?;
            Ok(json!({ "records": records }))
        })
    })
}

pub fn core_get_record_detail(handle: i64, record_id: &str) -> Vec<u8> {
    guard_json(|| {
        with_session(handle, |sess| {
            // UI detail view ALWAYS masks secrets; reveals go strictly through nativeRevealSecret.
            let detail = sess.get_record_detail(record_id, false)?;
            Ok(serde_json::to_value(detail).unwrap_or(Value::Null))
        })
    })
}

pub fn core_reveal_secret(handle: i64, record_id: &str, field_name: &str) -> Vec<u8> {
    guard_binary(|| with_session(handle, |sess| sess.reveal_secret(record_id, field_name)))
}

pub fn core_upsert_record(
    handle: i64,
    record_json: &str,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> Vec<u8> {
    guard_json(|| {
        let val: Value = serde_json::from_str(record_json)
            .map_err(|_| AkunError::InvalidRpcRequest("Malformed recordJson.".into()))?;
        // Support Undo restore via {"restore_archived_id": "..."}
        if let Some(restore_id) = val.get("restore_archived_id").and_then(|v| v.as_str()) {
            return with_session(handle, |sess| {
                sess.touch_activity(now_utc_ms);
                sess.restore_archived_record(restore_id, now_utc_ms, local_offset_minutes)?;
                Ok(json!({ "restored": true, "record_id": restore_id }))
            });
        }
        let req: UpsertRecordRequest = serde_json::from_value(val)
            .map_err(|_| AkunError::InvalidRpcRequest("Invalid UpsertRecordRequest fields.".into()))?;
        with_session(handle, |sess| {
            sess.touch_activity(now_utc_ms);
            let (record_id, revision) = sess.upsert_record_manual(
                &req,
                SourceOrigin::Manual,
                now_utc_ms,
                local_offset_minutes,
            )?;
            Ok(json!({ "record_id": record_id, "revision": revision }))
        })
    })
}

pub fn core_delete_record(
    handle: i64,
    record_id: &str,
    hard_delete: bool,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> Vec<u8> {
    guard_json(|| {
        with_session(handle, |sess| {
            sess.touch_activity(now_utc_ms);
            sess.delete_record(record_id, hard_delete, now_utc_ms, local_offset_minutes)?;
            Ok(json!({ "deleted": true, "record_id": record_id, "hard_delete": hard_delete }))
        })
    })
}

pub fn core_evaluate_expiry_queue(
    handle: i64,
    local_date_iso: &str,
    local_offset_minutes: i32,
    now_utc_ms: i64,
) -> Vec<u8> {
    guard_json(|| {
        with_session(handle, |sess| {
            sess.touch_activity(now_utc_ms);
            let items =
                sess.evaluate_expiry_queue(local_date_iso, local_offset_minutes, now_utc_ms, true)?;
            Ok(json!({ "items": items, "generation": sess.manifest_generation }))
        })
    })
}

pub fn core_ack_expiry_reminder(
    handle: i64,
    record_id: &str,
    action_json: &str,
    local_date_iso: &str,
    local_offset_minutes: i32,
    now_utc_ms: i64,
) -> Vec<u8> {
    guard_json(|| {
        let action: ExpiryAckAction = serde_json::from_str(action_json)
            .map_err(|_| AkunError::InvalidRpcRequest("Invalid expiry ack actionJson.".into()))?;
        with_session(handle, |sess| {
            sess.touch_activity(now_utc_ms);
            let updated = sess.ack_expiry_reminder(
                record_id,
                &action,
                local_date_iso,
                local_offset_minutes,
                now_utc_ms,
            )?;
            Ok(serde_json::to_value(updated).unwrap_or(Value::Null))
        })
    })
}

pub fn core_reconcile_manifest(handle: i64, manifest_json: &str) -> Vec<u8> {
    guard_json(|| {
        with_session(handle, |sess| {
            let val: Value = serde_json::from_str(manifest_json).unwrap_or(Value::Null);
            if let Some(bio) = val.get("biometric_flag_set").and_then(|v| v.as_bool()) {
                sess.set_biometric_flag(bio)?;
            }
            if val.get("items").is_some() {
                let now_ms = sess.last_activity_utc_ms;
                let mut gen = sess.reconcile_manifest(manifest_json, now_ms)?;
                sess.persist_vault_atomic()?;
                // Rewrite the schedule right away, so changed lead days apply to the next alert.
                if let (Some(date), Some(offset)) = (
                    val.get("local_date_iso").and_then(|v| v.as_str()),
                    val.get("local_offset_minutes").and_then(|v| v.as_i64()),
                ) {
                    gen = sess
                        .write_reminder_manifest(date, offset as i32, now_ms)?
                        .generation;
                }
                Ok(json!({ "reconciled": true, "generation": gen }))
            } else {
                Ok(json!({ "reconciled": true, "generation": sess.manifest_generation }))
            }
        })
    })
}

pub fn core_handle_bridge_rpc(
    vault_dir: &str,
    rpc_request_json: &str,
    bridge_context_json: &str,
) -> Vec<u8> {
    guard_json(|| {
        let ctx: BridgeRequestContext = serde_json::from_str(bridge_context_json)
            .map_err(|_| AkunError::InvalidRpcRequest("Malformed bridgeContextJson.".into()))?;
        let mut guard = state_lock();
        let CoreState {
            active,
            nonce_cache,
            rate_limiter,
        } = &mut *guard;
        let (saved_handle, mut owned_sess) = match active.take() {
            Some(a) => (Some(a.handle), Some(a.session)),
            None => (None, None),
        };

        let resp = handle_bridge_rpc(
            Path::new(vault_dir),
            &mut owned_sess,
            nonce_cache,
            rate_limiter,
            rpc_request_json,
            &ctx,
        );
        if let (Some(h), Some(s)) = (saved_handle, owned_sess) {
            *active = Some(ActiveSession {
                handle: h,
                session: s,
            });
        }
        Ok(json!({
            "http_status": resp.http_status,
            "jsonrpc_body": resp.jsonrpc_body,
            "vault_changed": resp.vault_changed
        }))
    })
}

pub fn core_manage_bridge_peers(current_peers_json: &str, action_json: &str) -> Vec<u8> {
    guard_json(|| manage_bridge_peers(current_peers_json, action_json))
}

pub fn core_drain_conflicts(handle: i64) -> Vec<u8> {
    guard_json(|| {
        with_session(handle, |sess| {
            let conflicts = sess.drain_conflicts()?;
            Ok(json!({ "conflicts": conflicts, "rejected": sess.list_rejected_ops()? }))
        })
    })
}

pub fn core_resolve_conflict(
    handle: i64,
    resolution_json: &str,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> Vec<u8> {
    guard_json(|| {
        let req: ConflictResolutionRequest = serde_json::from_str(resolution_json)
            .map_err(|_| AkunError::InvalidRpcRequest("Malformed resolutionJson.".into()))?;
        with_session(handle, |sess| {
            sess.touch_activity(now_utc_ms);
            let status = sess.resolve_conflict(&req, now_utc_ms, local_offset_minutes)?;
            Ok(json!({ "status": status, "conflict_id": req.conflict_id }))
        })
    })
}

pub fn core_sweep_reminders(
    vault_dir: &str,
    local_date_iso: &str,
    local_offset_minutes: i32,
    now_utc_ms: i64,
) -> Vec<u8> {
    guard_json(|| {
        let mut guard = state_lock();
        let res = sweep_reminder_manifest(
            Path::new(vault_dir),
            guard.active.as_mut().map(|a| &mut a.session),
            local_date_iso,
            local_offset_minutes,
            now_utc_ms,
        )?;
        Ok(json!({
            "triggers_to_fire": res.triggers_to_fire,
            "next_alarm_utc_ms": res.next_alarm_utc_ms,
            "lockscreen_private": res.lockscreen_private
        }))
    })
}

fn base64_encode_pub(bytes: &[u8; 32]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(44);
    let mut i = 0;
    while i < bytes.len() {
        let b0 = bytes[i] as u32;
        let b1 = if i + 1 < bytes.len() { bytes[i + 1] as u32 } else { 0 };
        let b2 = if i + 2 < bytes.len() { bytes[i + 2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(if i + 1 < bytes.len() {
            TABLE[((n >> 6) & 63) as usize] as char
        } else {
            '='
        });
        out.push(if i + 2 < bytes.len() {
            TABLE[(n & 63) as usize] as char
        } else {
            '='
        });
        i += 3;
    }
    out
}

// =========================================================================
// JNI Entrypoints (id.pribadi.akun.core.AkunNative)
// =========================================================================

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeInitEnv(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &vault_dir) {
        Ok(dir) => core_init_env(&dir),
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeVaultExists(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
) -> jboolean {
    match jstring_to_rust(&mut env, &vault_dir) {
        Ok(dir) if core_vault_exists(&dir) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeCreateVault(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
    passphrase_bytes: JByteArray,
    now_utc_ms: jlong,
    local_offset_minutes: jint,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &vault_dir),
        jbytearray_to_zeroizing(&env, &passphrase_bytes),
    ) {
        (Ok(dir), Ok(pass)) => core_create_vault(&dir, &pass, now_utc_ms, local_offset_minutes),
        (Err(e), _) | (_, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeUnlockWithPassphrase(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
    passphrase_bytes: JByteArray,
    now_utc_ms: jlong,
    local_offset_minutes: jint,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &vault_dir),
        jbytearray_to_zeroizing(&env, &passphrase_bytes),
    ) {
        (Ok(dir), Ok(pass)) => {
            core_unlock_with_passphrase(&dir, &pass, now_utc_ms, local_offset_minutes)
        }
        (Err(e), _) | (_, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeUnlockWithDek(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
    dek_bytes: JByteArray,
    now_utc_ms: jlong,
    local_offset_minutes: jint,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &vault_dir),
        jbytearray_to_zeroizing(&env, &dek_bytes),
    ) {
        (Ok(dir), Ok(dek)) => core_unlock_with_dek(&dir, &dek, now_utc_ms, local_offset_minutes),
        (Err(e), _) | (_, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeExportDekForBio(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    let out = Zeroizing::new(core_export_dek_for_bio(handle));
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeChangePassphrase(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    old_passphrase_bytes: JByteArray,
    new_passphrase_bytes: JByteArray,
) -> jbyteArray {
    let out = match (
        jbytearray_to_zeroizing(&env, &old_passphrase_bytes),
        jbytearray_to_zeroizing(&env, &new_passphrase_bytes),
    ) {
        (Ok(old_p), Ok(new_p)) => core_change_passphrase(handle, &old_p, &new_p),
        (Err(e), _) | (_, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeLock(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    let out = core_lock(handle);
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeImportVault(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
    backup_bytes: JByteArray,
    passphrase_bytes: JByteArray,
    now_utc_ms: jlong,
    local_offset_minutes: jint,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &vault_dir),
        jbytearray_to_zeroizing(&env, &backup_bytes),
        jbytearray_to_zeroizing(&env, &passphrase_bytes),
    ) {
        (Ok(dir), Ok(backup), Ok(pass)) => {
            core_import_vault(&dir, &backup, &pass, now_utc_ms, local_offset_minutes)
        }
        (Err(e), _, _) | (_, Err(e), _) | (_, _, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeQueryRecords(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    filter_json: JString,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &filter_json) {
        Ok(fj) => core_query_records(handle, &fj),
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeGetRecordDetail(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    record_id: JString,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &record_id) {
        Ok(rid) => core_get_record_detail(handle, &rid),
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeRevealSecret(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    record_id: JString,
    field_name: JString,
) -> jbyteArray {
    let out = Zeroizing::new(
        match (
            jstring_to_rust(&mut env, &record_id),
            jstring_to_rust(&mut env, &field_name),
        ) {
            (Ok(rid), Ok(fname)) => core_reveal_secret(handle, &rid, &fname),
            (Err(e), _) | (_, Err(e)) => binary_secret_err(&e),
        },
    );
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeUpsertRecord(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    record_json: JString,
    now_utc_ms: jlong,
    local_offset_minutes: jint,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &record_json) {
        Ok(rj) => {
            let rj_z = Zeroizing::new(rj);
            core_upsert_record(handle, &rj_z, now_utc_ms, local_offset_minutes)
        }
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeDeleteRecord(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    record_id: JString,
    hard_delete: jboolean,
    now_utc_ms: jlong,
    local_offset_minutes: jint,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &record_id) {
        Ok(rid) => core_delete_record(
            handle,
            &rid,
            hard_delete != JNI_FALSE,
            now_utc_ms,
            local_offset_minutes,
        ),
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeEvaluateExpiryQueue(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    local_date_iso: JString,
    local_offset_minutes: jint,
    now_utc_ms: jlong,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &local_date_iso) {
        Ok(ld) => core_evaluate_expiry_queue(handle, &ld, local_offset_minutes, now_utc_ms),
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeAckExpiryReminder(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    record_id: JString,
    action_json: JString,
    local_date_iso: JString,
    local_offset_minutes: jint,
    now_utc_ms: jlong,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &record_id),
        jstring_to_rust(&mut env, &action_json),
        jstring_to_rust(&mut env, &local_date_iso),
    ) {
        (Ok(rid), Ok(act), Ok(ld)) => {
            core_ack_expiry_reminder(handle, &rid, &act, &ld, local_offset_minutes, now_utc_ms)
        }
        (Err(e), _, _) | (_, Err(e), _) | (_, _, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeReconcileManifest(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    manifest_json: JString,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &manifest_json) {
        Ok(mj) => core_reconcile_manifest(handle, &mj),
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeHandleBridgeRpc(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
    rpc_request_json: JString,
    bridge_context_json: JString,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &vault_dir),
        jstring_to_rust(&mut env, &rpc_request_json),
        jstring_to_rust(&mut env, &bridge_context_json),
    ) {
        (Ok(dir), Ok(rpc), Ok(ctx)) => core_handle_bridge_rpc(&dir, &rpc, &ctx),
        (Err(e), _, _) | (_, Err(e), _) | (_, _, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeManageBridgePeers(
    mut env: JNIEnv,
    _class: JClass,
    current_peers_json: JString,
    action_json: JString,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &current_peers_json),
        jstring_to_rust(&mut env, &action_json),
    ) {
        (Ok(cur), Ok(act)) => core_manage_bridge_peers(&cur, &act),
        (Err(e), _) | (_, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeDrainConflicts(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    let out = core_drain_conflicts(handle);
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeResolveConflict(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    resolution_json: JString,
    now_utc_ms: jlong,
    local_offset_minutes: jint,
) -> jbyteArray {
    let out = match jstring_to_rust(&mut env, &resolution_json) {
        Ok(rj) => core_resolve_conflict(handle, &rj, now_utc_ms, local_offset_minutes),
        Err(e) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_nativeSweepReminders(
    mut env: JNIEnv,
    _class: JClass,
    vault_dir: JString,
    local_date_iso: JString,
    local_offset_minutes: jint,
    now_utc_ms: jlong,
) -> jbyteArray {
    let out = match (
        jstring_to_rust(&mut env, &vault_dir),
        jstring_to_rust(&mut env, &local_date_iso),
    ) {
        (Ok(dir), Ok(ld)) => core_sweep_reminders(&dir, &ld, local_offset_minutes, now_utc_ms),
        (Err(e), _) | (_, Err(e)) => json_err(&e),
    };
    bytes_to_jbytearray(&env, &out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::envelope::{BINARY_TAG_ERR, BINARY_TAG_OK};
    use serde_json::Value;
    use tempfile::tempdir;

    const NOW: i64 = 1_797_638_400_000;
    /// The core keeps one global session, so tests that open a vault cannot overlap.
    static SERIAL: Mutex<()> = Mutex::new(());

    #[test]
    fn ffi_02_and_03_binary_envelope_and_invalid_handle() {
        let _serial = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
        let dir = tempdir().unwrap();
        let dir_s = dir.path().to_str().unwrap();

        // FFI-03: invalid handle returns structured error envelope without panic
        let q_err: Value = serde_json::from_slice(&core_query_records(0, "{}")).unwrap();
        assert_eq!(q_err["ok"], false);
        assert_eq!(q_err["error"]["code"], "VAULT_LOCKED");

        let rev_err = core_reveal_secret(0, "bad-id", "password_secret");
        assert_eq!(rev_err[0], BINARY_TAG_ERR);
        let rev_err_json: Value = serde_json::from_slice(&rev_err[1..]).unwrap();
        assert_eq!(rev_err_json["error"]["code"], "VAULT_LOCKED");

        // Create vault, upsert credential, verify binary secret envelope [0x00][bytes]
        let created: Value =
            serde_json::from_slice(&core_create_vault(dir_s, b"Passphrase!9", 1_797_638_400_000, 420))
                .unwrap();
        assert_eq!(created["ok"], true);
        let handle = created["data"]["handle"].as_i64().unwrap();

        let up: Value = serde_json::from_slice(&core_upsert_record(
            handle,
            &json!({
                "record_type": "credential",
                "service_name": "Gmail",
                "email_or_username": "me@gmail.com",
                "password_secret": "TopSecret#1"
            })
            .to_string(),
            1_797_638_400_000,
            420,
        ))
        .unwrap();
        assert_eq!(up["ok"], true);
        let rid = up["data"]["record_id"].as_str().unwrap();

        // Detail masks password
        let detail: Value =
            serde_json::from_slice(&core_get_record_detail(handle, rid)).unwrap();
        assert!(detail["data"]["credential"]["password_secret"].is_null());

        // Reveal returns [0x00] + raw bytes
        let revealed = core_reveal_secret(handle, rid, "password_secret");
        assert_eq!(revealed[0], BINARY_TAG_OK);
        assert_eq!(&revealed[1..], b"TopSecret#1");

        // Export DEK returns [0x00] + 32 bytes
        let dek_env = core_export_dek_for_bio(handle);
        assert_eq!(dek_env[0], BINARY_TAG_OK);
        assert_eq!(dek_env.len(), 33);

        // Lock tears down session
        let locked: Value = serde_json::from_slice(&core_lock(handle)).unwrap();
        assert_eq!(locked["ok"], true);
        let after_lock: Value = serde_json::from_slice(&core_query_records(handle, "{}")).unwrap();
        assert_eq!(after_lock["error"]["code"], "VAULT_LOCKED");
    }
    #[test]
    fn a_panic_locks_the_vault_instead_of_bricking_the_core() {
        let _serial = SERIAL.lock().unwrap_or_else(|e| e.into_inner());
        let dir = tempdir().unwrap();
        let dir_s = dir.path().to_str().unwrap();
        let created: Value =
            serde_json::from_slice(&core_create_vault(dir_s, b"Passphrase!9", NOW, 420)).unwrap();
        let handle = created["data"]["handle"].as_i64().unwrap();

        let hook = std::panic::take_hook();
        std::panic::set_hook(Box::new(|_| {}));
        let out = guard_json(|| with_session(handle, |_| -> AkunResult<Value> { panic!("boom") }));
        std::panic::set_hook(hook);
        let out: Value = serde_json::from_slice(&out).unwrap();
        assert_eq!(out["error"]["code"], "INTERNAL_PANIC_PREVENTED");

        let q: Value = serde_json::from_slice(&core_query_records(handle, "{}")).unwrap();
        assert_eq!(q["error"]["code"], "VAULT_LOCKED");
        let again: Value =
            serde_json::from_slice(&core_unlock_with_passphrase(dir_s, b"Passphrase!9", NOW, 420))
                .unwrap();
        assert_eq!(again["ok"], true);
    }

    #[test]
    fn short_passphrases_are_refused_for_new_vaults() {
        let dir = tempdir().unwrap();
        let out: Value = serde_json::from_slice(&core_create_vault(
            dir.path().to_str().unwrap(),
            b"short",
            NOW,
            0,
        ))
        .unwrap();
        assert_eq!(out["error"]["code"], "INVALID_PASSPHRASE");
        assert!(!core_vault_exists(dir.path().to_str().unwrap()));
    }
}
