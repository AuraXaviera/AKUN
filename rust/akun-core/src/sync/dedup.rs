use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};

use crate::error::{AkunError, AkunResult};
use crate::model::{RecordType, SourceOrigin, UpsertRecordRequest};
use crate::sync::canonical::{
    credential_canonical_key, esim_canonical_key, hash_credential, hash_esim, hash_note,
    hash_subscription, hash_vpn_proxy, normalize_domain_or_service, normalize_e164,
    normalize_email_or_username, normalize_whitespace, note_canonical_key,
    subscription_canonical_key, vpn_canonical_key,
};
use crate::vault::schema::run_bounded_pruning;
use crate::vault::session::{
    new_uuid_v7, resolve_optional_expiry, resolve_required_expiry, VaultSession,
};

#[derive(Debug, Clone)]
pub struct SyncOpOutcome {
    pub status: String,
    pub record_id: Option<String>,
    pub conflict_id: Option<String>,
    pub revision: Option<i64>,
    pub linked_account_id: Option<String>,
    pub stub_created: Option<bool>,
}

impl SyncOpOutcome {
    pub fn to_json(&self, is_esim: bool) -> Value {
        if is_esim {
            let mut m = serde_json::Map::new();
            m.insert("status".into(), json!(self.status));
            if let Some(ref id) = self.record_id {
                m.insert("esim_record_id".into(), json!(id));
                m.insert("record_id".into(), json!(id));
            }
            if let Some(ref lid) = self.linked_account_id {
                m.insert("linked_account_id".into(), json!(lid));
            }
            if let Some(stub) = self.stub_created {
                m.insert("stub_created".into(), json!(stub));
            }
            if let Some(ref cid) = self.conflict_id {
                m.insert("conflict_id".into(), json!(cid));
            }
            if let Some(rev) = self.revision {
                m.insert("revision".into(), json!(rev));
            }
            Value::Object(m)
        } else {
            let mut m = serde_json::Map::new();
            m.insert("status".into(), json!(self.status));
            if let Some(ref id) = self.record_id {
                m.insert("record_id".into(), json!(id));
            }
            if let Some(ref lid) = self.linked_account_id {
                m.insert("linked_account_id".into(), json!(lid));
            }
            if let Some(ref cid) = self.conflict_id {
                m.insert("conflict_id".into(), json!(cid));
            }
            if let Some(rev) = self.revision {
                m.insert("revision".into(), json!(rev));
            }
            Value::Object(m)
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub fn apply_sync_operation(
    session: &mut VaultSession,
    client_id: &str,
    op: &str,
    params: &Value,
    now_utc_ms: i64,
    local_date_iso: &str,
    local_offset_minutes: i32,
    commit_disk: bool,
) -> AkunResult<SyncOpOutcome> {
    let idempotency_key = params
        .get("idempotency_key")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            AkunError::InvalidRpcRequest("Sync write operation requires idempotency_key.".into())
        })?;

    // [1] Check sync_idempotency_log first
    let cached: Option<(Option<String>, String)> = session
        .conn
        .query_row(
            "SELECT result_record_id, result_status FROM sync_idempotency_log WHERE idempotency_key = ?1",
            [idempotency_key],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    if let Some((rec_id, status)) = cached {
        let conflict_id: Option<String> = if status == "conflict_queued" {
            session
                .conn
                .query_row(
                    "SELECT conflict_id FROM sync_conflicts WHERE idempotency_key = ?1",
                    [idempotency_key],
                    |r| r.get(0),
                )
                .optional()?
        } else {
            None
        };
        let rev: Option<i64> = rec_id.as_deref().and_then(|id| {
            session
                .conn
                .query_row("SELECT revision FROM records WHERE id = ?1", [id], |r| r.get(0))
                .ok()
        });
        return Ok(SyncOpOutcome {
            status,
            record_id: rec_id,
            conflict_id,
            revision: rev,
            linked_account_id: None,
            stub_created: Some(false),
        });
    }

    let base_revision = params.get("base_revision").and_then(|v| v.as_i64());
    let explicit_record_id = params
        .get("record_id")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string());

    // A write that fails halfway must not leave a stub account or a partial record behind.
    let outcome = session.atomically(|session| {
        let outcome = apply_write(
            session,
            client_id,
            idempotency_key,
            op,
            explicit_record_id,
            base_revision,
            params,
            now_utc_ms,
            local_offset_minutes,
        )?;
        session.conn.execute(
            "INSERT OR IGNORE INTO sync_idempotency_log (idempotency_key, client_id, applied_at_utc, result_record_id, result_status)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![
                idempotency_key,
                client_id,
                now_utc_ms,
                outcome.record_id,
                outcome.status
            ],
        )?;
        Ok(outcome)
    })?;

    if commit_disk {
        run_bounded_pruning(&session.conn, now_utc_ms)?;
        session.persist_vault_atomic()?;
        session.write_reminder_manifest(local_date_iso, local_offset_minutes, now_utc_ms)?;
    }

    Ok(outcome)
}

