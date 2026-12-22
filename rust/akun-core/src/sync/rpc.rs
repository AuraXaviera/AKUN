use base64::engine::general_purpose::{STANDARD as B64, URL_SAFE_NO_PAD as B64_URL};
use base64::Engine;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::path::Path;
use zeroize::Zeroizing;

use crate::crypto::bridge_channel::{open_body, seal_body, Direction, Exchange};
use crate::crypto::hmac_auth::{sha256_hex, verify_bridge_signature};
use crate::crypto::kdf::generate_random_bytes;
use crate::crypto::sealed_inbox::{append_sealed_frame, count_sealed_frames, seal_frame};
use crate::error::{AkunError, AkunResult};
use crate::model::{
    BridgePeer, BridgePeerAction, BridgePeersStore, BridgeRequestContext, QueryFilter,
};
use crate::sync::dedup::{apply_sync_operation, validate_write};
use crate::vault::schema::{run_bounded_pruning, SCHEMA_VERSION};
use crate::vault::session::{
    new_uuid_v7, read_vault_header_only, sealed_inbox_path, VaultSession,
};

pub const MAX_REPLAY_NONCES: usize = 1024;
pub const TIMESTAMP_WINDOW_SEC: i64 = 300;
pub const NONCE_FLOOR_SKEW_GRACE_SEC: i64 = 30;
pub const MAX_REQ_PER_SEC: usize = 20;
pub const MAX_CONSECUTIVE_AUTH_FAILURES: u32 = 5;
pub const AUTH_LOCKOUT_MS: i64 = 60_000;
pub const MAX_BRIDGE_LIST_LIMIT: i64 = 100;

#[derive(Debug, Default)]
pub struct ReplayNonceCache {
    entries: VecDeque<(String, String, i64)>, // (client_id, nonce, seen_utc_sec)
}

impl ReplayNonceCache {
    pub fn check_and_record(
        &mut self,
        client_id: &str,
        nonce: &str,
        now_utc_sec: i64,
    ) -> AkunResult<()> {
        // Evict entries older than 300s
        while let Some((_, _, ts)) = self.entries.front() {
            if now_utc_sec.saturating_sub(*ts) > TIMESTAMP_WINDOW_SEC {
                self.entries.pop_front();
            } else {
                break;
            }
        }
        if self
            .entries
            .iter()
            .any(|(c, n, _)| c == client_id && n == nonce)
        {
            return Err(AkunError::BridgeNonceReplayed(
                "Request nonce has already been used within the 300s replay window.".into(),
            ));
        }
        if self.entries.len() >= MAX_REPLAY_NONCES {
            self.entries.pop_front();
        }
        self.entries
            .push_back((client_id.to_string(), nonce.to_string(), now_utc_sec));
        Ok(())
    }

    pub fn clear(&mut self) {
        self.entries.clear();
    }
}

#[derive(Debug, Default)]
pub struct RateLimiter {
    recent_req_ms: VecDeque<i64>,
    consecutive_auth_failures: u32,
    lockout_until_ms: i64,
}

impl RateLimiter {
    pub fn check_rate_limit(&mut self, now_utc_ms: i64) -> AkunResult<()> {
        if now_utc_ms < self.lockout_until_ms {
            return Err(AkunError::BridgeRateLimited(
                "Bridge temporarily locked out after consecutive authentication failures. Wait 60 seconds.".into(),
            ));
        }
        while let Some(&ts) = self.recent_req_ms.front() {
            if now_utc_ms.saturating_sub(ts) >= 1_000 {
                self.recent_req_ms.pop_front();
            } else {
                break;
            }
        }
        if self.recent_req_ms.len() >= MAX_REQ_PER_SEC {
            return Err(AkunError::BridgeRateLimited(
                "Bridge rate limit exceeded (20 requests/second).".into(),
            ));
        }
        self.recent_req_ms.push_back(now_utc_ms);
        Ok(())
    }

    pub fn record_auth_failure(&mut self, now_utc_ms: i64) {
        self.consecutive_auth_failures = self.consecutive_auth_failures.saturating_add(1);
        if self.consecutive_auth_failures >= MAX_CONSECUTIVE_AUTH_FAILURES {
            self.lockout_until_ms = now_utc_ms + AUTH_LOCKOUT_MS;
            self.consecutive_auth_failures = 0;
        }
    }

