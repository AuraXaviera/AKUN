//! One test per defect found in the 2026-12 audit.

use crate::crypto::bridge_channel::{is_sealed, open_body, seal_body, Direction, Exchange};
use crate::crypto::hmac_auth::{sha256_hex, sign_bridge_request};
use crate::crypto::sealed_inbox::{append_sealed_frame, seal_frame};
use crate::expiry::policy::evaluate_locked_manifest;
use crate::model::*;
use crate::sync::dedup::apply_sync_operation;
use crate::sync::rpc::{handle_bridge_rpc, manage_bridge_peers, RateLimiter, ReplayNonceCache};
use crate::vault::session::*;
use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use serde_json::{json, Value};
use tempfile::TempDir;

const NOW: i64 = 1_797_638_400_000; // 2026-12-19T00:00:00Z
const DAY: i64 = 86_400_000;
const TZ: i32 = 420;
const TODAY: &str = "2026-12-19";
const PASS: &[u8] = b"passphrase-1";

fn vault() -> (TempDir, VaultSession) {
    let dir = tempfile::tempdir().unwrap();
    let sess = VaultSession::create(dir.path(), PASS, NOW, TZ).unwrap();
    (dir, sess)
}

fn sync(s: &mut VaultSession, op: &str, p: Value) -> Result<(String, String), String> {
    apply_sync_operation(s, "pc", op, &p, NOW, TODAY, TZ, true)
        .map(|o| (o.status, o.record_id.unwrap_or_default()))
        .map_err(|e| e.to_string())
}

fn save(s: &mut VaultSession, v: Value) -> Result<String, String> {
    s.upsert_record_manual(&serde_json::from_value(v).unwrap(), SourceOrigin::Manual, NOW, TZ)
        .map(|(id, _)| id)
        .map_err(|e| e.to_string())
}

fn password(s: &VaultSession, id: &str) -> String {
    String::from_utf8(s.reveal_secret(id, "password_secret").unwrap().to_vec()).unwrap()
}

fn queue_raw(dir: &TempDir, sealed_pub: &[u8; 32], key: &str, op: &str, mut params: Value) {
    params["idempotency_key"] = json!(key);
    let inner =
        json!({"client_id": "pc", "idempotency_key": key, "op": op, "params": params}).to_string();
    let frame = seal_frame(sealed_pub, "pc", key, NOW, &inner).unwrap();
    append_sealed_frame(&sealed_inbox_path(dir.path()), &frame).unwrap();
}

fn unlock(dir: &TempDir) -> (VaultSession, UnlockSummary) {
    VaultSession::unlock_with_passphrase(dir.path(), PASS, NOW, TZ).unwrap()
}

#[test]
fn bad_queued_write_is_set_aside_and_the_vault_still_opens() {
    let (dir, s) = vault();
    let pk = s.header.sealed_pub;
    drop(s);
    let bad = json!({"phone_number_e164": "085155501999", "carrier_name": "by.U", "linked_email": "ghost@gmail.com"});
    queue_raw(&dir, &pk, "bad", "link_esim", bad);
    queue_raw(&dir, &pk, "good", "upsert_note", json!({"title": "Kept", "body": "b"}));

    let (mut s, summary) = unlock(&dir);
    assert_eq!(summary.pending_sealed_count, 1);
    assert_eq!(summary.pending_conflicts, 1);
    assert!(!sealed_inbox_path(dir.path()).exists());
    // The failed write left no half-finished stub account behind.
    let all: QueryFilter = serde_json::from_value(json!({})).unwrap();
    assert_eq!(s.query_records(&all).unwrap().len(), 1);

    let rejected = s.list_rejected_ops().unwrap();
    assert_eq!(rejected[0].label, "by.U (085155501999)");
    let req = ConflictResolutionRequest {
        conflict_id: rejected[0].reject_id.clone(),
        resolution: "save_rejected_as_note".into(),
        accept_fields: vec![],
    };
    s.resolve_conflict(&req, NOW, TZ).unwrap();
    assert!(s.list_rejected_ops().unwrap().is_empty());
    let notes = s.query_records(&all).unwrap();
    let note = notes.iter().find(|r| r.title.starts_with("Rejected PC update")).unwrap();
    let detail = s.get_record_detail(&note.id, false).unwrap();
    assert!(detail.notes.contains("085155501999"));
}

