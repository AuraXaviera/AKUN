pub mod crypto;
pub mod error;
pub mod expiry;
pub mod model;
pub mod sync;
pub mod vault;

#[cfg(test)]
mod regression_tests;

#[cfg(test)]
mod tests {
    use crate::crypto::hmac_auth::{sha256_hex, sign_bridge_request};
    use crate::crypto::sealed_inbox::{append_sealed_frame, seal_frame, MAX_SEALED_INBOX_FRAMES};
    use crate::crypto::vault_format::VAULT_MAGIC;
    use crate::error::AkunError;
    use crate::expiry::calendar::{add_months_clamped, days_remaining, parse_iso_date};
    use crate::expiry::policy::evaluate_locked_manifest;
    use crate::model::{
        BridgeRequestContext, ConflictResolutionRequest, ExpiryAckAction, QueryFilter, RecordType,
        SourceOrigin, UpsertRecordRequest,
    };
    use crate::crypto::bridge_channel::{open_body, seal_body, Direction, Exchange};
    use crate::sync::rpc::{
        handle_bridge_rpc as handle_sealed_rpc, manage_bridge_peers, BridgeRpcResponse, RateLimiter,
        ReplayNonceCache,
    };
    use crate::vault::schema::run_bounded_pruning;
    use crate::vault::session::{
        reminder_manifest_path, sealed_inbox_path, vault_path, VaultSession,
    };
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine;
    use serde_json::json;
    use std::fs::{self, OpenOptions};
    use std::io::Write;
    use tempfile::tempdir;
    use zeroize::{Zeroize, Zeroizing};

    const TEST_NOW_MS: i64 = 1_797_638_400_000; // 2026-12-19T00:00:00Z
    const TEST_OFFSET_MIN: i32 = 420; // UTC+7
    const TEST_TODAY: &str = "2026-12-19";

    fn make_base_upsert(record_type: RecordType) -> UpsertRecordRequest {
        UpsertRecordRequest {
            record_id: None,
            record_type,
            title: None,
            notes: None,
            tags: None,
            match_by_title: false,
            service_name: None,
            service_domain: None,
            email_or_username: None,
            password_secret: None,
            totp_secret: None,
            recovery_notes: None,
            phone_number_e164: None,
            carrier_name: None,
            iccid: None,
            eid: None,
            plan_name: None,
            activated_at_utc: None,
            grace_days: None,
            provider_name: None,
            protocol: None,
            endpoint_host: None,
            plan_duration_days: None,
            plan_duration_months: None,
            billing_cycle_days: None,
            started_at_utc: None,
            expires_at_utc: None,
            expiry_local_date: None,
            auto_renew: None,
            config_secret: None,
            linked_account_id: None,
            linked_email: None,
            reminder_enabled: None,
            lead_days: None,
        }
    }