    pub fn record_auth_success(&mut self) {
        self.consecutive_auth_failures = 0;
    }

    pub fn clear(&mut self) {
        self.recent_req_ms.clear();
        self.consecutive_auth_failures = 0;
        self.lockout_until_ms = 0;
    }
}

/// Pure JSON transform for `nativeManageBridgePeers` (works locked or unlocked).
pub fn manage_bridge_peers(current_peers_json: &str, action_json: &str) -> AkunResult<Value> {
    let mut store: BridgePeersStore = if current_peers_json.trim().is_empty() {
        BridgePeersStore::default()
    } else {
        serde_json::from_str(current_peers_json).map_err(|_| {
            AkunError::InvalidRpcRequest("Malformed bridge peers JSON payload.".into())
        })?
    };

    let action: BridgePeerAction = serde_json::from_str(action_json).map_err(|_| {
        AkunError::InvalidRpcRequest("Invalid bridge peer management action.".into())
    })?;

    let result = match action {
        BridgePeerAction::Pair {
            label,
            now_utc_sec,
            port,
        } => {
            let client_id = new_uuid_v7();
            let secret = generate_random_bytes::<32>();
            let secret_b64 = B64.encode(secret.as_ref());
            let secret_url = B64_URL.encode(secret.as_ref());
            let clean_label = if label.trim().is_empty() {
                "Paired PC".to_string()
            } else {
                label.trim().to_string()
            };
            let fp_hash = sha256_hex(format!("{}:{}", client_id, secret_b64).as_bytes());
            let fp_num = u32::from_str_radix(&fp_hash[0..8], 16).unwrap_or(0) % 1_000_000;
            let fingerprint = format!("{:06}", fp_num);

            store.peers.push(BridgePeer {
                client_id: client_id.clone(),
                hmac_secret_b64: secret_b64.clone(),
                label: clean_label.clone(),
                paired_at_utc: now_utc_sec,
                last_seen_utc: None,
                revoked: false,
            });
            let pairing_uri = format!(
                "akun-pair://v1?id={}&secret={}&port={}",
                client_id, secret_url, port
            );
            json!({
                "client_id": client_id,
                "label": clean_label,
                "fingerprint": fingerprint,
                "pairing_uri": pairing_uri,
                "hmac_secret_b64": secret_b64
            })
        }
        BridgePeerAction::Revoke { client_id } => {
            let mut found = false;
            for peer in &mut store.peers {
                if peer.client_id == client_id {
                    peer.revoked = true;
                    found = true;
                }
            }
            if !found {
                return Err(AkunError::RecordNotFound("Bridge peer not found.".into()));
            }
            json!({ "revoked": true, "client_id": client_id })
        }
        BridgePeerAction::List => {
            let list: Vec<Value> = store
                .peers
                .iter()
                .map(|p| {
                    json!({
                        "client_id": p.client_id,
                        "label": p.label,
                        "paired_at_utc": p.paired_at_utc,
                        "last_seen_utc": p.last_seen_utc,
                        "revoked": p.revoked
                    })
                })
                .collect();
            json!({ "peers": list, "nonce_window_floor_utc": store.nonce_window_floor_utc })
        }
        BridgePeerAction::AdvanceNonceFloor { now_utc_sec } => {
            let candidate = now_utc_sec.saturating_sub(NONCE_FLOOR_SKEW_GRACE_SEC);
            store.nonce_window_floor_utc = store.nonce_window_floor_utc.max(candidate);
            json!({ "nonce_window_floor_utc": store.nonce_window_floor_utc })
        }
    };

    let updated_peers_json = serde_json::to_string(&store)
        .map_err(|_| AkunError::StorageIoError("Failed to serialize updated peers.".into()))?;

    Ok(json!({
        "updated_peers_json": updated_peers_json,
        "result": result
    }))
}

#[derive(Debug, Clone)]
pub struct BridgeRpcResponse {
    pub http_status: u16,
    pub jsonrpc_body: String,
    /// True when records may have changed, so the app should reschedule reminders.
    pub vault_changed: bool,
}