#[test]
fn garbage_and_partial_frames_do_not_block_unlock() {
    let (dir, s) = vault();
    let pk = s.header.sealed_pub;
    drop(s);
    let inbox = sealed_inbox_path(dir.path());
    // Interrupted append, then a normal one.
    queue_raw(&dir, &pk, "a", "upsert_note", json!({"title": "A", "body": "a"}));
    let whole = std::fs::read(&inbox).unwrap();
    std::fs::write(&inbox, &whole[..whole.len() - 10]).unwrap();
    queue_raw(&dir, &pk, "b", "upsert_note", json!({"title": "B", "body": "b"}));
    // A frame sealed for another vault.
    queue_raw(&dir, &[9u8; 32], "c", "upsert_note", json!({"title": "C", "body": "c"}));
    let (_s, summary) = unlock(&dir);
    assert_eq!(summary.pending_sealed_count, 1);
}

#[test]
fn hostile_sync_input_returns_errors_instead_of_panicking() {
    let (_d, mut s) = vault();
    let (_, cred) = sync(&mut s, "upsert_credential", json!({"idempotency_key": "a", "service_name": "X", "email_or_username": "u@x.com"})).unwrap();
    let plan = |k: &str, extra: Value| {
        let mut p = json!({"idempotency_key": k, "kind": "vpn_proxy", "provider_name": "V", "started_at_utc": NOW});
        p.as_object_mut().unwrap().extend(extra.as_object().unwrap().clone());
        p
    };
    for (k, extra) in [
        ("wrong-type", json!({"duration_months": 1, "record_id": cred})),
        ("months", json!({"duration_months": i64::MAX})),
        ("days", json!({"duration_days": i64::MAX})),
        ("start", json!({"started_at_utc": i64::MAX, "duration_days": 1})),
        ("start-min", json!({"started_at_utc": i64::MIN, "duration_days": 1})),
        ("expires", json!({"expires_at_utc": i64::MAX})),
        ("date", json!({"expiry_local_date": "+262142-01-01"})),
        ("stored-months", json!({"expiry_local_date": "2027-01-01", "duration_months": 10_000_000})),
    ] {
        assert!(sync(&mut s, "upsert_subscription", plan(k, extra)).is_err(), "{k}");
    }
    // Extreme reminder tiers are ignored rather than overflowing the calendar.
    sync(&mut s, "upsert_subscription", plan("lead", json!({"duration_months": 1, "lead_days": [i32::MAX, 3]}))).unwrap();
}

#[test]
fn one_mailbox_can_sign_in_to_many_services() {
    let (_d, mut s) = vault();
    sync(&mut s, "link_esim", json!({"idempotency_key": "e", "phone_number_e164": "+6285155501999", "carrier_name": "by.U", "linked_email": "user@gmail.com"})).unwrap();
    let mut ids = vec![];
    for name in ["Netflix", "Spotify"] {
        let (status, id) = sync(&mut s, "upsert_credential", json!({"idempotency_key": name, "service_name": name, "email_or_username": "user@gmail.com", "password_secret": format!("{name}-pw")})).unwrap();
        assert_eq!(status, "created");
        assert_eq!(password(&s, &id), format!("{name}-pw"));
        ids.push(id);
    }
    save(&mut s, json!({"record_type": "credential", "service_name": "Steam", "service_domain": "", "email_or_username": "user@gmail.com"})).unwrap();

    // The mailbox's own login still fills the stub, whatever the caller names it.
    let (status, google) = sync(&mut s, "upsert_credential", json!({"idempotency_key": "g", "service_name": "Gmail", "email_or_username": "user@gmail.com", "password_secret": "g-pw"})).unwrap();
    assert_eq!(status, "merged");
    // New links go to the mailbox account, not to whichever service was edited last.
    let (_, vpn) = sync(&mut s, "upsert_subscription", json!({"idempotency_key": "v", "kind": "vpn_proxy", "provider_name": "V", "started_at_utc": NOW, "duration_months": 1, "linked_email": "user@gmail.com"})).unwrap();
    assert_eq!(s.get_record_detail(&vpn, false).unwrap().linked_account.unwrap().id, google);

    let dup = save(&mut s, json!({"record_type": "credential", "service_name": "netflix", "email_or_username": "user@gmail.com"}));
    assert!(dup.unwrap_err().contains("already saved as \"Netflix\""));
}