#[allow(clippy::too_many_arguments)]
fn apply_write(
    session: &mut VaultSession,
    client_id: &str,
    idempotency_key: &str,
    op: &str,
    explicit_record_id: Option<String>,
    base_revision: Option<i64>,
    params: &Value,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> AkunResult<SyncOpOutcome> {
    match op {
        "upsert_credential" => sync_credential(
            session,
            client_id,
            idempotency_key,
            explicit_record_id,
            base_revision,
            params,
            now_utc_ms,
            local_offset_minutes,
        ),
        "link_esim" => sync_esim(
            session,
            client_id,
            idempotency_key,
            explicit_record_id,
            base_revision,
            params,
            now_utc_ms,
            local_offset_minutes,
        ),
        "upsert_subscription" => sync_subscription_or_vpn(
            session,
            client_id,
            idempotency_key,
            explicit_record_id,
            base_revision,
            params,
            now_utc_ms,
            local_offset_minutes,
        ),
        "upsert_note" => sync_note(
            session,
            client_id,
            idempotency_key,
            explicit_record_id,
            base_revision,
            params,
            now_utc_ms,
            local_offset_minutes,
        ),
        _ => {
            Err(AkunError::InvalidRpcRequest(format!(
                "Unsupported sync write op '{}'.",
                op
            )))
        }
    }
}

/// Runs every validation rule of a write without touching the vault. Used while locked, so the PC
/// gets the error right away instead of the user finding a rejected update after unlocking.
pub fn validate_write(
    client_id: &str,
    op: &str,
    params: &Value,
    now_utc_ms: i64,
    local_date_iso: &str,
    local_offset_minutes: i32,
) -> AkunResult<()> {
    let mut scratch = VaultSession::scratch(now_utc_ms)?;
    apply_sync_operation(
        &mut scratch,
        client_id,
        op,
        params,
        now_utc_ms,
        local_date_iso,
        local_offset_minutes,
        false,
    )
    .map(|_| ())
}

#[allow(clippy::too_many_arguments)]
fn sync_credential(
    session: &mut VaultSession,
    client_id: &str,
    idempotency_key: &str,
    explicit_record_id: Option<String>,
    base_revision: Option<i64>,
    p: &Value,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> AkunResult<SyncOpOutcome> {
    let service_name = p
        .get("service_name")
        .and_then(|v| v.as_str())
        .map(normalize_whitespace)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| AkunError::InvalidRpcRequest("upsert_credential requires service_name.".into()))?;
    let email = normalize_email_or_username(
        p.get("email_or_username")
            .and_then(|v| v.as_str())
            .unwrap_or(""),
    );
    if email.is_empty() {
        return Err(AkunError::InvalidRpcRequest(
            "upsert_credential requires email_or_username.".into(),
        ));
    }
    // Empty when the PC did not send one; the key then follows the service name.
    let service_domain = opt_nonempty_str(p, "service_domain")
        .map(|d| normalize_domain_or_service(&d, &service_name, &email))
        .unwrap_or_default();
    let ckey = credential_canonical_key(&service_domain, &service_name, &email);

    let inc_pw = opt_secret(p, "password_secret");
    let inc_totp = opt_nonempty_str(p, "totp_secret");
    let inc_rec = opt_nonempty_str(p, "recovery_notes");
    let inc_notes = opt_nonempty_str(p, "notes");
    let inc_tags: Option<Vec<String>> = p
        .get("tags")
        .and_then(|v| serde_json::from_value(v.clone()).ok());

    let targeted_by_id = explicit_record_id.is_some();
    let target_id = find_target_by_id_or_key(session, explicit_record_id.as_deref(), Some(&ckey), RecordType::Credential)?;

    let Some(existing_id) = target_id else {
        let req = UpsertRecordRequest {
            record_id: None,
            record_type: RecordType::Credential,
            title: Some(service_name.clone()),
            notes: inc_notes,
            tags: inc_tags,
            match_by_title: false,
            service_name: Some(service_name),
            service_domain: Some(service_domain),
            email_or_username: Some(email),
            password_secret: inc_pw,
            totp_secret: inc_totp,
            recovery_notes: inc_rec,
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
        };
        let (id, rev) = session.upsert_record_inner(
            &req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        return Ok(SyncOpOutcome {
            status: "created".into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id: None,
            stub_created: None,
        });
    };

    let detail = session.get_record_detail(&existing_id, true)?;
    let local_cred = detail.credential.as_ref().ok_or_else(|| {
        AkunError::RecordNotFound("Credential detail missing for matched record.".into())
    })?;

    // Check content_hash equality first
    let local_hash: String = session.conn.query_row(
        "SELECT content_hash FROM records WHERE id = ?1",
        [&existing_id],
        |r| r.get(0),
    )?;
    let eff_pw = inc_pw.clone().or_else(|| local_cred.password_secret.clone());
    let eff_totp = inc_totp.clone().or_else(|| local_cred.totp_secret.clone());
    let eff_rec = inc_rec.clone().unwrap_or_else(|| local_cred.recovery_notes.clone());
    let eff_notes = inc_notes.clone().unwrap_or_else(|| detail.notes.clone());
    let eff_service = service_name.clone();
    let eff_domain = if service_domain.is_empty() {
        local_cred.service_domain.clone()
    } else {
        service_domain.clone()
    };

    let incoming_hash = hash_credential(
        &eff_service,
        &eff_domain,
        &email,
        eff_pw.as_deref(),
        eff_totp.as_deref(),
        &eff_rec,
        &eff_notes,
    );
    if incoming_hash == local_hash {
        return Ok(SyncOpOutcome {
            status: "unchanged".into(),
            record_id: Some(existing_id),
            conflict_id: None,
            revision: Some(detail.revision),
            linked_account_id: None,
            stub_created: None,
        });
    }

    // Field-level diff against non-empty local fields
    let mut conflicting_fields = Vec::new();
    let mut non_destructive_changes = false;

    // A key match already proves the identity is the same. A record_id does not, so renaming the
    // account behind it needs a current base_revision like any other overwrite.
    if targeted_by_id && detail.canonical_key.as_deref() != Some(ckey.as_str()) {
        for (field, local, incoming) in [
            ("service_name", local_cred.service_name.as_str(), service_name.as_str()),
            ("service_domain", local_cred.service_domain.as_str(), service_domain.as_str()),
            ("email_or_username", local_cred.email_or_username.as_str(), email.as_str()),
        ] {
            check_field_diff(
                field,
                opt_str(local),
                opt_str(incoming),
                &mut conflicting_fields,
                &mut non_destructive_changes,
            );
        }
    }
    check_field_diff(
        "password_secret",
        local_cred.password_secret.as_deref(),
        inc_pw.as_deref(),
        &mut conflicting_fields,
        &mut non_destructive_changes,
    );
    check_field_diff(
        "totp_secret",
        local_cred.totp_secret.as_deref(),
        inc_totp.as_deref(),
        &mut conflicting_fields,
        &mut non_destructive_changes,
    );
    check_field_diff(
        "recovery_notes",
        opt_str(&local_cred.recovery_notes),
        inc_rec.as_deref(),
        &mut conflicting_fields,
        &mut non_destructive_changes,
    );
    check_field_diff(
        "notes",
        opt_str(&detail.notes),
        inc_notes.as_deref(),
        &mut conflicting_fields,
        &mut non_destructive_changes,
    );

    if base_revision == Some(detail.revision) || conflicting_fields.is_empty() {
        let status = if base_revision == Some(detail.revision) && !conflicting_fields.is_empty() {
            "updated"
        } else if non_destructive_changes || !conflicting_fields.is_empty() {
            "merged"
        } else {
            "updated"
        };
        let req = UpsertRecordRequest {
            record_id: Some(existing_id.clone()),
            record_type: RecordType::Credential,
            title: Some(if local_cred.service_name == "Google" && !service_name.is_empty() {
                service_name.clone()
            } else {
                detail.title.clone()
            }),
            notes: Some(eff_notes),
            tags: inc_tags.or(Some(detail.tags)),
            match_by_title: false,
            service_name: Some(eff_service),
            service_domain: Some(eff_domain),
            email_or_username: Some(email),
            password_secret: eff_pw,
            totp_secret: eff_totp,
            recovery_notes: Some(eff_rec),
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
        };
        let (id, rev) = session.upsert_record_inner(
            &req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        Ok(SyncOpOutcome {
            status: status.into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id: None,
            stub_created: None,
        })
    } else {
        let conflict_id = queue_conflict(
            session,
            &existing_id,
            Some(&ckey),
            p,
            &conflicting_fields,
            client_id,
            idempotency_key,
            now_utc_ms,
        )?;
        Ok(SyncOpOutcome {
            status: "conflict_queued".into(),
            record_id: Some(existing_id),
            conflict_id: Some(conflict_id),
            revision: Some(detail.revision),
            linked_account_id: None,
            stub_created: None,
        })
    }
}

#[allow(clippy::too_many_arguments)]
fn sync_esim(
    session: &mut VaultSession,
    client_id: &str,
    idempotency_key: &str,
    explicit_record_id: Option<String>,
    base_revision: Option<i64>,
    p: &Value,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> AkunResult<SyncOpOutcome> {
    let phone = normalize_e164(
        p.get("phone_number_e164")
            .and_then(|v| v.as_str())
            .unwrap_or(""),
    )?;
    let carrier = p
        .get("carrier_name")
        .and_then(|v| v.as_str())
        .map(normalize_whitespace)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| AkunError::InvalidRpcRequest("link_esim requires carrier_name.".into()))?;
    let ckey = esim_canonical_key(&phone)?;

    let (linked_account_id, stub_created) = if let Some(email) = opt_nonempty_str(p, "linked_email") {
        let (id, stub) =
            session.resolve_or_stub_linked_account(&email, SourceOrigin::AiMcp, now_utc_ms)?;
        (Some(id), stub)
    } else {
        (None, false)
    };

    let inc_iccid = opt_nonempty_str(p, "iccid");
    let inc_eid = opt_nonempty_str(p, "eid");
    let inc_plan = opt_nonempty_str(p, "plan_name");
    let inc_notes = opt_nonempty_str(p, "notes");
    let inc_activated = p.get("activated_at_utc").and_then(|v| v.as_i64());
    let inc_grace = p.get("grace_days").and_then(|v| v.as_i64());
    let (inc_exp_utc, inc_exp_local) = resolve_optional_expiry(
        inc_activated.unwrap_or(now_utc_ms),
        p.get("expires_at_utc").and_then(|v| v.as_i64()),
        p.get("expiry_local_date").and_then(|v| v.as_str()),
        p.get("duration_months").and_then(|v| v.as_i64()),
        p.get("duration_days").and_then(|v| v.as_i64()),
        local_offset_minutes,
    )?;

    let target_id = find_target_by_id_or_key(session, explicit_record_id.as_deref(), Some(&ckey), RecordType::Esim)?;
    let Some(existing_id) = target_id else {
        let req = UpsertRecordRequest {
            record_id: None,
            record_type: RecordType::Esim,
            title: Some(carrier.clone()),
            notes: inc_notes,
            tags: None,
            match_by_title: false,
            service_name: None,
            service_domain: None,
            email_or_username: None,
            password_secret: None,
            totp_secret: None,
            recovery_notes: None,
            phone_number_e164: Some(phone),
            carrier_name: Some(carrier),
            iccid: inc_iccid,
            eid: inc_eid,
            plan_name: inc_plan,
            activated_at_utc: inc_activated,
            grace_days: inc_grace,
            provider_name: None,
            protocol: None,
            endpoint_host: None,
            plan_duration_days: None,
            plan_duration_months: None,
            billing_cycle_days: None,
            started_at_utc: None,
            expires_at_utc: inc_exp_utc,
            expiry_local_date: inc_exp_local,
            auto_renew: None,
            config_secret: None,
            linked_account_id: linked_account_id.clone(),
            linked_email: None,
            reminder_enabled: Some(inc_exp_utc.is_some()),
            lead_days: None,
        };
        let (id, rev) = session.upsert_record_inner(
            &req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        return Ok(SyncOpOutcome {
            status: "created".into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id,
            stub_created: Some(stub_created),
        });
    };

    let detail = session.get_record_detail(&existing_id, true)?;
    let local_esim = detail.esim.as_ref().ok_or_else(|| {
        AkunError::RecordNotFound("eSIM detail missing for matched record.".into())
    })?;
    let local_hash: String = session.conn.query_row(
        "SELECT content_hash FROM records WHERE id = ?1",
        [&existing_id],
        |r| r.get(0),
    )?;

    let eff_iccid = inc_iccid.clone().or_else(|| local_esim.iccid.clone());
    let eff_eid = inc_eid.clone().or_else(|| local_esim.eid.clone());
    let eff_plan = inc_plan.clone().unwrap_or_else(|| local_esim.plan_name.clone());
    let eff_linked = linked_account_id
        .clone()
        .or_else(|| local_esim.linked_account_id.clone());
    let eff_act = inc_activated.or(local_esim.activated_at_utc);
    let (eff_exp, eff_exp_local) = if inc_exp_local.is_some() {
        (inc_exp_utc, inc_exp_local.clone())
    } else {
        (local_esim.expires_at_utc, local_esim.expiry_local_date.clone())
    };
    let eff_notes = inc_notes.clone().unwrap_or_else(|| detail.notes.clone());

    let inc_hash = hash_esim(
        &phone,
        &carrier,
        eff_iccid.as_deref(),
        eff_eid.as_deref(),
        eff_linked.as_deref(),
        &eff_plan,
        eff_act,
        eff_exp,
        eff_exp_local.as_deref(),
        &eff_notes,
    );
    if inc_hash == local_hash {
        return Ok(SyncOpOutcome {
            status: "unchanged".into(),
            record_id: Some(existing_id),
            conflict_id: None,
            revision: Some(detail.revision),
            linked_account_id: eff_linked,
            stub_created: Some(stub_created),
        });
    }

    let mut conflicts = Vec::new();
    let mut merged = false;
    check_field_diff("phone_number_e164", opt_str(&local_esim.phone_number_e164), Some(&phone), &mut conflicts, &mut merged);
    check_field_diff("carrier_name", opt_str(&local_esim.carrier_name), Some(&carrier), &mut conflicts, &mut merged);
    check_field_diff("iccid", local_esim.iccid.as_deref(), inc_iccid.as_deref(), &mut conflicts, &mut merged);
    check_field_diff("eid", local_esim.eid.as_deref(), inc_eid.as_deref(), &mut conflicts, &mut merged);
    check_field_diff("plan_name", opt_str(&local_esim.plan_name), inc_plan.as_deref(), &mut conflicts, &mut merged);
    check_field_diff("linked_account_id", local_esim.linked_account_id.as_deref(), linked_account_id.as_deref(), &mut conflicts, &mut merged);
    check_field_diff("expiry_local_date", local_esim.expiry_local_date.as_deref(), inc_exp_local.as_deref(), &mut conflicts, &mut merged);
    check_field_diff("activated_at_utc", local_esim.activated_at_utc.map(|v| v.to_string()).as_deref(), inc_activated.map(|v| v.to_string()).as_deref(), &mut conflicts, &mut merged);
    let local_grace = Some(local_esim.grace_days).filter(|v| *v > 0).map(|v| v.to_string());
    check_field_diff("grace_days", local_grace.as_deref(), inc_grace.map(|v| v.to_string()).as_deref(), &mut conflicts, &mut merged);
    check_field_diff("notes", opt_str(&detail.notes), inc_notes.as_deref(), &mut conflicts, &mut merged);

    if base_revision == Some(detail.revision) || conflicts.is_empty() {
        let status = if base_revision == Some(detail.revision) && !conflicts.is_empty() {
            "updated"
        } else {
            "merged"
        };
        let req = UpsertRecordRequest {
            record_id: Some(existing_id.clone()),
            record_type: RecordType::Esim,
            title: Some(detail.title.clone()),
            notes: Some(eff_notes),
            tags: Some(detail.tags),
            match_by_title: false,
            service_name: None,
            service_domain: None,
            email_or_username: None,
            password_secret: None,
            totp_secret: None,
            recovery_notes: None,
            phone_number_e164: Some(phone),
            carrier_name: Some(carrier),
            iccid: eff_iccid,
            eid: eff_eid,
            plan_name: Some(eff_plan),
            activated_at_utc: eff_act,
            grace_days: inc_grace.or(Some(local_esim.grace_days)),
            provider_name: None,
            protocol: None,
            endpoint_host: None,
            plan_duration_days: None,
            plan_duration_months: None,
            billing_cycle_days: None,
            started_at_utc: None,
            expires_at_utc: eff_exp,
            expiry_local_date: eff_exp_local,
            auto_renew: None,
            config_secret: None,
            linked_account_id: eff_linked.clone(),
            linked_email: None,
            reminder_enabled: None,
            lead_days: None,
        };
        let (id, rev) = session.upsert_record_inner(
            &req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        Ok(SyncOpOutcome {
            status: status.into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id: eff_linked,
            stub_created: Some(stub_created),
        })
    } else {
        let cid = queue_conflict(
            session,
            &existing_id,
            Some(&ckey),
            p,
            &conflicts,
            client_id,
            idempotency_key,
            now_utc_ms,
        )?;
        Ok(SyncOpOutcome {
            status: "conflict_queued".into(),
            record_id: Some(existing_id),
            conflict_id: Some(cid),
            revision: Some(detail.revision),
            linked_account_id: local_esim.linked_account_id.clone(),
            stub_created: Some(stub_created),
        })
    }
}

#[allow(clippy::too_many_arguments)]
fn sync_subscription_or_vpn(
    session: &mut VaultSession,
    client_id: &str,
    idempotency_key: &str,
    explicit_record_id: Option<String>,
    base_revision: Option<i64>,
    p: &Value,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> AkunResult<SyncOpOutcome> {
    let kind_s = p.get("kind").and_then(|v| v.as_str()).unwrap_or("vpn_proxy");
    let rtype = match kind_s {
        "vpn_proxy" => RecordType::VpnProxy,
        "subscription" => RecordType::Subscription,
        _ => {
            return Err(AkunError::InvalidRpcRequest(
                "upsert_subscription kind must be 'vpn_proxy' or 'subscription'.".into(),
            ))
        }
    };
    let provider = p
        .get("provider_name")
        .and_then(|v| v.as_str())
        .map(normalize_whitespace)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            AkunError::InvalidRpcRequest("upsert_subscription requires provider_name.".into())
        })?;
    let started_at_utc = p
        .get("started_at_utc")
        .and_then(|v| v.as_i64())
        .ok_or_else(|| {
            AkunError::InvalidRpcRequest("upsert_subscription requires started_at_utc.".into())
        })?;

    let linked_email = opt_nonempty_str(p, "linked_email");
    let (linked_account_id, stub_created) = if let Some(ref em) = linked_email {
        let (id, stub) =
            session.resolve_or_stub_linked_account(em, SourceOrigin::AiMcp, now_utc_ms)?;
        (Some(id), stub)
    } else {
        (None, false)
    };

    let dur_days = p
        .get("duration_days")
        .or_else(|| p.get("plan_duration_days"))
        .and_then(|v| v.as_i64());
    let dur_months = p
        .get("duration_months")
        .or_else(|| p.get("plan_duration_months"))
        .and_then(|v| v.as_i64());
    let (expires_at_utc, expiry_local_date) = resolve_required_expiry(
        started_at_utc,
        p.get("expires_at_utc").and_then(|v| v.as_i64()),
        p.get("expiry_local_date").and_then(|v| v.as_str()),
        dur_months,
        dur_days,
        local_offset_minutes,
    )?;

    let key_suffix = linked_email.as_deref().unwrap_or(&provider);
    let ckey = if rtype == RecordType::VpnProxy {
        vpn_canonical_key(&provider, key_suffix)
    } else {
        subscription_canonical_key(&provider, key_suffix)
    };

    // Match by explicit record_id OR (canonical_key, started_at_utc) so multiple plans coexist!
    let target_id: Option<String> = if explicit_record_id.is_some() {
        find_target_by_id_or_key(session, explicit_record_id.as_deref(), None, rtype)?
    } else if rtype == RecordType::VpnProxy {
        session
            .conn
            .query_row(
                "SELECT r.id FROM records r JOIN vpn_proxy_records v ON v.record_id = r.id
                 WHERE r.canonical_key = ?1 AND v.started_at_utc = ?2 AND r.is_archived = 0 LIMIT 1",
                params![ckey, started_at_utc],
                |r| r.get(0),
            )
            .optional()?
    } else {
        session
            .conn
            .query_row(
                "SELECT r.id FROM records r JOIN subscriptions s ON s.record_id = r.id
                 WHERE r.canonical_key = ?1 AND s.started_at_utc = ?2 AND r.is_archived = 0 LIMIT 1",
                params![ckey, started_at_utc],
                |r| r.get(0),
            )
            .optional()?
    };

    let inc_protocol = opt_nonempty_str(p, "protocol");
    let inc_endpoint = opt_nonempty_str(p, "endpoint_host");
    let inc_cfg = opt_secret(p, "config_secret");
    let inc_notes = opt_nonempty_str(p, "notes");
    let inc_auto_renew = p.get("auto_renew").and_then(|v| v.as_bool());
    let inc_lead_days: Option<Vec<i32>> = p
        .get("lead_days")
        .and_then(|v| serde_json::from_value(v.clone()).ok());

    let Some(existing_id) = target_id else {
        let req = UpsertRecordRequest {
            record_id: None,
            record_type: rtype,
            title: Some(provider.clone()),
            notes: inc_notes,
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
            provider_name: Some(provider),
            protocol: inc_protocol,
            endpoint_host: inc_endpoint,
            plan_duration_days: dur_days,
            plan_duration_months: dur_months,
            billing_cycle_days: dur_days,
            started_at_utc: Some(started_at_utc),
            expires_at_utc: Some(expires_at_utc),
            expiry_local_date: Some(expiry_local_date),
            auto_renew: inc_auto_renew,
            config_secret: inc_cfg,
            linked_account_id: linked_account_id.clone(),
            linked_email: None,
            reminder_enabled: Some(true),
            lead_days: inc_lead_days,
        };
        let (id, rev) = session.upsert_record_inner(
            &req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        return Ok(SyncOpOutcome {
            status: "created".into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id,
            stub_created: Some(stub_created),
        });
    };

    let detail = session.get_record_detail(&existing_id, true)?;
    let local_hash: String = session.conn.query_row(
        "SELECT content_hash FROM records WHERE id = ?1",
        [&existing_id],
        |r| r.get(0),
    )?;
    let eff_notes = inc_notes.clone().unwrap_or_else(|| detail.notes.clone());

    let (incoming_hash, conflicts, eff_req) = if rtype == RecordType::VpnProxy {
        let lv = detail.vpn_proxy.as_ref().ok_or_else(missing_plan)?;
        let eff_proto = inc_protocol.clone().or_else(|| lv.protocol.clone());
        let eff_ep = inc_endpoint.clone().or_else(|| lv.endpoint_host.clone());
        let eff_cfg = inc_cfg.clone().or_else(|| lv.config_secret.clone());
        let eff_linked = linked_account_id.clone().or_else(|| lv.linked_account_id.clone());

        let h = hash_vpn_proxy(
            &provider,
            eff_proto.as_deref(),
            eff_ep.as_deref(),
            eff_linked.as_deref(),
            started_at_utc,
            expires_at_utc,
            &expiry_local_date,
            eff_cfg.as_deref(),
            &eff_notes,
        );
        let mut c = Vec::new();
        let mut m = false;
        check_field_diff("provider_name", opt_str(&lv.provider_name), Some(&provider), &mut c, &mut m);
        check_field_diff("started_at_utc", Some(&lv.started_at_utc.to_string()), Some(&started_at_utc.to_string()), &mut c, &mut m);
        check_field_diff("linked_account_id", lv.linked_account_id.as_deref(), linked_account_id.as_deref(), &mut c, &mut m);
        if lv.auto_renew && inc_auto_renew == Some(false) {
            c.push("auto_renew".to_string());
        }
        check_field_diff("protocol", lv.protocol.as_deref(), inc_protocol.as_deref(), &mut c, &mut m);
        check_field_diff("endpoint_host", lv.endpoint_host.as_deref(), inc_endpoint.as_deref(), &mut c, &mut m);
        check_field_diff("config_secret", lv.config_secret.as_deref(), inc_cfg.as_deref(), &mut c, &mut m);
        check_field_diff("expiry_local_date", Some(&lv.expiry_local_date), Some(&expiry_local_date), &mut c, &mut m);
        check_field_diff("notes", opt_str(&detail.notes), inc_notes.as_deref(), &mut c, &mut m);

        let req = UpsertRecordRequest {
            record_id: Some(existing_id.clone()),
            record_type: RecordType::VpnProxy,
            title: Some(detail.title.clone()),
            notes: Some(eff_notes),
            tags: Some(detail.tags),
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
            provider_name: Some(provider),
            protocol: eff_proto,
            endpoint_host: eff_ep,
            plan_duration_days: dur_days.or(lv.plan_duration_days),
            plan_duration_months: dur_months.or(lv.plan_duration_months),
            billing_cycle_days: None,
            started_at_utc: Some(started_at_utc),
            expires_at_utc: Some(expires_at_utc),
            expiry_local_date: Some(expiry_local_date),
            auto_renew: inc_auto_renew.or(Some(lv.auto_renew)),
            config_secret: eff_cfg,
            linked_account_id: eff_linked,
            linked_email: None,
            reminder_enabled: None,
            lead_days: inc_lead_days,
        };
        (h, c, req)
    } else {
        let ls = detail.subscription.as_ref().ok_or_else(missing_plan)?;
        let eff_linked = linked_account_id.clone().or_else(|| ls.linked_account_id.clone());
        let eff_ar = inc_auto_renew.unwrap_or(ls.auto_renew);
        let h = hash_subscription(
            &provider,
            eff_linked.as_deref(),
            dur_months.or(ls.plan_duration_months),
            dur_days.or(ls.billing_cycle_days),
            started_at_utc,
            expires_at_utc,
            &expiry_local_date,
            eff_ar,
            &eff_notes,
        );
        let mut c = Vec::new();
        let mut m = false;
        check_field_diff("provider_name", opt_str(&ls.vendor_name), Some(&provider), &mut c, &mut m);
        check_field_diff("started_at_utc", Some(&ls.started_at_utc.to_string()), Some(&started_at_utc.to_string()), &mut c, &mut m);
        check_field_diff("linked_account_id", ls.linked_account_id.as_deref(), linked_account_id.as_deref(), &mut c, &mut m);
        if ls.auto_renew && inc_auto_renew == Some(false) {
            c.push("auto_renew".to_string());
        }
        check_field_diff("expiry_local_date", Some(&ls.expiry_local_date), Some(&expiry_local_date), &mut c, &mut m);
        check_field_diff("notes", opt_str(&detail.notes), inc_notes.as_deref(), &mut c, &mut m);

        let req = UpsertRecordRequest {
            record_id: Some(existing_id.clone()),
            record_type: RecordType::Subscription,
            title: Some(detail.title.clone()),
            notes: Some(eff_notes),
            tags: Some(detail.tags),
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
            provider_name: Some(provider),
            protocol: None,
            endpoint_host: None,
            plan_duration_days: None,
            plan_duration_months: dur_months.or(ls.plan_duration_months),
            billing_cycle_days: dur_days.or(ls.billing_cycle_days),
            started_at_utc: Some(started_at_utc),
            expires_at_utc: Some(expires_at_utc),
            expiry_local_date: Some(expiry_local_date),
            auto_renew: Some(eff_ar),
            config_secret: None,
            linked_account_id: eff_linked,
            linked_email: None,
            reminder_enabled: None,
            lead_days: inc_lead_days,
        };
        (h, c, req)
    };

    if incoming_hash == local_hash {
        return Ok(SyncOpOutcome {
            status: "unchanged".into(),
            record_id: Some(existing_id),
            conflict_id: None,
            revision: Some(detail.revision),
            linked_account_id,
            stub_created: Some(stub_created),
        });
    }

    if base_revision == Some(detail.revision) || conflicts.is_empty() {
        let status = if base_revision == Some(detail.revision) && !conflicts.is_empty() {
            "updated"
        } else {
            "merged"
        };
        let (id, rev) = session.upsert_record_inner(
            &eff_req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        Ok(SyncOpOutcome {
            status: status.into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id,
            stub_created: Some(stub_created),
        })
    } else {
        let cid = queue_conflict(
            session,
            &existing_id,
            Some(&ckey),
            p,
            &conflicts,
            client_id,
            idempotency_key,
            now_utc_ms,
        )?;
        Ok(SyncOpOutcome {
            status: "conflict_queued".into(),
            record_id: Some(existing_id),
            conflict_id: Some(cid),
            revision: Some(detail.revision),
            linked_account_id,
            stub_created: Some(stub_created),
        })
    }
}

#[allow(clippy::too_many_arguments)]
fn sync_note(
    session: &mut VaultSession,
    client_id: &str,
    idempotency_key: &str,
    explicit_record_id: Option<String>,
    base_revision: Option<i64>,
    p: &Value,
    now_utc_ms: i64,
    local_offset_minutes: i32,
) -> AkunResult<SyncOpOutcome> {
    let title = p
        .get("title")
        .and_then(|v| v.as_str())
        .map(normalize_whitespace)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| AkunError::InvalidRpcRequest("upsert_note requires title.".into()))?;
    let body = p
        .get("body")
        .or_else(|| p.get("notes"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let match_by_title = p
        .get("match_by_title")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    let tags: Option<Vec<String>> = p
        .get("tags")
        .and_then(|v| serde_json::from_value(v.clone()).ok());
    let ckey = note_canonical_key(&title, match_by_title);

    let target_id = if explicit_record_id.is_some() || ckey.is_some() {
        find_target_by_id_or_key(session, explicit_record_id.as_deref(), ckey.as_deref(), RecordType::Note)?
    } else {
        None
    };

    let Some(existing_id) = target_id else {
        let req = UpsertRecordRequest {
            record_id: None,
            record_type: RecordType::Note,
            title: Some(title),
            notes: Some(body),
            tags,
            match_by_title,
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
        };
        let (id, rev) = session.upsert_record_inner(
            &req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        return Ok(SyncOpOutcome {
            status: "created".into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id: None,
            stub_created: None,
        });
    };

    let detail = session.get_record_detail(&existing_id, true)?;
    let eff_tags = tags.clone().unwrap_or_else(|| detail.tags.clone());
    let tags_json = serde_json::to_string(&eff_tags).unwrap_or_else(|_| "[]".into());
    let inc_hash = hash_note(&title, &body, &tags_json);
    let local_hash: String = session.conn.query_row(
        "SELECT content_hash FROM records WHERE id = ?1",
        [&existing_id],
        |r| r.get(0),
    )?;
    if inc_hash == local_hash {
        return Ok(SyncOpOutcome {
            status: "unchanged".into(),
            record_id: Some(existing_id),
            conflict_id: None,
            revision: Some(detail.revision),
            linked_account_id: None,
            stub_created: None,
        });
    }

    let mut conflicts = Vec::new();
    let mut merged = false;
    check_field_diff("title", opt_str(&detail.title), Some(&title), &mut conflicts, &mut merged);
    check_field_diff("body", opt_str(&detail.notes), opt_str(&body), &mut conflicts, &mut merged);

    if base_revision == Some(detail.revision) || conflicts.is_empty() {
        let status = if base_revision == Some(detail.revision) && !conflicts.is_empty() {
            "updated"
        } else {
            "merged"
        };
        let req = UpsertRecordRequest {
            record_id: Some(existing_id.clone()),
            record_type: RecordType::Note,
            title: Some(title),
            notes: Some(body),
            tags: Some(eff_tags),
            match_by_title,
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
        };
        let (id, rev) = session.upsert_record_inner(
            &req,
            SourceOrigin::AiMcp,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        Ok(SyncOpOutcome {
            status: status.into(),
            record_id: Some(id),
            conflict_id: None,
            revision: Some(rev),
            linked_account_id: None,
            stub_created: None,
        })
    } else {
        let cid = queue_conflict(
            session,
            &existing_id,
            ckey.as_deref(),
            p,
            &conflicts,
            client_id,
            idempotency_key,
            now_utc_ms,
        )?;
        Ok(SyncOpOutcome {
            status: "conflict_queued".into(),
            record_id: Some(existing_id),
            conflict_id: Some(cid),
            revision: Some(detail.revision),
            linked_account_id: None,
            stub_created: None,
        })
    }
}

fn find_target_by_id_or_key(
    session: &VaultSession,
    explicit_id: Option<&str>,
    canonical_key: Option<&str>,
    rtype: RecordType,
) -> AkunResult<Option<String>> {
    if let Some(id) = explicit_id {
        let stored_type: Option<String> = session
            .conn
            .query_row("SELECT record_type FROM records WHERE id = ?1", [id], |r| r.get(0))
            .optional()?;
        return match stored_type {
            Some(t) if t != rtype.as_str() => Err(AkunError::InvalidRpcRequest(format!(
                "record_id belongs to a {} record, not {}.",
                t,
                rtype.as_str()
            ))),
            Some(_) => Ok(Some(id.to_string())),
            None => Ok(None),
        };
    }
    if let Some(ckey) = canonical_key {
        return Ok(session
            .conn
            .query_row(
                "SELECT id FROM records WHERE canonical_key = ?1 AND record_type = ?2 AND is_archived = 0 LIMIT 1",
                params![ckey, rtype.as_str()],
                |r| r.get(0),
            )
            .optional()?);
    }
    Ok(None)
}

#[allow(clippy::too_many_arguments)]
fn queue_conflict(
    session: &VaultSession,
    target_record_id: &str,
    canonical_key: Option<&str>,
    incoming: &Value,
    conflicting_fields: &[String],
    client_id: &str,
    idempotency_key: &str,
    now_utc_ms: i64,
) -> AkunResult<String> {
    let conflict_id = new_uuid_v7();
    let incoming_str = serde_json::to_string(incoming).unwrap_or_else(|_| "{}".into());
    let fields_str = serde_json::to_string(conflicting_fields).unwrap_or_else(|_| "[]".into());
    session.conn.execute(
        "INSERT INTO sync_conflicts (conflict_id, target_record_id, canonical_key, incoming_payload_json, conflicting_fields_json, client_id, idempotency_key, detected_at_utc, status, resolved_at_utc)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 'pending', NULL)",
        params![
            conflict_id,
            target_record_id,
            canonical_key,
            incoming_str,
            fields_str,
            client_id,
            idempotency_key,
            now_utc_ms
        ],
    )?;
    Ok(conflict_id)
}

fn check_field_diff(
    field_name: &str,
    local: Option<&str>,
    incoming: Option<&str>,
    conflicts: &mut Vec<String>,
    non_destructive: &mut bool,
) {
    let Some(inc) = incoming.filter(|s| !s.trim().is_empty()) else {
        return;
    };
    match local.filter(|s| !s.trim().is_empty()) {
        None => {
            *non_destructive = true;
        }
        Some(loc) if loc == inc => {}
        Some(_) => {
            conflicts.push(field_name.to_string());
        }
    }
}

fn opt_str(s: &str) -> Option<&str> {
    if s.trim().is_empty() {
        None
    } else {
        Some(s)
    }
}

fn opt_nonempty_str(v: &Value, key: &str) -> Option<String> {
    v.get(key)
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
}

/// Like `opt_nonempty_str`, but keeps surrounding whitespace because it can be part of a secret.
fn opt_secret(v: &Value, key: &str) -> Option<String> {
    v.get(key)
        .and_then(|x| x.as_str())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
}

fn missing_plan() -> AkunError {
    AkunError::RecordNotFound("Plan detail missing for matched record.".into())
}