pub fn handle_bridge_rpc(
    vault_dir: &Path,
    session_opt: &mut Option<VaultSession>,
    nonce_cache: &mut ReplayNonceCache,
    rate_limiter: &mut RateLimiter,
    rpc_request_json: &str,
    ctx: &BridgeRequestContext,
) -> BridgeRpcResponse {
    // 1. Rate limit & lockout check
    if let Err(e) = rate_limiter.check_rate_limit(ctx.now_utc_ms) {
        return rpc_error_response(&Value::Null, e);
    }

    // 2. Authenticate HMAC-SHA256 + timestamp + revocation + replay nonce
    let secret = match authenticate_bridge_request(rpc_request_json, ctx, nonce_cache, rate_limiter)
    {
        Ok(s) => s,
        Err(e) => return rpc_error_response(&Value::Null, e),
    };

    // 3. Decrypt. From here on the caller is known, so every answer is encrypted as well.
    let exchange = Exchange {
        client_id: &ctx.client_id,
        timestamp_utc: ctx.timestamp_utc,
        nonce: &ctx.nonce,
    };
    let envelope: Value = serde_json::from_str(rpc_request_json).unwrap_or(Value::Null);
    let plaintext = match open_body(&secret, Direction::Request, exchange, &envelope) {
        Ok(p) => p,
        Err(e) => return rpc_error_response(&Value::Null, e),
    };
    let mut resp = handle_plaintext_rpc(vault_dir, session_opt, &plaintext, ctx);
    match seal_body(&secret, Direction::Response, exchange, &resp.jsonrpc_body) {
        Ok(sealed) => {
            resp.jsonrpc_body = sealed;
            resp
        }
        Err(e) => rpc_error_response(&Value::Null, e),
    }
}

fn handle_plaintext_rpc(
    vault_dir: &Path,
    session_opt: &mut Option<VaultSession>,
    rpc_json: &str,
    ctx: &BridgeRequestContext,
) -> BridgeRpcResponse {
    let Ok(rpc_val) = serde_json::from_str::<Value>(rpc_json) else {
        return rpc_error_response(
            &Value::Null,
            AkunError::InvalidRpcRequest("Malformed JSON-RPC 2.0 request body.".into()),
        );
    };
    let rpc_id = rpc_val.get("id").cloned().unwrap_or(Value::Null);
    let Some(method) = rpc_val.get("method").and_then(|v| v.as_str()) else {
        return rpc_error_response(
            &rpc_id,
            AkunError::InvalidRpcRequest("JSON-RPC request missing 'method'.".into()),
        );
    };
    let params = rpc_val
        .get("params")
        .cloned()
        .unwrap_or_else(|| json!({}));

    let vault_changed = session_opt.is_some()
        && matches!(
            method,
            "upsert_credential" | "link_esim" | "upsert_subscription" | "upsert_note" | "batch_sync"
        );
    match dispatch_rpc_method(vault_dir, session_opt, method, &params, ctx) {
        Ok(res_val) => BridgeRpcResponse {
            http_status: 200,
            jsonrpc_body: json!({
                "jsonrpc": "2.0",
                "id": rpc_id,
                "result": res_val
            })
            .to_string(),
            vault_changed,
        },
        Err(e) => rpc_error_response(&rpc_id, e),
    }
}