#[test]
fn accepting_a_conflict_applies_every_field_it_showed() {
    let (_d, mut s) = vault();
    let plan = |k: &str, months: i64| json!({"idempotency_key": k, "kind": "subscription", "provider_name": "V", "started_at_utc": NOW, "duration_months": months});
    let (_, id) = sync(&mut s, "upsert_subscription", plan("1", 1)).unwrap();
    assert_eq!(sync(&mut s, "upsert_subscription", plan("2", 12)).unwrap().0, "conflict_queued");
    accept_only_conflict(&mut s);
    let sub = s.get_record_detail(&id, false).unwrap().subscription.unwrap();
    assert_eq!(sub.expiry_local_date, "2027-12-19");
    assert_eq!(sub.plan_duration_months, Some(12));

    let esim = |k: &str, eid: &str, carrier: &str, exp: &str| json!({"idempotency_key": k, "phone_number_e164": "+6285155501999", "carrier_name": carrier, "eid": eid, "expiry_local_date": exp});
    let (_, id) = sync(&mut s, "link_esim", esim("3", "E1", "by.U", "2027-01-01")).unwrap();
    // A different expiry alone is a conflict too, never a silent overwrite.
    assert_eq!(sync(&mut s, "link_esim", esim("4", "E1", "by.U", "2028-01-01")).unwrap().0, "conflict_queued");
    let c = s.drain_conflicts().unwrap();
    assert_eq!(c[0].conflicting_fields, ["expiry_local_date"]);
    s.resolve_conflict(&ConflictResolutionRequest { conflict_id: c[0].conflict_id.clone(), resolution: "keep_local".into(), accept_fields: vec![] }, NOW, TZ).unwrap();
    assert_eq!(sync(&mut s, "link_esim", esim("5", "E2", "Telkomsel", "2028-01-01")).unwrap().0, "conflict_queued");
    accept_only_conflict(&mut s);
    let e = s.get_record_detail(&id, false).unwrap().esim.unwrap();
    assert_eq!((e.eid.as_deref(), e.carrier_name.as_str(), e.expiry_local_date.as_deref()), (Some("E2"), "Telkomsel", Some("2028-01-01")));
}

fn accept_only_conflict(s: &mut VaultSession) {
    let c = s.drain_conflicts().unwrap();
    assert_eq!(c.len(), 1);
    let req = ConflictResolutionRequest {
        conflict_id: c[0].conflict_id.clone(),
        resolution: "accept_incoming".into(),
        accept_fields: vec![],
    };
    assert_eq!(s.resolve_conflict(&req, NOW, TZ).unwrap(), "resolved_incoming");
}

#[test]
fn elapsed_snooze_alerts_once_and_stays_quiet_after() {
    let (dir, mut s) = vault();
    let id = save(&mut s, json!({"record_type": "subscription", "provider_name": "V", "expiry_local_date": "2026-12-25"})).unwrap();
    let sweep = |s: &mut VaultSession, now: i64| {
        sweep_reminder_manifest(dir.path(), Some(s), TODAY, TZ, now).unwrap().triggers_to_fire.len()
    };
    assert_eq!(sweep(&mut s, NOW + 1), 1);
    s.ack_expiry_reminder(&id, &ExpiryAckAction::Snooze { duration_hours: 1 }, TODAY, TZ, NOW + 2).unwrap();
    assert_eq!(sweep(&mut s, NOW + 60_000), 0);
    let due = NOW + 3 * 3_600_000;
    assert_eq!(sweep(&mut s, due), 1);
    // The open session rewrites the schedule; it must remember that both alerts were sent.
    s.write_reminder_manifest(TODAY, TZ, due + 1).unwrap();
    assert_eq!(sweep(&mut s, due + 2), 0);
}