    #[test]
    fn ut_cry_01_roundtrip_and_aad_tamper_rejection() {
        let dir = tempdir().unwrap();
        let mut sess = VaultSession::create(dir.path(), b"MasterPass#1", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let mut req = make_base_upsert(RecordType::Note);
        req.title = Some("Recovery Seed".into());
        req.notes = Some("Keep safe".into());
        let (id, _) = sess.upsert_record_manual(&req, SourceOrigin::Manual, TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        drop(sess);

        // Valid unlock
        let (sess2, _) = VaultSession::unlock_with_passphrase(dir.path(), b"MasterPass#1", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let detail = sess2.get_record_detail(&id, false).unwrap();
        assert_eq!(detail.title, "Recovery Seed");
        drop(sess2);

        // Flip 1 bit in header byte 10 (flags) -> AAD mismatch
        let vp = vault_path(dir.path());
        let orig = fs::read(&vp).unwrap();
        assert_eq!(&orig[0..8], &VAULT_MAGIC);
        let mut tampered_hdr = orig.clone();
        tampered_hdr[10] ^= 0x01;
        fs::write(&vp, &tampered_hdr).unwrap();
        let err_hdr = VaultSession::unlock_with_passphrase(dir.path(), b"MasterPass#1", TEST_NOW_MS, TEST_OFFSET_MIN)
            .err()
            .unwrap();
        assert!(matches!(err_hdr, AkunError::InvalidPassphrase(_) | AkunError::HeaderCorruptOrTampered(_)));

        // Flip 1 bit in ciphertext body -> HeaderCorruptOrTampered
        let mut tampered_ct = orig;
        let last = tampered_ct.len() - 1;
        tampered_ct[last] ^= 0x80;
        fs::write(&vp, &tampered_ct).unwrap();
        let err_ct = VaultSession::unlock_with_passphrase(dir.path(), b"MasterPass#1", TEST_NOW_MS, TEST_OFFSET_MIN)
            .err()
            .unwrap();
        assert_eq!(err_ct.code(), "HEADER_CORRUPT_OR_TAMPERED");
    }

    #[test]
    fn ut_cry_02_wrong_passphrase() {
        let dir = tempdir().unwrap();
        let _sess = VaultSession::create(dir.path(), b"CorrectPass!2", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let err = VaultSession::unlock_with_passphrase(dir.path(), b"WrongPass", TEST_NOW_MS, TEST_OFFSET_MIN)
            .err()
            .unwrap();
        assert_eq!(err.code(), "INVALID_PASSPHRASE");
    }

    #[test]
    fn ut_cry_03_passphrase_rewrap_preserves_dek() {
        let dir = tempdir().unwrap();
        let mut sess = VaultSession::create(dir.path(), b"PassOne", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let dek_before = sess.export_dek_bytes();
        sess.change_passphrase(b"PassOne", b"PassTwo").unwrap();
        drop(sess);

        assert!(VaultSession::unlock_with_passphrase(dir.path(), b"PassOne", TEST_NOW_MS, TEST_OFFSET_MIN).is_err());
        let (_s2, _) = VaultSession::unlock_with_passphrase(dir.path(), b"PassTwo", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let (_s3, _) = VaultSession::unlock_with_dek(dir.path(), dek_before.as_ref(), TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
    }

    #[test]
    fn ut_cry_04_memory_zeroization() {
        let mut buf = Zeroizing::new([0xAAu8; 32]);
        buf.zeroize();
        assert!(buf.iter().all(|&b| b == 0));
    }

    #[test]
    fn ut_rel_01_byu_esim_and_ghost_vpn_fk_links_and_cascade() {
        let dir = tempdir().unwrap();
        let mut sess = VaultSession::create(dir.path(), b"Pass123", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();

        let mut g_req = make_base_upsert(RecordType::Credential);
        g_req.service_name = Some("Gmail".into());
        g_req.service_domain = Some("gmail.com".into());
        g_req.email_or_username = Some("user@gmail.com".into());
        g_req.password_secret = Some("GmailSecret!".into());
        let (g_id, _) = sess.upsert_record_manual(&g_req, SourceOrigin::Manual, TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();

        let mut e_req = make_base_upsert(RecordType::Esim);
        e_req.carrier_name = Some("by.U".into());
        e_req.phone_number_e164 = Some("+628515550199".into());
        e_req.linked_account_id = Some(g_id.clone());
        let (e_id, _) = sess.upsert_record_manual(&e_req, SourceOrigin::Manual, TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();

        let mut v_req = make_base_upsert(RecordType::VpnProxy);
        v_req.provider_name = Some("Ghost VPN".into());
        v_req.protocol = Some("WireGuard".into());
        v_req.linked_account_id = Some(g_id.clone());
        v_req.started_at_utc = Some(TEST_NOW_MS);
        v_req.plan_duration_months = Some(3);
        let (v_id, _) = sess.upsert_record_manual(&v_req, SourceOrigin::Manual, TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();

        // Reverse lookup on Gmail shows both by.U and Ghost VPN
        let g_detail = sess.get_record_detail(&g_id, false).unwrap();
        assert!(g_detail.credential.as_ref().unwrap().password_secret.is_none()); // masked!
        assert!(g_detail.credential.as_ref().unwrap().has_password);
        assert_eq!(g_detail.linked_services.len(), 2);

        // Reveal secret works via dedicated binary path
        let revealed = sess.reveal_secret(&g_id, "password_secret").unwrap();
        assert_eq!(revealed.as_slice(), b"GmailSecret!");

        // Hard deleting Gmail cascades credentials & sets linked_account_id = NULL on eSIM & VPN
        sess.delete_record(&g_id, true, TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let e_after = sess.get_record_detail(&e_id, false).unwrap();
        let v_after = sess.get_record_detail(&v_id, false).unwrap();
        assert!(e_after.esim.unwrap().linked_account_id.is_none());
        assert!(v_after.vpn_proxy.unwrap().linked_account_id.is_none());
    }

    #[test]
    fn ut_rel_02_bounded_pruning_caps() {
        let dir = tempdir().unwrap();
        let sess = VaultSession::create(dir.path(), b"Pass123", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();

        for i in 0..650 {
            sess.write_audit("record_upsert", None, "user", &format!("ev {}", i), TEST_NOW_MS + i)
                .unwrap();
        }
        for i in 0..1200 {
            sess.conn
                .execute(
                    "INSERT INTO sync_idempotency_log (idempotency_key, client_id, applied_at_utc, result_record_id, result_status)
                     VALUES (?1, 'c1', ?2, NULL, 'created')",
                    rusqlite::params![format!("k-{}", i), TEST_NOW_MS + i],
                )
                .unwrap();
        }

        run_bounded_pruning(&sess.conn, TEST_NOW_MS + 2000).unwrap();
        let a_cnt: i64 = sess.conn.query_row("SELECT COUNT(*) FROM audit_log", [], |r| r.get(0)).unwrap();
        let i_cnt: i64 = sess.conn.query_row("SELECT COUNT(*) FROM sync_idempotency_log", [], |r| r.get(0)).unwrap();
        assert!(a_cnt <= 500);
        assert!(i_cnt <= 1000);
    }

    #[test]
    fn ut_exp_01_calendar_month_clamping_and_leap_years() {
        assert_eq!(
            add_months_clamped(parse_iso_date("2024-01-31").unwrap(), 1).unwrap(),
            parse_iso_date("2024-02-29").unwrap()
        );
        assert_eq!(
            add_months_clamped(parse_iso_date("2025-01-31").unwrap(), 1).unwrap(),
            parse_iso_date("2025-02-28").unwrap()
        );
        assert_eq!(
            add_months_clamped(parse_iso_date("2024-02-29").unwrap(), 12).unwrap(),
            parse_iso_date("2025-02-28").unwrap()
        );
        let today = parse_iso_date("2026-12-19").unwrap();
        assert_eq!(days_remaining(parse_iso_date("2026-12-26").unwrap(), today), 7);
        assert_eq!(days_remaining(parse_iso_date("2026-12-19").unwrap(), today), 0);
        assert_eq!(days_remaining(parse_iso_date("2026-12-16").unwrap(), today), -3);
    }

    #[test]
    fn ut_exp_02_manifest_dedup_and_reconciliation() {
        let dir = tempdir().unwrap();
        let mut sess = VaultSession::create(dir.path(), b"Pass123", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let mut v_req = make_base_upsert(RecordType::VpnProxy);
        v_req.provider_name = Some("Ghost VPN".into());
        v_req.started_at_utc = Some(TEST_NOW_MS);
        v_req.expiry_local_date = Some("2026-12-22".into()); // 3d left on 2026-12-19
        let (v_id, _) = sess.upsert_record_manual(&v_req, SourceOrigin::Manual, TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        drop(sess);

        let manifest_raw = fs::read_to_string(reminder_manifest_path(dir.path())).unwrap();
        // Verify zero secrets / provider names in manifest
        assert!(!manifest_raw.contains("Ghost VPN"));

        // Run 1 while locked fires tier 3
        let eval1 = evaluate_locked_manifest(&manifest_raw, TEST_TODAY, TEST_OFFSET_MIN, TEST_NOW_MS).unwrap();
        assert_eq!(eval1.triggers_to_fire.len(), 1);
        assert_eq!(eval1.triggers_to_fire[0].tier_days, 3);

        // Run 2 on same day fires 0 duplicates
        let eval2 = evaluate_locked_manifest(&eval1.updated_manifest_json, TEST_TODAY, TEST_OFFSET_MIN, TEST_NOW_MS + 60_000).unwrap();
        assert_eq!(eval2.triggers_to_fire.len(), 0);

        // Write updated manifest and unlock -> reconcile_manifest preserves notified tier
        fs::write(reminder_manifest_path(dir.path()), &eval1.updated_manifest_json).unwrap();
        let (mut sess2, _) = VaultSession::unlock_with_passphrase(dir.path(), b"Pass123", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let detail = sess2.get_record_detail(&v_id, false).unwrap();
        assert_eq!(detail.reminder_policy.unwrap().last_notified_tier_days, Some(3));

        // Renew extends expiry and clears notified tier
        let renewed = sess2
            .ack_expiry_reminder(
                &v_id,
                &ExpiryAckAction::Renew {
                    duration_months: Some(1),
                    duration_days: None,
                    new_expiry_local_date: None,
                },
                TEST_TODAY,
                TEST_OFFSET_MIN,
                TEST_NOW_MS,
            )
            .unwrap();
        assert_eq!(renewed.expiry_local_date, "2027-01-22");
    }

    /// Sends `body` the way akun-mcp does: sealed, re-signed, and with the answer decrypted.
    fn handle_bridge_rpc(
        dir: &std::path::Path,
        session: &mut Option<VaultSession>,
        nonces: &mut ReplayNonceCache,
        rl: &mut RateLimiter,
        body: &str,
        ctx: &BridgeRequestContext,
    ) -> BridgeRpcResponse {
        let peers: serde_json::Value = serde_json::from_str(&ctx.decrypted_peers_json).unwrap();
        let secret_b64 = peers["peers"][0]["hmac_secret_b64"].as_str().unwrap();
        let secret = B64.decode(secret_b64).unwrap();
        let ex = Exchange {
            client_id: &ctx.client_id,
            timestamp_utc: ctx.timestamp_utc,
            nonce: &ctx.nonce,
        };
        let sealed = seal_body(&secret, Direction::Request, ex, body).unwrap();
        let ctx2 = make_signed_ctx(
            &ctx.decrypted_peers_json,
            &ctx.client_id,
            secret_b64,
            &sealed,
            &ctx.nonce,
            ctx.allow_secret_read_active,
        );
        let mut resp = handle_sealed_rpc(dir, session, nonces, rl, &sealed, &ctx2);
        let envelope = serde_json::from_str(&resp.jsonrpc_body).unwrap();
        resp.jsonrpc_body = open_body(&secret, Direction::Response, ex, &envelope)
            .unwrap()
            .to_string();
        resp
    }

    fn make_signed_ctx(
        peers_json: &str,
        client_id: &str,
        secret_b64: &str,
        body: &str,
        nonce: &str,
        allow_secret_read: bool,
    ) -> BridgeRequestContext {
        let secret = B64.decode(secret_b64).unwrap();
        let ts = TEST_NOW_MS / 1000;
        let body_sha = sha256_hex(body.as_bytes());
        let sig = sign_bridge_request(&secret, ts, nonce, client_id, &body_sha);
        BridgeRequestContext {
            client_id: client_id.to_string(),
            timestamp_utc: ts,
            nonce: nonce.to_string(),
            signature_hex: sig,
            body_sha256_hex: body_sha,
            decrypted_peers_json: peers_json.to_string(),
            allow_secret_read_active: allow_secret_read,
            allow_secret_read_ttl_sec: if allow_secret_read { 300 } else { 0 },
            now_utc_ms: TEST_NOW_MS,
            local_date_iso: TEST_TODAY.into(),
            local_offset_minutes: TEST_OFFSET_MIN,
        }
    }

    #[test]
    fn ut_syn_01_and_02_canonical_dedup_stub_merge_conflict_and_multiplan_vpn() {
        let dir = tempdir().unwrap();
        let sess = VaultSession::create(dir.path(), b"Pass123", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let mut session_opt = Some(sess);
        let mut nonces = ReplayNonceCache::default();
        let mut rl = RateLimiter::default();

        let pair_res = manage_bridge_peers(
            "",
            &json!({"action": "Pair", "label": "Dev PC", "now_utc_sec": TEST_NOW_MS / 1000}).to_string(),
        )
        .unwrap();
        let peers_json = pair_res["updated_peers_json"].as_str().unwrap().to_string();
        let cid = pair_res["result"]["client_id"].as_str().unwrap().to_string();
        let sec = pair_res["result"]["hmac_secret_b64"].as_str().unwrap().to_string();

        // 1) link_esim auto-stubs Gmail credential (password_secret = NULL)
        let b1 = json!({
            "jsonrpc": "2.0", "id": "1", "method": "link_esim",
            "params": {
                "idempotency_key": "k-esim-1",
                "phone_number_e164": "+628510001",
                "carrier_name": "by.U",
                "linked_email": "user@gmail.com"
            }
        })
        .to_string();
        let r1 = handle_bridge_rpc(dir.path(), &mut session_opt, &mut nonces, &mut rl, &b1, &make_signed_ctx(&peers_json, &cid, &sec, &b1, "aaaaaaaaaaaaaaaa", false));
        let v1: serde_json::Value = serde_json::from_str(&r1.jsonrpc_body).unwrap();
        assert_eq!(v1["result"]["status"], "created");
        assert_eq!(v1["result"]["stub_created"], true);

        // 2) upsert_credential fills password_secret via Safe Non-Destructive Merge
        let b2 = json!({
            "jsonrpc": "2.0", "id": "2", "method": "upsert_credential",
            "params": {
                "idempotency_key": "k-cred-1",
                "service_name": "Google",
                "service_domain": "accounts.google.com",
                "email_or_username": "user@gmail.com",
                "password_secret": "Pass123!"
            }
        })
        .to_string();
        let r2 = handle_bridge_rpc(dir.path(), &mut session_opt, &mut nonces, &mut rl, &b2, &make_signed_ctx(&peers_json, &cid, &sec, &b2, "bbbbbbbbbbbbbbbb", false));
        let v2: serde_json::Value = serde_json::from_str(&r2.jsonrpc_body).unwrap();
        assert_eq!(v2["result"]["status"], "merged");

        // 3) Divergent password without base_revision -> conflict_queued
        let b3 = json!({
            "jsonrpc": "2.0", "id": "3", "method": "upsert_credential",
            "params": {
                "idempotency_key": "k-cred-2",
                "service_name": "Google",
                "service_domain": "gmail.com",
                "email_or_username": "user@gmail.com",
                "password_secret": "Other999"
            }
        })
        .to_string();
        let r3 = handle_bridge_rpc(dir.path(), &mut session_opt, &mut nonces, &mut rl, &b3, &make_signed_ctx(&peers_json, &cid, &sec, &b3, "cccccccccccccccc", false));
        let v3: serde_json::Value = serde_json::from_str(&r3.jsonrpc_body).unwrap();
        assert_eq!(v3["result"]["status"], "conflict_queued");
        let conflict_id = v3["result"]["conflict_id"].as_str().unwrap().to_string();

        // 4) Replay same idempotency_key -> identical conflict_queued, count stays 1
        let r4 = handle_bridge_rpc(dir.path(), &mut session_opt, &mut nonces, &mut rl, &b3, &make_signed_ctx(&peers_json, &cid, &sec, &b3, "dddddddddddddddd", false));
        let v4: serde_json::Value = serde_json::from_str(&r4.jsonrpc_body).unwrap();
        assert_eq!(v4["result"]["status"], "conflict_queued");
        assert_eq!(session_opt.as_ref().unwrap().count_pending_conflicts().unwrap(), 1);

        // Resolve conflict keeping local -> Pass123! stays intact
        session_opt
            .as_mut()
            .unwrap()
            .resolve_conflict(
                &ConflictResolutionRequest {
                    conflict_id,
                    resolution: "keep_local".into(),
                    accept_fields: vec![],
                },
                TEST_NOW_MS,
                TEST_OFFSET_MIN,
            )
            .unwrap();
        let cred_id = v2["result"]["record_id"].as_str().unwrap();
        assert_eq!(
            session_opt.as_ref().unwrap().reveal_secret(cred_id, "password_secret").unwrap().as_slice(),
            b"Pass123!"
        );

        // UT-SYN-02: Two Ghost VPN plans + two same-title notes coexist cleanly
        let b5 = json!({
            "jsonrpc": "2.0", "id": "5", "method": "batch_sync",
            "params": {
                "batch_idempotency_key": "batch-multi",
                "items": [
                    {"op": "upsert_subscription", "params": {"idempotency_key": "vpn-1", "kind": "vpn_proxy", "provider_name": "Ghost VPN", "linked_email": "user@gmail.com", "started_at_utc": TEST_NOW_MS, "duration_months": 1}},
                    {"op": "upsert_subscription", "params": {"idempotency_key": "vpn-2", "kind": "vpn_proxy", "provider_name": "Ghost VPN", "linked_email": "user@gmail.com", "started_at_utc": TEST_NOW_MS + 86_400_000, "duration_months": 3}},
                    {"op": "upsert_note", "params": {"idempotency_key": "note-1", "title": "Backup Codes", "body": "Code A"}},
                    {"op": "upsert_note", "params": {"idempotency_key": "note-2", "title": "Backup Codes", "body": "Code B"}}
                ]
            }
        }).to_string();
        let r5 = handle_bridge_rpc(dir.path(), &mut session_opt, &mut nonces, &mut rl, &b5, &make_signed_ctx(&peers_json, &cid, &sec, &b5, "eeeeeeeeeeeeeeee", false));
        assert_eq!(r5.http_status, 200);
        let vpns = session_opt
            .as_ref()
            .unwrap()
            .query_records(&QueryFilter {
                record_type: Some("vpn_proxy".into()),
                query: None,
                tag: None,
                include_archived: false,
                limit: 50,
                offset: 0,
            })
            .unwrap();
        let notes = session_opt
            .as_ref()
            .unwrap()
            .query_records(&QueryFilter {
                record_type: Some("note".into()),
                query: None,
                tag: None,
                include_archived: false,
                limit: 50,
                offset: 0,
            })
            .unwrap();
        assert_eq!(vpns.len(), 2);
        assert_eq!(notes.len(), 2);
    }

    #[test]
    fn ut_syn_03_sealed_inbox_bounds_partial_frame_and_locked_read_denial() {
        let dir = tempdir().unwrap();
        let sess = VaultSession::create(dir.path(), b"Pass123", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        let sealed_pub = sess.header.sealed_pub;
        drop(sess);

        let mut locked_session: Option<VaultSession> = None;
        let mut nonces = ReplayNonceCache::default();
        let mut rl = RateLimiter::default();

        let pair_res = manage_bridge_peers(
            "",
            &json!({"action": "Pair", "label": "PC", "now_utc_sec": TEST_NOW_MS / 1000}).to_string(),
        )
        .unwrap();
        let peers_json = pair_res["updated_peers_json"].as_str().unwrap().to_string();
        let cid = pair_res["result"]["client_id"].as_str().unwrap().to_string();
        let sec = pair_res["result"]["hmac_secret_b64"].as_str().unwrap().to_string();

        // Locked read denied
        let b_read = json!({"jsonrpc": "2.0", "id": "r1", "method": "list_records", "params": {}}).to_string();
        let r_read = handle_bridge_rpc(dir.path(), &mut locked_session, &mut nonces, &mut rl, &b_read, &make_signed_ctx(&peers_json, &cid, &sec, &b_read, "1111111111111111", false));
        assert_eq!(r_read.http_status, 403);
        assert!(r_read.jsonrpc_body.contains("LOCKED_READ_DENIED"));

        // Oversized single frame rejected (> 256 KiB)
        let huge = "x".repeat(270_000);
        let err_big = seal_frame(&sealed_pub, &cid, "k-big", TEST_NOW_MS, &huge).unwrap_err();
        assert_eq!(err_big.code(), "PAYLOAD_TOO_LARGE");

        // Enqueue 512 frames -> 513th rejected with SEALED_INBOX_FULL
        let inbox = sealed_inbox_path(dir.path());
        for i in 0..MAX_SEALED_INBOX_FRAMES {
            let payload = json!({
                "client_id": cid,
                "idempotency_key": format!("sealed-{}", i),
                "op": "upsert_note",
                "params": {"idempotency_key": format!("sealed-{}", i), "title": format!("Note {}", i), "body": "ok"}
            })
            .to_string();
            let frame = seal_frame(&sealed_pub, &cid, &format!("sealed-{}", i), TEST_NOW_MS, &payload).unwrap();
            append_sealed_frame(&inbox, &frame).unwrap();
        }
        let extra = seal_frame(&sealed_pub, &cid, "sealed-overflow", TEST_NOW_MS, "{}").unwrap();
        assert_eq!(append_sealed_frame(&inbox, &extra).unwrap_err().code(), "SEALED_INBOX_FULL");

        // Append truncated partial trailing frame at EOF
        let mut f = OpenOptions::new().append(true).open(&inbox).unwrap();
        f.write_all(&[0xFF, 0x00, 0x00, 0x00, 0x01, 0x02]).unwrap();
        f.sync_all().unwrap();
        drop(f);

        // Unlock ingests all 512 valid frames, discards truncated tail with warning, and deletes sealed_inbox.akun
        let (sess2, summary) = VaultSession::unlock_with_passphrase(dir.path(), b"Pass123", TEST_NOW_MS, TEST_OFFSET_MIN).unwrap();
        assert_eq!(summary.pending_sealed_count, 512);
        assert_eq!(summary.warning.as_deref(), Some("partial_trailing_frame_discarded"));
        assert!(!inbox.exists());
        let note_cnt: i64 = sess2.conn.query_row("SELECT COUNT(*) FROM records WHERE record_type = 'note'", [], |r| r.get(0)).unwrap();
        assert_eq!(note_cnt, 512);
    }
}