/// Returns the peer's shared secret once the request is proven to come from it.
fn authenticate_bridge_request(
    rpc_request_json: &str,
    ctx: &BridgeRequestContext,
    nonce_cache: &mut ReplayNonceCache,
    rate_limiter: &mut RateLimiter,
) -> AkunResult<Zeroizing<Vec<u8>>> {
    let store: BridgePeersStore = if ctx.decrypted_peers_json.trim().is_empty() {
        BridgePeersStore::default()
    } else {
        serde_json::from_str(&ctx.decrypted_peers_json).map_err(|_| {
            rate_limiter.record_auth_failure(ctx.now_utc_ms);
            AkunError::BridgeAuthFailed("Failed to read paired peer store.".into())
        })?
    };

    let peer = store
        .peers
        .iter()
        .find(|p| p.client_id == ctx.client_id)
        .ok_or_else(|| {
            rate_limiter.record_auth_failure(ctx.now_utc_ms);
            AkunError::BridgeAuthFailed("Unknown or unpaired bridge client_id.".into())
        })?;

    if peer.revoked {
        rate_limiter.record_auth_failure(ctx.now_utc_ms);
        return Err(AkunError::BridgePeerRevoked(
            "This PC client has been revoked inside AKUN.".into(),
        ));
    }

    let now_utc_sec = ctx.now_utc_ms.div_euclid(1000);
    if (now_utc_sec - ctx.timestamp_utc).abs() > TIMESTAMP_WINDOW_SEC
        || ctx.timestamp_utc < store.nonce_window_floor_utc
    {
        rate_limiter.record_auth_failure(ctx.now_utc_ms);
        return Err(AkunError::BridgeTimestampExpired(
            "Request timestamp is outside the permitted 300s window or predates bridge restart floor.".into(),
        ));
    }

    let actual_body_sha = sha256_hex(rpc_request_json.as_bytes());
    if !actual_body_sha.eq_ignore_ascii_case(&ctx.body_sha256_hex) {
        rate_limiter.record_auth_failure(ctx.now_utc_ms);
        return Err(AkunError::BridgeAuthFailed(
            "Request body SHA-256 digest mismatch.".into(),
        ));
    }

    let secret_bytes = B64.decode(&peer.hmac_secret_b64).map(Zeroizing::new).map_err(|_| {
        rate_limiter.record_auth_failure(ctx.now_utc_ms);
        AkunError::BridgeAuthFailed("Corrupt peer HMAC secret.".into())
    })?;

    if !verify_bridge_signature(
        &secret_bytes,
        ctx.timestamp_utc,
        &ctx.nonce,
        &ctx.client_id,
        &actual_body_sha,
        &ctx.signature_hex,
    ) {
        rate_limiter.record_auth_failure(ctx.now_utc_ms);
        return Err(AkunError::BridgeAuthFailed(
            "Invalid HMAC-SHA256 request signature.".into(),
        ));
    }

    if ctx.nonce.len() < 16 {
        rate_limiter.record_auth_failure(ctx.now_utc_ms);
        return Err(AkunError::BridgeAuthFailed("Invalid request nonce.".into()));
    }

    nonce_cache.check_and_record(&ctx.client_id, &ctx.nonce, now_utc_sec)?;
    rate_limiter.record_auth_success();
    Ok(secret_bytes)
}