#[test]
fn changing_the_expiry_restarts_reminders() {
    let (dir, mut s) = vault();
    let id = save(&mut s, json!({"record_type": "subscription", "provider_name": "V", "expiry_local_date": TODAY})).unwrap();
    assert_eq!(sweep_reminder_manifest(dir.path(), Some(&mut s), TODAY, TZ, NOW).unwrap().triggers_to_fire.len(), 1);
    save(&mut s, json!({"record_id": id, "record_type": "subscription", "expiry_local_date": "2027-12-19"})).unwrap();
    let m = s.build_reminder_manifest(TODAY, TZ, NOW).unwrap();
    assert!(m.items[0].next_trigger_utc.unwrap() > NOW + 300 * DAY);
    let later = evaluate_locked_manifest(&serde_json::to_string(&m).unwrap(), "2027-12-19", TZ, NOW + 365 * DAY).unwrap();
    assert_eq!(later.triggers_to_fire.len(), 1);
}

#[test]
fn an_edit_keeps_fields_it_does_not_mention() {
    let (_d, mut s) = vault();
    let (_, id) = sync(&mut s, "link_esim", json!({"idempotency_key": "e", "phone_number_e164": "+6285155501999", "carrier_name": "by.U", "eid": "EID1", "iccid": "89", "plan_name": "20GB", "grace_days": 5, "activated_at_utc": NOW, "linked_email": "a@b.com", "expiry_local_date": "2027-01-01"})).unwrap();
    save(&mut s, json!({"record_id": id, "record_type": "esim", "notes": "hi", "iccid": ""})).unwrap();
    let d = s.get_record_detail(&id, false).unwrap();
    let e = d.esim.unwrap();
    assert_eq!((d.notes.as_str(), e.eid.as_deref(), e.plan_name.as_str(), e.grace_days, e.activated_at_utc), ("hi", Some("EID1"), "20GB", 5, Some(NOW)));
    assert_eq!(e.iccid, None, "an empty string clears the field");
    assert!(e.linked_account_id.is_some());
    save(&mut s, json!({"record_id": id, "record_type": "esim", "expiry_local_date": "", "linked_email": ""})).unwrap();
    let e = s.get_record_detail(&id, false).unwrap().esim.unwrap();
    assert_eq!((e.expiry_local_date, e.linked_account_id), (None, None));

    let start = NOW - 40 * DAY;
    let (_, id) = sync(&mut s, "upsert_subscription", json!({"idempotency_key": "p", "kind": "vpn_proxy", "provider_name": "V", "started_at_utc": start, "duration_months": 3, "auto_renew": true})).unwrap();
    let before = s.get_record_detail(&id, false).unwrap().vpn_proxy.unwrap();
    save(&mut s, json!({"record_id": id, "record_type": "vpn_proxy", "notes": "x", "expiry_local_date": before.expiry_local_date})).unwrap();
    let after = s.get_record_detail(&id, false).unwrap().vpn_proxy.unwrap();
    assert_eq!((after.started_at_utc, after.expires_at_utc, after.auto_renew, after.plan_duration_months), (start, before.expires_at_utc, true, Some(3)));
}

#[test]
fn recovery_codes_are_masked_until_revealed() {
    let (_d, mut s) = vault();
    let (_, id) = sync(&mut s, "upsert_credential", json!({"idempotency_key": "a", "service_name": "X", "email_or_username": "u@x.com", "recovery_notes": "CODE-1", "password_secret": " pw "})).unwrap();
    let c = s.get_record_detail(&id, false).unwrap().credential.unwrap();
    assert!(c.has_recovery_notes && c.recovery_notes.is_empty());
    assert_eq!(s.reveal_secret(&id, "recovery_notes").unwrap().as_slice(), b"CODE-1");
    assert_eq!(password(&s, &id), " pw ", "spaces belong to the password");
    sync(&mut s, "upsert_credential", json!({"idempotency_key": "b", "service_name": "X", "email_or_username": "u@x.com", "password_secret": "other"})).unwrap();
    assert!(!s.drain_conflicts().unwrap()[0].incoming_payload_json.contains("other"));
}