fn dispatch_rpc_method(
    vault_dir: &Path,
    session_opt: &mut Option<VaultSession>,
    method: &str,
    params: &Value,
    ctx: &BridgeRequestContext,
) -> AkunResult<Value> {
    match method {
        "vault_status" => {
            let (sealed_count, _) = count_sealed_frames(&sealed_inbox_path(vault_dir))?;
            match session_opt.as_ref() {
                Some(sess) => {
                    let pending_conflicts = sess.count_pending_conflicts()?;
                    Ok(json!({
                        "locked": false,
                        "bridge_authenticated": true,
                        "schema_version": SCHEMA_VERSION,
                        "allow_secret_read_active": ctx.allow_secret_read_active,
                        "allow_secret_read_ttl_sec": ctx.allow_secret_read_ttl_sec,
                        "sealed_queue_count": sealed_count,
                        "pending_conflicts": pending_conflicts
                    }))
                }
                None => Ok(json!({
                    "locked": true,
                    "bridge_authenticated": true,
                    "schema_version": SCHEMA_VERSION,
                    "allow_secret_read_active": false,
                    "allow_secret_read_ttl_sec": 0,
                    "sealed_queue_count": sealed_count,
                    "pending_conflicts": Value::Null
                })),
            }
        }
        "list_records" => {
            let sess = session_opt.as_ref().ok_or_else(|| {
                AkunError::LockedReadDenied(
                    "Vault is locked. Unlock AKUN on your phone to list records.".into(),
                )
            })?;
            let mut filter: QueryFilter = serde_json::from_value(params.clone()).map_err(|_| {
                AkunError::InvalidRpcRequest("Invalid list_records filter.".into())
            })?;
            filter.limit = filter.limit.clamp(1, MAX_BRIDGE_LIST_LIMIT);
            let items = sess.query_records(&filter)?;
            Ok(json!({ "records": items }))
        }
        "get_record" => {
            let sess = session_opt.as_ref().ok_or_else(|| {
                AkunError::LockedReadDenied(
                    "Vault is locked. Unlock AKUN on your phone to read records.".into(),
                )
            })?;
            let record_id = params
                .get("record_id")
                .and_then(|v| v.as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| AkunError::InvalidRpcRequest("get_record requires record_id.".into()))?;
            let include_secrets = params
                .get("include_secrets")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            if include_secrets && !ctx.allow_secret_read_active {
                return Err(AkunError::SecretReadDisabled(
                    "Allow Secret Read is OFF on the phone. Enable the temporary toggle in AKUN Bridge to read secrets.".into(),
                ));
            }
            let detail = sess.get_record_detail(record_id, include_secrets)?;
            Ok(serde_json::to_value(detail).unwrap_or(Value::Null))
        }
        "list_expiring" => {
            let sess = session_opt.as_mut().ok_or_else(|| {
                AkunError::LockedReadDenied(
                    "Vault is locked. Unlock AKUN on your phone to list expiring subscriptions.".into(),
                )
            })?;
            let days_ahead = params
                .get("days_ahead")
                .and_then(|v| v.as_i64())
                .unwrap_or(30);
            let queue = sess.evaluate_expiry_queue(
                &ctx.local_date_iso,
                ctx.local_offset_minutes,
                ctx.now_utc_ms,
                false,
            )?;
            let filtered: Vec<_> = queue
                .into_iter()
                .filter(|i| i.days_remaining <= days_ahead)
                .collect();
            Ok(json!({ "items": filtered }))
        }
        "upsert_credential" | "link_esim" | "upsert_subscription" | "upsert_note" => {
            if let Some(sess) = session_opt.as_mut() {
                let outcome = apply_sync_operation(
                    sess,
                    &ctx.client_id,
                    method,
                    params,
                    ctx.now_utc_ms,
                    &ctx.local_date_iso,
                    ctx.local_offset_minutes,
                    true,
                )?;
                Ok(outcome.to_json(method == "link_esim"))
            } else {
                let idem = params
                    .get("idempotency_key")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| {
                        AkunError::InvalidRpcRequest("Write operation requires idempotency_key.".into())
                    })?;
                let sealed_count =
                    enqueue_sealed_operation(vault_dir, ctx, idem, method, params)?;
                Ok(json!({
                    "status": "sealed_queued",
                    "vault_locked": true,
                    "sealed_queue_count": sealed_count
                }))
            }
        }
        "batch_sync" => {
            let batch_key = params
                .get("batch_idempotency_key")
                .and_then(|v| v.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| {
                    AkunError::InvalidRpcRequest("batch_sync requires batch_idempotency_key.".into())
                })?;
            let items = params
                .get("items")
                .and_then(|v| v.as_array())
                .ok_or_else(|| AkunError::InvalidRpcRequest("batch_sync requires items array.".into()))?;
            if items.is_empty() || items.len() > 100 {
                return Err(AkunError::InvalidRpcRequest(
                    "batch_sync accepts between 1 and 100 items.".into(),
                ));
            }

            if let Some(sess) = session_opt.as_mut() {
                let mut results = Vec::with_capacity(items.len());
                for item in items {
                    let op = item.get("op").and_then(|v| v.as_str()).unwrap_or("");
                    let item_params = item.get("params").cloned().unwrap_or_else(|| json!({}));
                    let item_key = item_params
                        .get("idempotency_key")
                        .and_then(|v| v.as_str())
                        .unwrap_or("");
                    match apply_sync_operation(
                        sess,
                        &ctx.client_id,
                        op,
                        &item_params,
                        ctx.now_utc_ms,
                        &ctx.local_date_iso,
                        ctx.local_offset_minutes,
                        false,
                    ) {
                        Ok(out) => {
                            let mut v = out.to_json(op == "link_esim");
                            if let Some(obj) = v.as_object_mut() {
                                obj.insert("idempotency_key".into(), json!(item_key));
                            }
                            results.push(v);
                        }
                        Err(e) => {
                            results.push(json!({
                                "idempotency_key": item_key,
                                "status": "error",
                                "error": e.to_payload()
                            }));
                        }
                    }
                }
                // Replays are deduplicated by the key of each item. The batch key is kept for the
                // record only, prefixed so it can never be mistaken for an item key.
                let _ = sess.conn.execute(
                    "INSERT OR IGNORE INTO sync_idempotency_log (idempotency_key, client_id, applied_at_utc, result_record_id, result_status)
                     VALUES (?1, ?2, ?3, NULL, 'batch_committed')",
                    rusqlite::params![format!("batch:{}", batch_key), ctx.client_id, ctx.now_utc_ms],
                );
                sess.write_audit(
                    "sync_batch",
                    None,
                    &format!("bridge:{}", ctx.client_id),
                    &format!("Applied batch_sync with {} items", items.len()),
                    ctx.now_utc_ms,
                )?;
                run_bounded_pruning(&sess.conn, ctx.now_utc_ms)?;
                sess.persist_vault_atomic()?;
                sess.write_reminder_manifest(
                    &ctx.local_date_iso,
                    ctx.local_offset_minutes,
                    ctx.now_utc_ms,
                )?;
                Ok(json!({ "vault_locked": false, "results": results }))
            } else {
                let mut results = Vec::with_capacity(items.len());
                for item in items {
                    let op = item.get("op").and_then(|v| v.as_str()).unwrap_or("");
                    let item_params = item.get("params").cloned().unwrap_or_else(|| json!({}));
                    let item_key = item_params
                        .get("idempotency_key")
                        .and_then(|v| v.as_str())
                        .map(str::trim)
                        .filter(|s| !s.is_empty());
                    match item_key {
                        Some(idem) => {
                            match enqueue_sealed_operation(vault_dir, ctx, idem, op, &item_params) {
                                Ok(count) => results.push(json!({
                                    "idempotency_key": idem,
                                    "status": "sealed_queued",
                                    "sealed_queue_count": count
                                })),
                                // Items queued before this one stay queued, so report per item.
                                Err(e) => results.push(json!({
                                    "idempotency_key": idem,
                                    "status": "error",
                                    "error": e.to_payload()
                                })),
                            }
                        }
                        None => results.push(json!({
                            "status": "error",
                            "error": AkunError::InvalidRpcRequest("Batch item missing idempotency_key.".into()).to_payload()
                        })),
                    }
                }
                Ok(json!({ "vault_locked": true, "results": results }))
            }
        }
        _ => Err(AkunError::InvalidRpcRequest(format!(
            "Unknown JSON-RPC method '{}'.",
            method
        ))),
    }
}