#[test]
fn backup_restores_only_with_its_passphrase_and_never_over_a_vault() {
    let (dir, mut s) = vault();
    save(&mut s, json!({"record_type": "note", "title": "N"})).unwrap();
    s.set_biometric_flag(true).unwrap();
    let backup = std::fs::read(vault_path(dir.path())).unwrap();
    let import = |d: &TempDir, bytes: &[u8], pass: &[u8]| VaultSession::import_backup(d.path(), bytes, pass, NOW, TZ);

    assert_eq!(import(&dir, &backup, PASS).err().unwrap().code(), "VAULT_ALREADY_EXISTS");
    let fresh = tempfile::tempdir().unwrap();
    assert!(import(&fresh, &backup, b"wrong").is_err());
    assert!(import(&fresh, b"not a vault", PASS).is_err());
    assert!(!vault_exists(fresh.path()));
    let (restored, summary) = import(&fresh, &backup, PASS).map_err(|e| panic!("{e}")).ok().unwrap();
    assert!(!summary.biometric_flag_set);
    drop(restored);
    let (s, _) = unlock(&fresh);
    assert_eq!(s.query_records(&serde_json::from_value(json!({})).unwrap()).unwrap()[0].title, "N");
}

#[test]
fn enabling_biometrics_keeps_the_passphrase_working() {
    let (dir, mut s) = vault();
    s.set_biometric_flag(true).unwrap();
    drop(s);
    let (mut s, summary) = unlock(&dir);
    assert!(summary.biometric_flag_set);
    s.change_passphrase(PASS, b"passphrase-2").unwrap();
    s.set_biometric_flag(false).unwrap();
    drop(s);
    assert!(VaultSession::unlock_with_passphrase(dir.path(), b"passphrase-2", NOW, TZ).is_ok());
}

struct Pc {
    peers: String,
    id: String,
    secret: String,
    n: u32,
}

impl Pc {
    fn pair() -> Self {
        let r = manage_bridge_peers("", &json!({"action": "Pair", "label": "PC", "now_utc_sec": NOW / 1000}).to_string()).unwrap();
        Self {
            peers: r["updated_peers_json"].as_str().unwrap().into(),
            id: r["result"]["client_id"].as_str().unwrap().into(),
            secret: r["result"]["hmac_secret_b64"].as_str().unwrap().into(),
            n: 0,
        }
    }

    /// Returns the raw wire body and the decrypted answer.
    fn call(&mut self, dir: &TempDir, s: &mut Option<VaultSession>, method: &str, params: Value, seal: bool) -> (String, Value) {
        self.n += 1;
        let nonce = format!("{:032}", self.n);
        let secret = B64.decode(&self.secret).unwrap();
        let ex = Exchange { client_id: &self.id, timestamp_utc: NOW / 1000, nonce: &nonce };
        let plain = json!({"jsonrpc": "2.0", "id": "1", "method": method, "params": params}).to_string();
        let body = if seal { seal_body(&secret, Direction::Request, ex, &plain).unwrap() } else { plain };
        let sha = sha256_hex(body.as_bytes());
        let ctx = BridgeRequestContext {
            client_id: self.id.clone(),
            timestamp_utc: NOW / 1000,
            nonce: nonce.clone(),
            signature_hex: sign_bridge_request(&secret, NOW / 1000, &nonce, &self.id, &sha),
            body_sha256_hex: sha,
            decrypted_peers_json: self.peers.clone(),
            allow_secret_read_active: false,
            allow_secret_read_ttl_sec: 0,
            now_utc_ms: NOW,
            local_date_iso: TODAY.into(),
            local_offset_minutes: TZ,
        };
        let raw = handle_bridge_rpc(dir.path(), s, &mut ReplayNonceCache::default(), &mut RateLimiter::default(), &body, &ctx).jsonrpc_body;
        let v: Value = serde_json::from_str(&raw).unwrap();
        let answer = match open_body(&secret, Direction::Response, ex, &v) {
            Ok(p) => serde_json::from_str(&p).unwrap(),
            Err(_) => v,
        };
        (raw, answer)
    }
}

#[test]
fn locked_bridge_refuses_bad_writes_immediately() {
    let (dir, s) = vault();
    drop(s);
    let mut pc = Pc::pair();
    let bad = json!({"idempotency_key": "k", "phone_number_e164": "085155501999", "carrier_name": "by.U"});
    let (_, r) = pc.call(&dir, &mut None, "link_esim", bad.clone(), true);
    assert_eq!(r["error"]["data"]["code"], "INVALID_RPC_REQUEST");
    assert!(!sealed_inbox_path(dir.path()).exists());

    let note = json!({"idempotency_key": "n", "title": "T", "body": "b"});
    let (_, r) = pc.call(&dir, &mut None, "batch_sync", json!({"batch_idempotency_key": "b", "items": [
        {"op": "link_esim", "params": bad}, {"op": "upsert_note", "params": note}]}), true);
    assert_eq!(r["result"]["results"][0]["status"], "error");
    assert_eq!(r["result"]["results"][1]["status"], "sealed_queued");
    assert_eq!(unlock(&dir).1.pending_sealed_count, 1);
}

#[test]
fn bridge_traffic_is_encrypted_both_ways_and_plaintext_is_refused() {
    let (dir, mut s) = vault();
    save(&mut s, json!({"record_type": "note", "title": "Visible-Title"})).unwrap();
    let mut s = Some(s);
    let mut pc = Pc::pair();
    let (raw, r) = pc.call(&dir, &mut s, "list_records", json!({}), true);
    assert!(!raw.contains("Visible-Title") && is_sealed(&serde_json::from_str(&raw).unwrap()));
    assert_eq!(r["result"]["records"][0]["title"], "Visible-Title");
    let (_, r) = pc.call(&dir, &mut s, "list_records", json!({}), false);
    assert!(r["error"]["message"].as_str().unwrap().contains("not encrypted"));

    // An answer cannot be replayed for another request.
    let secret = [7u8; 32];
    let ex = |nonce| Exchange { client_id: "c", timestamp_utc: 1, nonce };
    let sealed: Value = serde_json::from_str(&seal_body(&secret, Direction::Response, ex("a"), "{}").unwrap()).unwrap();
    assert!(open_body(&secret, Direction::Response, ex("a"), &sealed).is_ok());
    assert!(open_body(&secret, Direction::Response, ex("b"), &sealed).is_err());
    assert!(open_body(&secret, Direction::Request, ex("a"), &sealed).is_err());
}

#[test]
fn bridge_listing_is_capped_at_100() {
    let (dir, mut s) = vault();
    for i in 0..105 {
        sync_uncommitted(&mut s, i);
    }
    let mut s = Some(s);
    let (_, r) = Pc::pair().call(&dir, &mut s, "list_records", json!({"limit": 500}), true);
    assert_eq!(r["result"]["records"].as_array().unwrap().len(), 100);
    // The tag filter runs before the limit, so older matches are not hidden.
    let (_, r) = Pc::pair().call(&dir, &mut s, "list_records", json!({"limit": 1, "tag": "FIRST"}), true);
    assert_eq!(r["result"]["records"][0]["title"], "N0");
}

fn sync_uncommitted(s: &mut VaultSession, i: i64) {
    let tags = if i == 0 { json!(["first"]) } else { json!([]) };
    let p = json!({"idempotency_key": format!("n{i}"), "title": format!("N{i}"), "body": "", "tags": tags});
    apply_sync_operation(s, "pc", "upsert_note", &p, NOW + i, TODAY, TZ, false).unwrap();
}