fn enqueue_sealed_operation(
    vault_dir: &Path,
    ctx: &BridgeRequestContext,
    idempotency_key: &str,
    op: &str,
    params: &Value,
) -> AkunResult<usize> {
    validate_write(
        &ctx.client_id,
        op,
        params,
        ctx.now_utc_ms,
        &ctx.local_date_iso,
        ctx.local_offset_minutes,
    )?;
    let header = read_vault_header_only(vault_dir)?;
    let inner = json!({
        "client_id": ctx.client_id,
        "idempotency_key": idempotency_key,
        "op": op,
        "params": params
    })
    .to_string();
    let frame = seal_frame(
        &header.sealed_pub,
        &ctx.client_id,
        idempotency_key,
        ctx.now_utc_ms,
        &inner,
    )?;
    append_sealed_frame(&sealed_inbox_path(vault_dir), &frame)
}

fn rpc_error_response(id: &Value, err: AkunError) -> BridgeRpcResponse {
    BridgeRpcResponse {
        http_status: err.http_status(),
        jsonrpc_body: json!({
            "jsonrpc": "2.0",
            "id": id,
            "error": {
                "code": err.jsonrpc_code(),
                "message": err.message(),
                "data": err.to_payload()
            }
        })
        .to_string(),
        vault_changed: false,
    }
}
