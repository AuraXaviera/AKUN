use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use rusqlite::serialize::OwnedData;
use rusqlite::{ffi, params, Connection, DatabaseName, OptionalExtension};
use std::fs;
use std::path::{Path, PathBuf};
use std::ptr::NonNull;
use uuid::Uuid;
use zeroize::Zeroizing;

use crate::crypto::kdf::{generate_random_bytes, KdfParams};
use crate::crypto::sealed_inbox::{
    count_sealed_frames, generate_x25519_keypair, read_and_open_sealed_inbox,
};
use crate::crypto::vault_format::{
    atomic_write_file, decrypt_vault_file_bytes, encrypt_vault_file_bytes,
    unwrap_dek_with_passphrase, wrap_dek_with_passphrase, VaultHeader, HEADER_LEN,
};
use crate::error::{AkunError, AkunResult};
use crate::expiry::calendar::{
    add_days, add_months_clamped, days_remaining, format_iso_date, local_date_to_utc_ms,
    parse_iso_date, utc_ms_to_local_date,
};
use crate::expiry::policy::{classify_expiry_state, compute_next_trigger_utc, DEFAULT_LEAD_DAYS};
use crate::model::{
    ConflictResolutionRequest, CredentialDetail, EsimDetail, ExpiryAckAction, ExpiryQueueItem,
    InitEnvResult, LinkedAccountPreview, LinkedServicePreview, QueryFilter, RecordDetail,
    RecordSummary, RecordType, ReminderManifest, ReminderManifestItem, ReminderPolicyView,
    SourceOrigin, SubscriptionDetail, SyncConflictView, UpsertRecordRequest, VpnProxyDetail,
};
use crate::sync::canonical::{
    credential_canonical_key, email_host, esim_canonical_key, hash_credential, hash_esim,
    hash_note, hash_subscription, hash_vpn_proxy, normalize_domain_or_service, normalize_e164,
    normalize_email_or_username, normalize_whitespace, note_canonical_key,
    subscription_canonical_key, vpn_canonical_key,
};
use crate::vault::schema::{enforce_foreign_keys, init_schema, run_bounded_pruning, SCHEMA_VERSION};

pub const VAULT_FILE_NAME: &str = "vault.akun";
pub const SEALED_INBOX_FILE_NAME: &str = "sealed_inbox.akun";
pub const REMINDER_MANIFEST_FILE_NAME: &str = "reminder_manifest.json";

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct UnlockSummary {
    pub pending_sealed_count: usize,
    pub pending_conflicts: usize,
    pub warning: Option<String>,
    pub sealed_pub_b64: String,
    pub biometric_flag_set: bool,
}

pub struct VaultSession {
    pub vault_dir: PathBuf,
    pub conn: Connection,
    dek: Zeroizing<[u8; 32]>,
    sealed_priv: Zeroizing<[u8; 32]>,
    pub header: VaultHeader,
    pub last_activity_utc_ms: i64,
    pub auto_lock_timeout_ms: Option<i64>,
    pub manifest_generation: u64,
    pub global_lead_days: Vec<i32>,
    pub overdue_alert_enabled: bool,
    pub lockscreen_private: bool,
}

impl Drop for VaultSession {
    fn drop(&mut self) {
        // DEK & sealed_priv are Zeroizing<[u8; 32]> so they zeroize automatically on drop.
    }
}

pub fn vault_path(vault_dir: &Path) -> PathBuf {
    vault_dir.join(VAULT_FILE_NAME)
}

pub fn sealed_inbox_path(vault_dir: &Path) -> PathBuf {
    vault_dir.join(SEALED_INBOX_FILE_NAME)
}

pub fn reminder_manifest_path(vault_dir: &Path) -> PathBuf {
    vault_dir.join(REMINDER_MANIFEST_FILE_NAME)
}

pub fn read_vault_header_only(vault_dir: &Path) -> AkunResult<VaultHeader> {
    let vp = vault_path(vault_dir);
    if !vp.exists() {
        return Err(AkunError::VaultNotFound("Vault file does not exist.".into()));
    }
    let bytes = fs::read(&vp)?;
    if bytes.len() < HEADER_LEN {
        return Err(AkunError::HeaderCorruptOrTampered(
            "Vault file is truncated.".into(),
        ));
    }
    VaultHeader::from_bytes(&bytes[0..HEADER_LEN])
}

pub fn init_env(vault_dir: &Path) -> AkunResult<InitEnvResult> {
    fs::create_dir_all(vault_dir)?;
    let vp = vault_path(vault_dir);
    if !vp.exists() {
        return Ok(InitEnvResult {
            vault_exists: false,
            sealed_pub_b64: None,
            pending_sealed_count: 0,
            biometric_flag_set: false,
        });
    }
    let header = read_vault_header_only(vault_dir)?;
    let (pending_sealed_count, _) = count_sealed_frames(&sealed_inbox_path(vault_dir))?;
    Ok(InitEnvResult {
        vault_exists: true,
        sealed_pub_b64: Some(B64.encode(header.sealed_pub)),
        pending_sealed_count,
        biometric_flag_set: header.biometric_expected(),
    })
}

pub fn vault_exists(vault_dir: &Path) -> bool {
    vault_path(vault_dir).exists()
}

pub fn new_uuid_v7() -> String {
    Uuid::now_v7().to_string()
}

impl VaultSession {
    pub fn create(
        vault_dir: &Path,
        passphrase: &[u8],
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<Self> {
        Self::create_with_kdf(
            vault_dir,
            passphrase,
            now_utc_ms,
            local_offset_minutes,
            KdfParams::default(),
        )
    }

    pub fn create_with_kdf(
        vault_dir: &Path,
        passphrase: &[u8],
        now_utc_ms: i64,
        local_offset_minutes: i32,
        kdf: KdfParams,
    ) -> AkunResult<Self> {
        if passphrase.is_empty() {
            return Err(AkunError::InvalidPassphrase(
                "Master passphrase cannot be empty.".into(),
            ));
        }
        fs::create_dir_all(vault_dir)?;
        let vp = vault_path(vault_dir);
        if vp.exists() {
            return Err(AkunError::VaultAlreadyExists(
                "A vault already exists in this directory.".into(),
            ));
        }

        let dek = generate_random_bytes::<32>();
        let (sealed_priv, sealed_pub) = generate_x25519_keypair();
        let header = wrap_dek_with_passphrase(&dek, passphrase, 0, sealed_pub, kdf)?;

        let conn = Connection::open_in_memory()?;
        init_schema(&conn)?;
        enforce_foreign_keys(&conn)?;

        let vault_id = new_uuid_v7();
        conn.execute(
            "INSERT INTO vault_meta (singleton_id, schema_version, vault_id, device_x25519_pub, device_x25519_priv, created_at_utc, last_sync_at_utc)
             VALUES (1, ?1, ?2, ?3, ?4, ?5, NULL)",
            params![
                SCHEMA_VERSION,
                vault_id,
                sealed_pub.as_slice(),
                sealed_priv.as_slice(),
                now_utc_ms
            ],
        )?;

        let mut session = Self {
            vault_dir: vault_dir.to_path_buf(),
            conn,
            dek,
            sealed_priv,
            header,
            last_activity_utc_ms: now_utc_ms,
            auto_lock_timeout_ms: Some(120_000), // 2m default
            manifest_generation: 1,
            global_lead_days: DEFAULT_LEAD_DAYS.to_vec(),
            overdue_alert_enabled: false,
            lockscreen_private: true,
        };

        session.persist_vault_atomic()?;
        let today = format_iso_date(utc_ms_to_local_date(now_utc_ms, local_offset_minutes));
        session.write_reminder_manifest(&today, local_offset_minutes, now_utc_ms)?;
        Ok(session)
    }

    pub fn unlock_with_passphrase(
        vault_dir: &Path,
        passphrase: &[u8],
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<(Self, UnlockSummary)> {
        let vp = vault_path(vault_dir);
        if !vp.exists() {
            return Err(AkunError::VaultNotFound("Vault file does not exist.".into()));
        }
        let file_bytes = fs::read(&vp)?;
        let header_preview = VaultHeader::from_bytes(&file_bytes)?;
        let dek = unwrap_dek_with_passphrase(&header_preview, passphrase)?;
        Self::unlock_from_bytes(vault_dir, &file_bytes, dek, now_utc_ms, local_offset_minutes)
    }

    pub fn unlock_with_dek(
        vault_dir: &Path,
        dek_slice: &[u8],
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<(Self, UnlockSummary)> {
        if dek_slice.len() != 32 {
            return Err(AkunError::DekInvalid("DEK must be exactly 32 bytes.".into()));
        }
        let vp = vault_path(vault_dir);
        if !vp.exists() {
            return Err(AkunError::VaultNotFound("Vault file does not exist.".into()));
        }
        let file_bytes = fs::read(&vp)?;
        let mut dek = Zeroizing::new([0u8; 32]);
        dek.copy_from_slice(dek_slice);
        Self::unlock_from_bytes(vault_dir, &file_bytes, dek, now_utc_ms, local_offset_minutes)
    }

    fn unlock_from_bytes(
        vault_dir: &Path,
        file_bytes: &[u8],
        dek: Zeroizing<[u8; 32]>,
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<(Self, UnlockSummary)> {
        let (header, db_bytes) = decrypt_vault_file_bytes(file_bytes, &dek)?;
        let mut conn = Connection::open_in_memory()?;
        {
            let raw_ptr = unsafe { ffi::sqlite3_malloc64(db_bytes.len() as u64) as *mut u8 };
            let Some(non_null) = NonNull::new(raw_ptr) else {
                return Err(AkunError::StorageIoError(
                    "SQLite memory allocation failed during deserialize.".into(),
                ));
            };
            unsafe {
                std::ptr::copy_nonoverlapping(db_bytes.as_ptr(), non_null.as_ptr(), db_bytes.len());
            }
            let owned = unsafe { OwnedData::from_raw_nonnull(non_null, db_bytes.len()) };
            conn.deserialize(DatabaseName::Main, owned, false)
                .map_err(|_| {
                    AkunError::HeaderCorruptOrTampered("Failed to deserialize SQLite vault.".into())
                })?;
        }
        enforce_foreign_keys(&conn)?;

        // Clean any leftover vault.akun.tmp only after verifying vault.akun integrity.
        let leftover_tmp = vault_dir.join(format!("{}.tmp", VAULT_FILE_NAME));
        if leftover_tmp.exists() {
            let _ = fs::remove_file(leftover_tmp);
        }

        let priv_vec: Vec<u8> = conn.query_row(
            "SELECT device_x25519_priv FROM vault_meta WHERE singleton_id = 1",
            [],
            |r| r.get(0),
        )?;
        if priv_vec.len() != 32 {
            return Err(AkunError::HeaderCorruptOrTampered(
                "Stored X25519 private key is invalid.".into(),
            ));
        }
        let mut sealed_priv = Zeroizing::new([0u8; 32]);
        sealed_priv.copy_from_slice(&priv_vec);

        let existing_gen = read_existing_manifest_generation(vault_dir).unwrap_or(0);

        let mut session = Self {
            vault_dir: vault_dir.to_path_buf(),
            conn,
            dek,
            sealed_priv,
            header,
            last_activity_utc_ms: now_utc_ms,
            auto_lock_timeout_ms: Some(120_000),
            manifest_generation: existing_gen.max(1),
            global_lead_days: DEFAULT_LEAD_DAYS.to_vec(),
            overdue_alert_enabled: false,
            lockscreen_private: true,
        };

        // Reconcile existing manifest if present on disk
        let mp = reminder_manifest_path(vault_dir);
        if mp.exists() {
            if let Ok(m_str) = fs::read_to_string(&mp) {
                let _ = session.reconcile_manifest(&m_str, now_utc_ms);
            }
        }

        // Crash-safe sealed_inbox.akun ingestion (03 § 3.2):
        // Commit vault.akun atomically BEFORE truncating sealed_inbox.akun!
        let (ingested_count, partial_discarded) =
            session.ingest_sealed_inbox(now_utc_ms, local_offset_minutes)?;

        let warning = if partial_discarded {
            Some("partial_trailing_frame_discarded".to_string())
        } else {
            None
        };

        let pending_conflicts = session.count_pending_conflicts()?;
        let today = format_iso_date(utc_ms_to_local_date(now_utc_ms, local_offset_minutes));
        session.write_reminder_manifest(&today, local_offset_minutes, now_utc_ms)?;

        let summary = UnlockSummary {
            pending_sealed_count: ingested_count,
            pending_conflicts,
            warning,
            sealed_pub_b64: B64.encode(session.header.sealed_pub),
            biometric_flag_set: session.header.biometric_expected(),
        };

        Ok((session, summary))
    }

    pub fn export_dek_bytes(&self) -> Zeroizing<[u8; 32]> {
        self.dek.clone()
    }

    pub fn touch_activity(&mut self, now_utc_ms: i64) {
        self.last_activity_utc_ms = now_utc_ms;
    }

    pub fn is_auto_lock_expired(&self, now_utc_ms: i64) -> bool {
        match self.auto_lock_timeout_ms {
            Some(0) => true,
            Some(timeout) if timeout > 0 => now_utc_ms.saturating_sub(self.last_activity_utc_ms) >= timeout,
            _ => false,
        }
    }

    pub fn persist_vault_atomic(&mut self) -> AkunResult<()> {
        let serialized = self
            .conn
            .serialize(DatabaseName::Main)
            .map_err(|_| AkunError::StorageIoError("Failed to serialize :memory: SQLite.".into()))?;
        let file_bytes = encrypt_vault_file_bytes(&mut self.header, &self.dek, &serialized)?;
        atomic_write_file(&vault_path(&self.vault_dir), &file_bytes)?;
        Ok(())
    }

    pub fn change_passphrase(
        &mut self,
        old_passphrase: &[u8],
        new_passphrase: &[u8],
    ) -> AkunResult<()> {
        if new_passphrase.is_empty() {
            return Err(AkunError::InvalidPassphrase(
                "New master passphrase cannot be empty.".into(),
            ));
        }
        // Verify old passphrase against current header
        let _verified = unwrap_dek_with_passphrase(&self.header, old_passphrase)?;
        // Re-wrap the SAME DEK so bio_key_wrap.bin remains completely valid!
        let new_header = wrap_dek_with_passphrase(
            &self.dek,
            new_passphrase,
            self.header.flags,
            self.header.sealed_pub,
            self.header.kdf,
        )?;
        self.header = new_header;
        // persist_vault_atomic generates a fresh payload_nonce and binds updated header as AAD.
        self.persist_vault_atomic()
    }

    pub fn set_biometric_flag(&mut self, enabled: bool) -> AkunResult<()> {
        self.header.set_biometric_expected(enabled);
        self.persist_vault_atomic()
    }

    fn ingest_sealed_inbox(
        &mut self,
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<(usize, bool)> {
        let inbox = sealed_inbox_path(&self.vault_dir);
        if !inbox.exists() {
            return Ok((0, false));
        }
        let scan = read_and_open_sealed_inbox(&inbox, &self.sealed_priv, &self.header.sealed_pub)?;
        if scan.frames.is_empty() && !scan.partial_trailing_frame_discarded {
            let _ = fs::remove_file(&inbox);
            return Ok((0, false));
        }

        let applied_count = scan.frames.len();
        let today = format_iso_date(utc_ms_to_local_date(now_utc_ms, local_offset_minutes));

        for frame in &scan.frames {
            let parsed: serde_json::Value =
                serde_json::from_str(&frame.payload_json).map_err(|_| {
                    AkunError::HeaderCorruptOrTampered("Malformed JSON inside sealed inbox frame.".into())
                })?;

            // Verify AAD-bound client_id & idempotency_key match inner payload
            let inner_cid = parsed
                .get("client_id")
                .and_then(|v| v.as_str())
                .unwrap_or(&frame.client_id);
            let inner_idem = parsed
                .get("idempotency_key")
                .and_then(|v| v.as_str())
                .unwrap_or(&frame.idempotency_key);
            if inner_cid != frame.client_id || inner_idem != frame.idempotency_key {
                return Err(AkunError::HeaderCorruptOrTampered(
                    "Sealed frame inner identity mismatch with AAD header.".into(),
                ));
            }

            let op = parsed.get("op").and_then(|v| v.as_str()).unwrap_or("");
            let params = parsed
                .get("params")
                .cloned()
                .unwrap_or(serde_json::Value::Null);
            let _ = crate::sync::dedup::apply_sync_operation(
                self,
                &frame.client_id,
                op,
                &params,
                now_utc_ms,
                &today,
                local_offset_minutes,
                false, // defer commit until whole inbox completes
            )?;
        }

        if scan.partial_trailing_frame_discarded {
            self.write_audit(
                "partial_trailing_frame_discarded",
                None,
                "system",
                "Discarded truncated trailing frame at EOF of sealed_inbox.akun during unlock.",
                now_utc_ms,
            )?;
        }

        run_bounded_pruning(&self.conn, now_utc_ms)?;

        // CRITICAL CRASH-SAFE ORDER (03 § 3.2):
        // Step 4: Atomically persist vault.akun FIRST.
        self.persist_vault_atomic()?;
        // Step 5: ONLY AFTER vault.akun rename succeeds, remove/truncate sealed_inbox.akun.
        if inbox.exists() {
            fs::remove_file(&inbox)?;
        }

        Ok((applied_count, scan.partial_trailing_frame_discarded))
    }

    pub fn write_audit(
        &self,
        event_type: &str,
        record_id: Option<&str>,
        actor: &str,
        summary: &str,
        now_utc_ms: i64,
    ) -> AkunResult<()> {
        self.conn.execute(
            "INSERT INTO audit_log (id, event_type, record_id, actor, summary, created_at_utc)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![new_uuid_v7(), event_type, record_id, actor, summary, now_utc_ms],
        )?;
        Ok(())
    }

    pub fn count_pending_conflicts(&self) -> AkunResult<usize> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM sync_conflicts WHERE status = 'pending'",
            [],
            |r| r.get(0),
        )?;
        Ok(count.max(0) as usize)
    }

    /// Resolves an existing active credential by email, or creates a password-nullable stub (`password_secret = NULL`).
    pub fn resolve_or_stub_linked_account(
        &self,
        email: &str,
        origin: SourceOrigin,
        now_utc_ms: i64,
    ) -> AkunResult<(String, bool)> {
        let norm_email = normalize_email_or_username(email);
        if norm_email.is_empty() {
            return Err(AkunError::InvalidRpcRequest(
                "linked_email cannot be empty.".into(),
            ));
        }

        // First look up any active credential matching email_or_username case-insensitively
        let existing: Option<String> = self
            .conn
            .query_row(
                "SELECT c.record_id FROM credentials c
                 JOIN records r ON r.id = c.record_id
                 WHERE LOWER(c.email_or_username) = ?1 AND r.is_archived = 0
                 ORDER BY r.updated_at_utc DESC LIMIT 1",
                [&norm_email],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(id) = existing {
            return Ok((id, false));
        }

        let derived_domain = if norm_email.ends_with("@gmail.com") {
            "gmail.com".to_string()
        } else {
            email_host(&norm_email).unwrap_or_else(|| "account".to_string())
        };
        let service_name = if derived_domain == "gmail.com" {
            "Google".to_string()
        } else {
            derived_domain.clone()
        };
        let ckey = credential_canonical_key(&derived_domain, &service_name, &norm_email);

        // Also check by canonical_key
        let existing_ckey: Option<String> = self
            .conn
            .query_row(
                "SELECT id FROM records WHERE canonical_key = ?1 AND is_archived = 0 AND record_type = 'credential' LIMIT 1",
                [&ckey],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(id) = existing_ckey {
            return Ok((id, false));
        }

        let id = new_uuid_v7();
        let chash = hash_credential(
            &service_name,
            &derived_domain,
            &norm_email,
            None,
            None,
            "",
            "",
        );
        self.conn.execute(
            "INSERT INTO records (id, record_type, title, canonical_key, notes, tags_json, is_archived, revision, content_hash, source_origin, created_at_utc, updated_at_utc)
             VALUES (?1, 'credential', ?2, ?3, '', '[]', 0, 1, ?4, ?5, ?6, ?6)",
            params![id, service_name, ckey, chash, origin.as_str(), now_utc_ms],
        )?;
        self.conn.execute(
            "INSERT INTO credentials (record_id, service_name, service_domain, email_or_username, password_secret, totp_secret, recovery_notes)
             VALUES (?1, ?2, ?3, ?4, NULL, NULL, '')",
            params![id, service_name, derived_domain, norm_email],
        )?;
        Ok((id, true))
    }

    pub fn upsert_record_manual(
        &mut self,
        req: &UpsertRecordRequest,
        origin: SourceOrigin,
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<(String, i64)> {
        let (record_id, rev) = self.upsert_record_inner(
            req,
            origin,
            now_utc_ms,
            local_offset_minutes,
            true,
        )?;
        Ok((record_id, rev))
    }

    pub fn upsert_record_inner(
        &mut self,
        req: &UpsertRecordRequest,
        origin: SourceOrigin,
        now_utc_ms: i64,
        local_offset_minutes: i32,
        commit_disk: bool,
    ) -> AkunResult<(String, i64)> {
        let is_update = req
            .record_id
            .as_deref()
            .map(|id| !id.trim().is_empty())
            .unwrap_or(false);
        let record_id = req
            .record_id
            .clone()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(new_uuid_v7);

        let tags_json = serde_json::to_string(req.tags.as_deref().unwrap_or(&[]))
            .unwrap_or_else(|_| "[]".to_string());
        let notes = req.notes.clone().unwrap_or_default();

        // Resolve linked_account_id if linked_email provided
        let linked_account_id = if let Some(ref lid) = req.linked_account_id {
            if lid.trim().is_empty() {
                None
            } else {
                let exists: Option<String> = self
                    .conn
                    .query_row("SELECT id FROM records WHERE id = ?1", [lid], |r| r.get(0))
                    .optional()?;
                if exists.is_none() {
                    return Err(AkunError::LinkedParentNotFound(
                        "Linked account record does not exist.".into(),
                    ));
                }
                Some(lid.clone())
            }
        } else if let Some(ref email) = req.linked_email {
            if email.trim().is_empty() {
                None
            } else {
                let (stub_id, _) = self.resolve_or_stub_linked_account(email, origin, now_utc_ms)?;
                Some(stub_id)
            }
        } else {
            None
        };

        let existing_rev: Option<i64> = if is_update {
            self.conn
                .query_row(
                    "SELECT revision FROM records WHERE id = ?1",
                    [&record_id],
                    |r| r.get(0),
                )
                .optional()?
        } else {
            None
        };

        let new_rev = existing_rev.map(|r| r + 1).unwrap_or(1);

        match req.record_type {
            RecordType::Note => {
                let title = req
                    .title
                    .as_deref()
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "Untitled note".to_string());
                let ckey = note_canonical_key(&title, req.match_by_title);
                let chash = hash_note(&title, &notes, &tags_json);
                self.write_base_record(
                    &record_id,
                    RecordType::Note,
                    &title,
                    ckey.as_deref(),
                    &notes,
                    &tags_json,
                    new_rev,
                    &chash,
                    origin,
                    now_utc_ms,
                    existing_rev.is_some(),
                )?;
            }
            RecordType::Credential => {
                let email = normalize_email_or_username(
                    req.email_or_username.as_deref().unwrap_or(""),
                );
                if email.is_empty() {
                    return Err(AkunError::InvalidRpcRequest(
                        "Credential requires email_or_username.".into(),
                    ));
                }
                let service_name = req
                    .service_name
                    .as_deref()
                    .or(req.title.as_deref())
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| email_host(&email).unwrap_or_else(|| "Account".into()));
                let service_domain = normalize_domain_or_service(
                    req.service_domain.as_deref().unwrap_or(""),
                    &service_name,
                    &email,
                );
                let title = req
                    .title
                    .as_deref()
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| service_name.clone());
                let ckey = credential_canonical_key(&service_domain, &service_name, &email);

                // Preserve existing secrets on manual update if omitted (None)
                let (existing_pw, existing_totp, existing_rec): (Option<String>, Option<String>, String) =
                    if existing_rev.is_some() {
                        self.conn
                            .query_row(
                                "SELECT password_secret, totp_secret, recovery_notes FROM credentials WHERE record_id = ?1",
                                [&record_id],
                                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                            )
                            .optional()?
                            .unwrap_or((None, None, String::new()))
                    } else {
                        (None, None, String::new())
                    };
                let pw = req.password_secret.clone().or(existing_pw);
                let totp = req.totp_secret.clone().or(existing_totp);
                let rec = req.recovery_notes.clone().unwrap_or(existing_rec);

                let chash = hash_credential(
                    &service_name,
                    &service_domain,
                    &email,
                    pw.as_deref(),
                    totp.as_deref(),
                    &rec,
                    &notes,
                );
                self.write_base_record(
                    &record_id,
                    RecordType::Credential,
                    &title,
                    Some(&ckey),
                    &notes,
                    &tags_json,
                    new_rev,
                    &chash,
                    origin,
                    now_utc_ms,
                    existing_rev.is_some(),
                )?;
                self.conn.execute(
                    "INSERT INTO credentials (record_id, service_name, service_domain, email_or_username, password_secret, totp_secret, recovery_notes)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
                     ON CONFLICT(record_id) DO UPDATE SET
                       service_name = excluded.service_name,
                       service_domain = excluded.service_domain,
                       email_or_username = excluded.email_or_username,
                       password_secret = excluded.password_secret,
                       totp_secret = excluded.totp_secret,
                       recovery_notes = excluded.recovery_notes",
                    params![record_id, service_name, service_domain, email, pw, totp, rec],
                )?;
            }
            RecordType::Esim => {
                let phone = normalize_e164(req.phone_number_e164.as_deref().unwrap_or(""))?;
                let carrier = req
                    .carrier_name
                    .as_deref()
                    .or(req.title.as_deref())
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| {
                        AkunError::InvalidRpcRequest("eSIM requires carrier_name.".into())
                    })?;
                let title = req
                    .title
                    .as_deref()
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| carrier.clone());
                let ckey = esim_canonical_key(&phone)?;
                let (expires_at_utc, expiry_local_date) = resolve_optional_expiry(
                    req.started_at_utc.or(req.activated_at_utc).unwrap_or(now_utc_ms),
                    req.expires_at_utc,
                    req.expiry_local_date.as_deref(),
                    req.plan_duration_months,
                    req.plan_duration_days,
                    local_offset_minutes,
                )?;
                let plan_name = req.plan_name.clone().unwrap_or_default();
                let grace_days = req.grace_days.unwrap_or(0).max(0);

                let chash = hash_esim(
                    &phone,
                    &carrier,
                    req.iccid.as_deref(),
                    req.eid.as_deref(),
                    linked_account_id.as_deref(),
                    &plan_name,
                    req.activated_at_utc,
                    expires_at_utc,
                    expiry_local_date.as_deref(),
                    &notes,
                );
                self.write_base_record(
                    &record_id,
                    RecordType::Esim,
                    &title,
                    Some(&ckey),
                    &notes,
                    &tags_json,
                    new_rev,
                    &chash,
                    origin,
                    now_utc_ms,
                    existing_rev.is_some(),
                )?;
                self.conn.execute(
                    "INSERT INTO esim_records (record_id, phone_number_e164, carrier_name, iccid, eid, linked_account_id, plan_name, activated_at_utc, expires_at_utc, expiry_local_date, grace_days)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
                     ON CONFLICT(record_id) DO UPDATE SET
                       phone_number_e164 = excluded.phone_number_e164,
                       carrier_name = excluded.carrier_name,
                       iccid = excluded.iccid,
                       eid = excluded.eid,
                       linked_account_id = excluded.linked_account_id,
                       plan_name = excluded.plan_name,
                       activated_at_utc = excluded.activated_at_utc,
                       expires_at_utc = excluded.expires_at_utc,
                       expiry_local_date = excluded.expiry_local_date,
                       grace_days = excluded.grace_days",
                    params![
                        record_id,
                        phone,
                        carrier,
                        req.iccid,
                        req.eid,
                        linked_account_id,
                        plan_name,
                        req.activated_at_utc,
                        expires_at_utc,
                        expiry_local_date,
                        grace_days
                    ],
                )?;
                if expires_at_utc.is_some() {
                    self.upsert_reminder_policy(
                        &record_id,
                        req.reminder_enabled.unwrap_or(true),
                        req.lead_days.as_deref(),
                    )?;
                }
            }
            RecordType::VpnProxy => {
                let provider = req
                    .provider_name
                    .as_deref()
                    .or(req.title.as_deref())
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| {
                        AkunError::InvalidRpcRequest("VPN/Proxy requires provider_name.".into())
                    })?;
                let title = req
                    .title
                    .as_deref()
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| provider.clone());
                let started_at_utc = req.started_at_utc.unwrap_or(now_utc_ms);
                let (expires_at_utc, expiry_local_date) = resolve_required_expiry(
                    started_at_utc,
                    req.expires_at_utc,
                    req.expiry_local_date.as_deref(),
                    req.plan_duration_months,
                    req.plan_duration_days,
                    local_offset_minutes,
                )?;
                let linked_email_or_title = req
                    .linked_email
                    .as_deref()
                    .filter(|s| !s.trim().is_empty())
                    .map(|s| s.to_string())
                    .or_else(|| self.lookup_email_for_account(linked_account_id.as_deref()))
                    .unwrap_or_else(|| title.clone());
                let ckey = vpn_canonical_key(&provider, &linked_email_or_title);

                let existing_cfg: Option<String> = if existing_rev.is_some() {
                    self.conn
                        .query_row(
                            "SELECT config_secret FROM vpn_proxy_records WHERE record_id = ?1",
                            [&record_id],
                            |r| r.get(0),
                        )
                        .optional()?
                        .flatten()
                } else {
                    None
                };
                let config_secret = req.config_secret.clone().or(existing_cfg);
                let auto_renew = req.auto_renew.unwrap_or(false);

                let chash = hash_vpn_proxy(
                    &provider,
                    req.protocol.as_deref(),
                    req.endpoint_host.as_deref(),
                    linked_account_id.as_deref(),
                    started_at_utc,
                    expires_at_utc,
                    &expiry_local_date,
                    config_secret.as_deref(),
                    &notes,
                );
                self.write_base_record(
                    &record_id,
                    RecordType::VpnProxy,
                    &title,
                    Some(&ckey),
                    &notes,
                    &tags_json,
                    new_rev,
                    &chash,
                    origin,
                    now_utc_ms,
                    existing_rev.is_some(),
                )?;
                self.conn.execute(
                    "INSERT INTO vpn_proxy_records (record_id, provider_name, protocol, endpoint_host, linked_account_id, plan_duration_days, plan_duration_months, started_at_utc, expires_at_utc, expiry_local_date, auto_renew, config_secret)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)
                     ON CONFLICT(record_id) DO UPDATE SET
                       provider_name = excluded.provider_name,
                       protocol = excluded.protocol,
                       endpoint_host = excluded.endpoint_host,
                       linked_account_id = excluded.linked_account_id,
                       plan_duration_days = excluded.plan_duration_days,
                       plan_duration_months = excluded.plan_duration_months,
                       started_at_utc = excluded.started_at_utc,
                       expires_at_utc = excluded.expires_at_utc,
                       expiry_local_date = excluded.expiry_local_date,
                       auto_renew = excluded.auto_renew,
                       config_secret = excluded.config_secret",
                    params![
                        record_id,
                        provider,
                        req.protocol,
                        req.endpoint_host,
                        linked_account_id,
                        req.plan_duration_days,
                        req.plan_duration_months,
                        started_at_utc,
                        expires_at_utc,
                        expiry_local_date,
                        if auto_renew { 1 } else { 0 },
                        config_secret
                    ],
                )?;
                self.upsert_reminder_policy(
                    &record_id,
                    req.reminder_enabled.unwrap_or(true),
                    req.lead_days.as_deref(),
                )?;
            }
            RecordType::Subscription => {
                let vendor = req
                    .provider_name
                    .as_deref()
                    .or(req.title.as_deref())
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| {
                        AkunError::InvalidRpcRequest("Subscription requires vendor/provider_name.".into())
                    })?;
                let title = req
                    .title
                    .as_deref()
                    .map(normalize_whitespace)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| vendor.clone());
                let started_at_utc = req.started_at_utc.unwrap_or(now_utc_ms);
                let (expires_at_utc, expiry_local_date) = resolve_required_expiry(
                    started_at_utc,
                    req.expires_at_utc,
                    req.expiry_local_date.as_deref(),
                    req.plan_duration_months,
                    req.billing_cycle_days.or(req.plan_duration_days),
                    local_offset_minutes,
                )?;
                let linked_email_or_title = req
                    .linked_email
                    .as_deref()
                    .filter(|s| !s.trim().is_empty())
                    .map(|s| s.to_string())
                    .or_else(|| self.lookup_email_for_account(linked_account_id.as_deref()))
                    .unwrap_or_else(|| title.clone());
                let ckey = subscription_canonical_key(&vendor, &linked_email_or_title);
                let auto_renew = req.auto_renew.unwrap_or(false);
                let cycle_days = req.billing_cycle_days.or(req.plan_duration_days);

                let chash = hash_subscription(
                    &vendor,
                    linked_account_id.as_deref(),
                    req.plan_duration_months,
                    cycle_days,
                    started_at_utc,
                    expires_at_utc,
                    &expiry_local_date,
                    auto_renew,
                    &notes,
                );
                self.write_base_record(
                    &record_id,
                    RecordType::Subscription,
                    &title,
                    Some(&ckey),
                    &notes,
                    &tags_json,
                    new_rev,
                    &chash,
                    origin,
                    now_utc_ms,
                    existing_rev.is_some(),
                )?;
                self.conn.execute(
                    "INSERT INTO subscriptions (record_id, vendor_name, linked_account_id, plan_duration_months, started_at_utc, expires_at_utc, expiry_local_date, billing_cycle_days, auto_renew)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                     ON CONFLICT(record_id) DO UPDATE SET
                       vendor_name = excluded.vendor_name,
                       linked_account_id = excluded.linked_account_id,
                       plan_duration_months = excluded.plan_duration_months,
                       started_at_utc = excluded.started_at_utc,
                       expires_at_utc = excluded.expires_at_utc,
                       expiry_local_date = excluded.expiry_local_date,
                       billing_cycle_days = excluded.billing_cycle_days,
                       auto_renew = excluded.auto_renew",
                    params![
                        record_id,
                        vendor,
                        linked_account_id,
                        req.plan_duration_months,
                        started_at_utc,
                        expires_at_utc,
                        expiry_local_date,
                        cycle_days,
                        if auto_renew { 1 } else { 0 }
                    ],
                )?;
                self.upsert_reminder_policy(
                    &record_id,
                    req.reminder_enabled.unwrap_or(true),
                    req.lead_days.as_deref(),
                )?;
            }
        }

        self.write_audit(
            "record_upsert",
            Some(&record_id),
            match origin {
                SourceOrigin::Manual => "user",
                SourceOrigin::PcBridge => "bridge:pc",
                SourceOrigin::AiMcp => "bridge:ai_mcp",
            },
            &format!("Upserted {} record", req.record_type.as_str()),
            now_utc_ms,
        )?;

        if commit_disk {
            run_bounded_pruning(&self.conn, now_utc_ms)?;
            self.persist_vault_atomic()?;
            let today = format_iso_date(utc_ms_to_local_date(now_utc_ms, local_offset_minutes));
            self.write_reminder_manifest(&today, local_offset_minutes, now_utc_ms)?;
        }

        Ok((record_id, new_rev))
    }

    #[allow(clippy::too_many_arguments)]
    fn write_base_record(
        &self,
        id: &str,
        record_type: RecordType,
        title: &str,
        canonical_key: Option<&str>,
        notes: &str,
        tags_json: &str,
        revision: i64,
        content_hash: &str,
        origin: SourceOrigin,
        now_utc_ms: i64,
        is_update: bool,
    ) -> AkunResult<()> {
        if is_update {
            self.conn.execute(
                "UPDATE records SET title = ?2, canonical_key = ?3, notes = ?4, tags_json = ?5,
                    revision = ?6, content_hash = ?7, source_origin = ?8, updated_at_utc = ?9, is_archived = 0
                 WHERE id = ?1",
                params![
                    id,
                    title,
                    canonical_key,
                    notes,
                    tags_json,
                    revision,
                    content_hash,
                    origin.as_str(),
                    now_utc_ms
                ],
            )?;
        } else {
            self.conn.execute(
                "INSERT INTO records (id, record_type, title, canonical_key, notes, tags_json, is_archived, revision, content_hash, source_origin, created_at_utc, updated_at_utc)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0, ?7, ?8, ?9, ?10, ?10)",
                params![
                    id,
                    record_type.as_str(),
                    title,
                    canonical_key,
                    notes,
                    tags_json,
                    revision,
                    content_hash,
                    origin.as_str(),
                    now_utc_ms
                ],
            )?;
        }
        Ok(())
    }

    fn upsert_reminder_policy(
        &self,
        record_id: &str,
        enabled: bool,
        lead_days: Option<&[i32]>,
    ) -> AkunResult<()> {
        let lead_json = lead_days.map(|l| serde_json::to_string(l).unwrap_or_default());
        self.conn.execute(
            "INSERT INTO reminder_policies (record_id, enabled, lead_days_json)
             VALUES (?1, ?2, ?3)
             ON CONFLICT(record_id) DO UPDATE SET
               enabled = excluded.enabled,
               lead_days_json = COALESCE(excluded.lead_days_json, reminder_policies.lead_days_json)",
            params![record_id, if enabled { 1 } else { 0 }, lead_json],
        )?;
        Ok(())
    }

    fn lookup_email_for_account(&self, account_id: Option<&str>) -> Option<String> {
        let id = account_id?;
        self.conn
            .query_row(
                "SELECT email_or_username FROM credentials WHERE record_id = ?1",
                [id],
                |r| r.get(0),
            )
            .ok()
    }

    pub fn delete_record(
        &mut self,
        record_id: &str,
        hard_delete: bool,
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<bool> {
        let changed = if hard_delete {
            self.conn
                .execute("DELETE FROM records WHERE id = ?1", [record_id])?
        } else {
            self.conn.execute(
                "UPDATE records SET is_archived = 1, updated_at_utc = ?2 WHERE id = ?1",
                params![record_id, now_utc_ms],
            )?
        };
        if changed == 0 {
            return Err(AkunError::RecordNotFound("Record not found.".into()));
        }
        self.write_audit(
            "record_delete",
            Some(record_id),
            "user",
            if hard_delete {
                "Hard-deleted record"
            } else {
                "Archived record"
            },
            now_utc_ms,
        )?;
        run_bounded_pruning(&self.conn, now_utc_ms)?;
        self.persist_vault_atomic()?;
        let today = format_iso_date(utc_ms_to_local_date(now_utc_ms, local_offset_minutes));
        self.write_reminder_manifest(&today, local_offset_minutes, now_utc_ms)?;
        Ok(true)
    }

    pub fn restore_archived_record(
        &mut self,
        record_id: &str,
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<bool> {
        let changed = self.conn.execute(
            "UPDATE records SET is_archived = 0, updated_at_utc = ?2 WHERE id = ?1",
            params![record_id, now_utc_ms],
        )?;
        if changed == 0 {
            return Err(AkunError::RecordNotFound("Record not found.".into()));
        }
        self.persist_vault_atomic()?;
        let today = format_iso_date(utc_ms_to_local_date(now_utc_ms, local_offset_minutes));
        self.write_reminder_manifest(&today, local_offset_minutes, now_utc_ms)?;
        Ok(true)
    }

    pub fn query_records(&self, filter: &QueryFilter) -> AkunResult<Vec<RecordSummary>> {
        let limit = filter.limit.clamp(1, 500);
        let offset = filter.offset.max(0);
        let type_filter = filter
            .record_type
            .as_deref()
            .filter(|s| !s.is_empty() && *s != "all");
        let q_escaped = filter.query.as_deref().map(|q| {
            q.trim()
                .replace('\\', "\\\\")
                .replace('%', "\\%")
                .replace('_', "\\_")
        });
        let q_opt = q_escaped.as_deref().filter(|s| !s.is_empty());
        let tag_filter = filter.tag.as_deref().filter(|s| !s.is_empty());
        let include_archived = if filter.include_archived { 1 } else { 0 };

        let mut stmt = self.conn.prepare(
            "SELECT r.id, r.record_type, r.title, r.notes, r.tags_json, r.is_archived, r.revision, r.updated_at_utc,
                    c.service_name, c.service_domain, c.email_or_username,
                    (c.password_secret IS NOT NULL) AS has_pw,
                    (c.totp_secret IS NOT NULL) AS has_totp,
                    e.phone_number_e164, e.carrier_name,
                    v.provider_name, (v.config_secret IS NOT NULL) AS has_cfg,
                    s.vendor_name,
                    COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) AS expires_at_utc,
                    COALESCE(v.expiry_local_date, e.expiry_local_date, s.expiry_local_date) AS expiry_local_date,
                    COALESCE(e.linked_account_id, v.linked_account_id, s.linked_account_id) AS linked_account_id,
                    c_link.email_or_username AS linked_email
             FROM records r
             LEFT JOIN credentials c ON c.record_id = r.id
             LEFT JOIN esim_records e ON e.record_id = r.id
             LEFT JOIN vpn_proxy_records v ON v.record_id = r.id
             LEFT JOIN subscriptions s ON s.record_id = r.id
             LEFT JOIN records r_link
                    ON r_link.id = COALESCE(e.linked_account_id, v.linked_account_id, s.linked_account_id)
                   AND r_link.is_archived = 0
             LEFT JOIN credentials c_link ON c_link.record_id = r_link.id
             WHERE (?1 = 1 OR r.is_archived = 0)
               AND (?2 IS NULL OR r.record_type = ?2)
               AND (
                   ?3 IS NULL OR
                   r.title LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   r.notes LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   c.email_or_username LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   c.service_name LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   c.service_domain LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   e.phone_number_e164 LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   e.carrier_name LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   v.provider_name LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   s.vendor_name LIKE '%' || ?3 || '%' ESCAPE '\\' OR
                   c_link.email_or_username LIKE '%' || ?3 || '%' ESCAPE '\\'
               )
             ORDER BY r.updated_at_utc DESC
             LIMIT ?4 OFFSET ?5",
        )?;

        let rows = stmt.query_map(
            params![include_archived, type_filter, q_opt, limit, offset],
            |row| {
                let rtype_str: String = row.get(1)?;
                let rtype = RecordType::parse(&rtype_str).unwrap_or(RecordType::Note);
                let title: String = row.get(2)?;
                let notes: String = row.get(3)?;
                let tags_str: String = row.get(4)?;
                let tags: Vec<String> = serde_json::from_str(&tags_str).unwrap_or_default();
                let is_archived: i64 = row.get(5)?;
                let revision: i64 = row.get(6)?;
                let updated_at_utc: i64 = row.get(7)?;
                let service_domain: Option<String> = row.get(9)?;
                let email_or_username: Option<String> = row.get(10)?;
                let has_pw: i64 = row.get::<_, Option<i64>>(11)?.unwrap_or(0);
                let has_totp: i64 = row.get::<_, Option<i64>>(12)?.unwrap_or(0);
                let phone: Option<String> = row.get(13)?;
                let carrier: Option<String> = row.get(14)?;
                let vpn_prov: Option<String> = row.get(15)?;
                let has_cfg: i64 = row.get::<_, Option<i64>>(16)?.unwrap_or(0);
                let sub_vendor: Option<String> = row.get(17)?;
                let expires_at_utc: Option<i64> = row.get(18)?;
                let expiry_local_date: Option<String> = row.get(19)?;
                let linked_account_id: Option<String> = row.get(20)?;
                let linked_account_email: Option<String> = row.get(21)?;

                let provider_name = vpn_prov.or(carrier).or(sub_vendor);
                let subtitle = match rtype {
                    RecordType::Credential => email_or_username.clone().unwrap_or_default(),
                    RecordType::Esim => linked_account_email
                        .as_deref()
                        .map(|em| format!("Linked: {}", em))
                        .or_else(|| phone.clone())
                        .unwrap_or_default(),
                    RecordType::VpnProxy | RecordType::Subscription => linked_account_email
                        .as_deref()
                        .map(|em| format!("Linked: {}", em))
                        .unwrap_or_else(|| "Unlinked plan".to_string()),
                    RecordType::Note => notes.lines().next().unwrap_or("").chars().take(80).collect(),
                };

                Ok(RecordSummary {
                    id: row.get(0)?,
                    record_type: rtype,
                    title,
                    subtitle,
                    linked_account_email,
                    linked_account_id,
                    phone_number_e164: phone,
                    provider_name,
                    service_domain,
                    email_or_username,
                    has_password: has_pw != 0,
                    has_totp: has_totp != 0,
                    has_config_secret: has_cfg != 0,
                    expires_at_utc,
                    expiry_local_date,
                    is_archived: is_archived != 0,
                    revision,
                    tags,
                    updated_at_utc,
                })
            },
        )?;

        let mut results = Vec::new();
        for item in rows {
            let s = item?;
            if let Some(tf) = tag_filter {
                if !s.tags.iter().any(|t| t.eq_ignore_ascii_case(tf)) {
                    continue;
                }
            }
            results.push(s);
        }
        Ok(results)
    }

    pub fn get_record_detail(
        &self,
        record_id: &str,
        include_secrets: bool,
    ) -> AkunResult<RecordDetail> {
        let (rtype_str, title, canonical_key, notes, tags_str, is_archived, revision, source_str, created_at_utc, updated_at_utc): (
            String, String, Option<String>, String, String, i64, i64, String, i64, i64
        ) = self.conn.query_row(
            "SELECT record_type, title, canonical_key, notes, tags_json, is_archived, revision, source_origin, created_at_utc, updated_at_utc
             FROM records WHERE id = ?1",
            [record_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?, r.get(9)?)),
        )?;

        let record_type = RecordType::parse(&rtype_str).unwrap_or(RecordType::Note);
        let tags: Vec<String> = serde_json::from_str(&tags_str).unwrap_or_default();
        let source_origin = SourceOrigin::parse(&source_str);

        let mut credential = None;
        let mut esim = None;
        let mut vpn_proxy = None;
        let mut subscription = None;
        let mut linked_account_id: Option<String> = None;

        match record_type {
            RecordType::Credential => {
                credential = self
                    .conn
                    .query_row(
                        "SELECT service_name, service_domain, email_or_username, password_secret, totp_secret, recovery_notes
                         FROM credentials WHERE record_id = ?1",
                        [record_id],
                        |r| {
                            let pw: Option<String> = r.get(3)?;
                            let totp: Option<String> = r.get(4)?;
                            Ok(CredentialDetail {
                                service_name: r.get(0)?,
                                service_domain: r.get(1)?,
                                email_or_username: r.get(2)?,
                                has_password: pw.as_deref().map(|s| !s.is_empty()).unwrap_or(false),
                                has_totp: totp.as_deref().map(|s| !s.is_empty()).unwrap_or(false),
                                recovery_notes: r.get(5)?,
                                password_secret: if include_secrets { pw } else { None },
                                totp_secret: if include_secrets { totp } else { None },
                            })
                        },
                    )
                    .optional()?;
            }
            RecordType::Esim => {
                esim = self
                    .conn
                    .query_row(
                        "SELECT phone_number_e164, carrier_name, iccid, eid, linked_account_id, plan_name, activated_at_utc, expires_at_utc, expiry_local_date, grace_days
                         FROM esim_records WHERE record_id = ?1",
                        [record_id],
                        |r| {
                            Ok(EsimDetail {
                                phone_number_e164: r.get(0)?,
                                carrier_name: r.get(1)?,
                                iccid: r.get(2)?,
                                eid: r.get(3)?,
                                linked_account_id: r.get(4)?,
                                plan_name: r.get(5)?,
                                activated_at_utc: r.get(6)?,
                                expires_at_utc: r.get(7)?,
                                expiry_local_date: r.get(8)?,
                                grace_days: r.get(9)?,
                            })
                        },
                    )
                    .optional()?;
                linked_account_id = esim.as_ref().and_then(|e| e.linked_account_id.clone());
            }
            RecordType::VpnProxy => {
                vpn_proxy = self
                    .conn
                    .query_row(
                        "SELECT provider_name, protocol, endpoint_host, linked_account_id, plan_duration_days, plan_duration_months, started_at_utc, expires_at_utc, expiry_local_date, auto_renew, config_secret
                         FROM vpn_proxy_records WHERE record_id = ?1",
                        [record_id],
                        |r| {
                            let auto_r: i64 = r.get(9)?;
                            let cfg: Option<String> = r.get(10)?;
                            Ok(VpnProxyDetail {
                                provider_name: r.get(0)?,
                                protocol: r.get(1)?,
                                endpoint_host: r.get(2)?,
                                linked_account_id: r.get(3)?,
                                plan_duration_days: r.get(4)?,
                                plan_duration_months: r.get(5)?,
                                started_at_utc: r.get(6)?,
                                expires_at_utc: r.get(7)?,
                                expiry_local_date: r.get(8)?,
                                auto_renew: auto_r != 0,
                                has_config_secret: cfg.as_deref().map(|s| !s.is_empty()).unwrap_or(false),
                                config_secret: if include_secrets { cfg } else { None },
                            })
                        },
                    )
                    .optional()?;
                linked_account_id = vpn_proxy.as_ref().and_then(|v| v.linked_account_id.clone());
            }
            RecordType::Subscription => {
                subscription = self
                    .conn
                    .query_row(
                        "SELECT vendor_name, linked_account_id, plan_duration_months, started_at_utc, expires_at_utc, expiry_local_date, billing_cycle_days, auto_renew
                         FROM subscriptions WHERE record_id = ?1",
                        [record_id],
                        |r| {
                            let auto_r: i64 = r.get(7)?;
                            Ok(SubscriptionDetail {
                                vendor_name: r.get(0)?,
                                linked_account_id: r.get(1)?,
                                plan_duration_months: r.get(2)?,
                                started_at_utc: r.get(3)?,
                                expires_at_utc: r.get(4)?,
                                expiry_local_date: r.get(5)?,
                                billing_cycle_days: r.get(6)?,
                                auto_renew: auto_r != 0,
                            })
                        },
                    )
                    .optional()?;
                linked_account_id = subscription.as_ref().and_then(|s| s.linked_account_id.clone());
            }
            RecordType::Note => {}
        }

        let linked_account = if let Some(ref lid) = linked_account_id {
            self.conn
                .query_row(
                    "SELECT r.id, c.service_name, c.email_or_username, (c.password_secret IS NOT NULL)
                     FROM records r JOIN credentials c ON c.record_id = r.id
                     WHERE r.id = ?1 AND r.is_archived = 0",
                    [lid],
                    |r| {
                        let hp: i64 = r.get(3)?;
                        Ok(LinkedAccountPreview {
                            id: r.get(0)?,
                            service_name: r.get(1)?,
                            email_or_username: r.get(2)?,
                            has_password: hp != 0,
                        })
                    },
                )
                .optional()?
        } else {
            None
        };

        // Reverse linked services for a Credential
        let linked_services = if record_type == RecordType::Credential {
            self.query_linked_services(record_id)?
        } else {
            Vec::new()
        };

        let reminder_policy = self
            .conn
            .query_row(
                "SELECT enabled, lead_days_json, snoozed_until_utc, dismissed_for_expiry_utc, last_notified_tier_days, last_notified_local_date
                 FROM reminder_policies WHERE record_id = ?1",
                [record_id],
                |r| {
                    let en: i64 = r.get(0)?;
                    let ld: Option<String> = r.get(1)?;
                    Ok(ReminderPolicyView {
                        enabled: en != 0,
                        lead_days: ld.and_then(|s| serde_json::from_str(&s).ok()),
                        snoozed_until_utc: r.get(2)?,
                        dismissed_for_expiry_utc: r.get(3)?,
                        last_notified_tier_days: r.get(4)?,
                        last_notified_local_date: r.get(5)?,
                    })
                },
            )
            .optional()?;

        Ok(RecordDetail {
            id: record_id.to_string(),
            record_type,
            title,
            canonical_key,
            notes,
            tags,
            is_archived: is_archived != 0,
            revision,
            source_origin,
            created_at_utc,
            updated_at_utc,
            credential,
            esim,
            vpn_proxy,
            subscription,
            linked_account,
            linked_services,
            reminder_policy,
        })
    }

    pub fn query_linked_services(&self, account_id: &str) -> AkunResult<Vec<LinkedServicePreview>> {
        let mut stmt = self.conn.prepare(
            "SELECT 'esim' AS link_type, r.id, r.title, e.carrier_name AS provider,
                    e.phone_number_e164 AS identifier, e.expires_at_utc, e.expiry_local_date
             FROM esim_records e
             JOIN records r ON r.id = e.record_id
             WHERE e.linked_account_id = ?1 AND r.is_archived = 0
             UNION ALL
             SELECT 'vpn_proxy' AS link_type, r.id, r.title, v.provider_name AS provider,
                    COALESCE(v.protocol, 'VPN') AS identifier, v.expires_at_utc, v.expiry_local_date
             FROM vpn_proxy_records v
             JOIN records r ON r.id = v.record_id
             WHERE v.linked_account_id = ?1 AND r.is_archived = 0
             UNION ALL
             SELECT 'subscription' AS link_type, r.id, r.title, s.vendor_name AS provider,
                    'Subscription' AS identifier, s.expires_at_utc, s.expiry_local_date
             FROM subscriptions s
             JOIN records r ON r.id = s.record_id
             WHERE s.linked_account_id = ?1 AND r.is_archived = 0
             ORDER BY expires_at_utc ASC NULLS LAST",
        )?;
        let rows = stmt.query_map([account_id], |r| {
            let lt: String = r.get(0)?;
            Ok(LinkedServicePreview {
                record_type: RecordType::parse(&lt).unwrap_or(RecordType::Subscription),
                id: r.get(1)?,
                title: r.get(2)?,
                provider: r.get(3)?,
                identifier: r.get(4)?,
                expires_at_utc: r.get(5)?,
                expiry_local_date: r.get(6)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    /// Returns revealed secret bytes wrapped in `Zeroizing<Vec<u8>>` for binary FFI delivery (`SecretBuffer`).
    pub fn reveal_secret(
        &self,
        record_id: &str,
        field_name: &str,
    ) -> AkunResult<Zeroizing<Vec<u8>>> {
        let val: Option<String> = match field_name {
            "password_secret" => self
                .conn
                .query_row(
                    "SELECT password_secret FROM credentials WHERE record_id = ?1",
                    [record_id],
                    |r| r.get(0),
                )
                .optional()?
                .flatten(),
            "totp_secret" => self
                .conn
                .query_row(
                    "SELECT totp_secret FROM credentials WHERE record_id = ?1",
                    [record_id],
                    |r| r.get(0),
                )
                .optional()?
                .flatten(),
            "config_secret" => self
                .conn
                .query_row(
                    "SELECT config_secret FROM vpn_proxy_records WHERE record_id = ?1",
                    [record_id],
                    |r| r.get(0),
                )
                .optional()?
                .flatten(),
            _ => {
                return Err(AkunError::InvalidRpcRequest(format!(
                    "Unsupported secret field '{}'.",
                    field_name
                )));
            }
        };

        let secret = val.ok_or_else(|| {
            AkunError::RecordNotFound("Requested secret field is empty or record was not found.".into())
        })?;
        Ok(Zeroizing::new(secret.into_bytes()))
    }

    pub fn evaluate_expiry_queue(
        &mut self,
        local_date_iso: &str,
        local_offset_minutes: i32,
        now_utc_ms: i64,
        refresh_manifest: bool,
    ) -> AkunResult<Vec<ExpiryQueueItem>> {
        let today = parse_iso_date(local_date_iso)?;

        let mut items = Vec::new();
        {
            let mut stmt = self.conn.prepare(
            "SELECT r.id, r.record_type, r.title,
                    COALESCE(v.provider_name, e.carrier_name, s.vendor_name) AS provider_name,
                    COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) AS expires_at_utc,
                    COALESCE(v.expiry_local_date, e.expiry_local_date, s.expiry_local_date) AS expiry_local_date,
                    c.email_or_username AS linked_email,
                    COALESCE(rp.enabled, 1) AS reminder_enabled,
                    rp.lead_days_json, rp.snoozed_until_utc, rp.dismissed_for_expiry_utc,
                    COALESCE(v.plan_duration_months, s.plan_duration_months) AS dur_months,
                    COALESCE(v.plan_duration_days, s.billing_cycle_days) AS dur_days
             FROM records r
             LEFT JOIN vpn_proxy_records v ON v.record_id = r.id
             LEFT JOIN esim_records e ON e.record_id = r.id
             LEFT JOIN subscriptions s ON s.record_id = r.id
             LEFT JOIN records r_acc
                    ON r_acc.id = COALESCE(v.linked_account_id, e.linked_account_id, s.linked_account_id)
                   AND r_acc.is_archived = 0
             LEFT JOIN credentials c ON c.record_id = r_acc.id
             LEFT JOIN reminder_policies rp ON rp.record_id = r.id
             WHERE r.is_archived = 0
               AND COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) IS NOT NULL
             ORDER BY expires_at_utc ASC",
            )?;

            let rows = stmt.query_map([], |row| {
                let id: String = row.get(0)?;
                let rtype_s: String = row.get(1)?;
                let title: String = row.get(2)?;
                let provider_name: String = row.get(3)?;
                let expires_at_utc: i64 = row.get(4)?;
                let expiry_local_opt: Option<String> = row.get(5)?;
                let linked_email: Option<String> = row.get(6)?;
                let rem_en: i64 = row.get(7)?;
                let lead_json: Option<String> = row.get(8)?;
                let snoozed_until_utc: Option<i64> = row.get(9)?;
                let dismissed_for: Option<i64> = row.get(10)?;
                let dur_months: Option<i64> = row.get(11)?;
                let dur_days: Option<i64> = row.get(12)?;

                let exp_date = expiry_local_opt
                    .as_deref()
                    .and_then(|s| parse_iso_date(s).ok())
                    .unwrap_or_else(|| utc_ms_to_local_date(expires_at_utc, local_offset_minutes));
                let exp_local_str = format_iso_date(exp_date);
                let d_left = days_remaining(exp_date, today);
                let lead_days: Vec<i32> = lead_json
                    .as_deref()
                    .and_then(|s| serde_json::from_str(s).ok())
                    .unwrap_or_else(|| self.global_lead_days.clone());
                let state = classify_expiry_state(d_left, &lead_days);

                Ok(ExpiryQueueItem {
                    record_id: id,
                    record_type: RecordType::parse(&rtype_s).unwrap_or(RecordType::Subscription),
                    title,
                    provider_name,
                    linked_email,
                    expires_at_utc,
                    expiry_local_date: exp_local_str,
                    days_remaining: d_left,
                    state,
                    reminder_enabled: rem_en != 0,
                    snoozed_until_utc,
                    dismissed: dismissed_for == Some(expires_at_utc),
                    plan_duration_months: dur_months,
                    plan_duration_days: dur_days,
                })
            })?;

            for r in rows {
                items.push(r?);
            }
        }
        items.sort_by_key(|i| i.days_remaining);

        if refresh_manifest {
            self.write_reminder_manifest(local_date_iso, local_offset_minutes, now_utc_ms)?;
        }
        Ok(items)
    }

    pub fn ack_expiry_reminder(
        &mut self,
        record_id: &str,
        action: &ExpiryAckAction,
        local_date_iso: &str,
        local_offset_minutes: i32,
        now_utc_ms: i64,
    ) -> AkunResult<ExpiryQueueItem> {
        let today = parse_iso_date(local_date_iso)?;
        let rtype_s: String = self.conn.query_row(
            "SELECT record_type FROM records WHERE id = ?1 AND is_archived = 0",
            [record_id],
            |r| r.get(0),
        )?;
        let rtype = RecordType::parse(&rtype_s).unwrap_or(RecordType::Subscription);

        let (cur_exp_utc, cur_exp_local, def_months, def_days): (
            Option<i64>,
            Option<String>,
            Option<i64>,
            Option<i64>,
        ) = match rtype {
            RecordType::VpnProxy => self.conn.query_row(
                "SELECT expires_at_utc, expiry_local_date, plan_duration_months, plan_duration_days FROM vpn_proxy_records WHERE record_id = ?1",
                [record_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?,
            RecordType::Subscription => self.conn.query_row(
                "SELECT expires_at_utc, expiry_local_date, plan_duration_months, billing_cycle_days FROM subscriptions WHERE record_id = ?1",
                [record_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?,
            RecordType::Esim => self.conn.query_row(
                "SELECT expires_at_utc, expiry_local_date, NULL, NULL FROM esim_records WHERE record_id = ?1",
                [record_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?,
            _ => {
                return Err(AkunError::InvalidRpcRequest(
                    "Record type does not track expiry.".into(),
                ))
            }
        };

        let cur_exp_ms = cur_exp_utc
            .ok_or_else(|| AkunError::InvalidRpcRequest("Record has no expiry date.".into()))?;

        match action {
            ExpiryAckAction::Renew {
                duration_months,
                duration_days,
                new_expiry_local_date,
            } => {
                let new_date = if let Some(iso) = new_expiry_local_date {
                    parse_iso_date(iso)?
                } else {
                    let cur_date = cur_exp_local
                        .as_deref()
                        .and_then(|s| parse_iso_date(s).ok())
                        .unwrap_or_else(|| utc_ms_to_local_date(cur_exp_ms, local_offset_minutes));
                    let anchor = if cur_date > today { cur_date } else { today };
                    if let Some(m) = duration_months.or(def_months) {
                        add_months_clamped(anchor, m.max(1))
                    } else if let Some(d) = duration_days.or(def_days) {
                        add_days(anchor, d.max(1))
                    } else {
                        add_months_clamped(anchor, 1)
                    }
                };
                let new_iso = format_iso_date(new_date);
                let new_utc = local_date_to_utc_ms(new_date, 23, local_offset_minutes);

                match rtype {
                    RecordType::VpnProxy => {
                        self.conn.execute(
                            "UPDATE vpn_proxy_records SET expires_at_utc = ?2, expiry_local_date = ?3 WHERE record_id = ?1",
                            params![record_id, new_utc, new_iso],
                        )?;
                    }
                    RecordType::Subscription => {
                        self.conn.execute(
                            "UPDATE subscriptions SET expires_at_utc = ?2, expiry_local_date = ?3 WHERE record_id = ?1",
                            params![record_id, new_utc, new_iso],
                        )?;
                    }
                    RecordType::Esim => {
                        self.conn.execute(
                            "UPDATE esim_records SET expires_at_utc = ?2, expiry_local_date = ?3 WHERE record_id = ?1",
                            params![record_id, new_utc, new_iso],
                        )?;
                    }
                    _ => {}
                }

                self.conn.execute(
                    "UPDATE records SET revision = revision + 1, updated_at_utc = ?2 WHERE id = ?1",
                    params![record_id, now_utc_ms],
                )?;
                self.conn.execute(
                    "INSERT INTO reminder_policies (record_id, enabled, snoozed_until_utc, dismissed_for_expiry_utc, last_notified_tier_days, last_notified_local_date)
                     VALUES (?1, 1, NULL, NULL, NULL, NULL)
                     ON CONFLICT(record_id) DO UPDATE SET
                       snoozed_until_utc = NULL,
                       dismissed_for_expiry_utc = NULL,
                       last_notified_tier_days = NULL,
                       last_notified_local_date = NULL",
                    [record_id],
                )?;
                self.write_audit(
                    "expiry_renew",
                    Some(record_id),
                    "user",
                    &format!("Renewed expiry to {}", new_iso),
                    now_utc_ms,
                )?;
            }
            ExpiryAckAction::Snooze { duration_hours } => {
                let snooze_ms = now_utc_ms + (*duration_hours).max(1) * 3_600_000;
                self.conn.execute(
                    "INSERT INTO reminder_policies (record_id, enabled, snoozed_until_utc)
                     VALUES (?1, 1, ?2)
                     ON CONFLICT(record_id) DO UPDATE SET snoozed_until_utc = excluded.snoozed_until_utc",
                    params![record_id, snooze_ms],
                )?;
            }
            ExpiryAckAction::Dismiss => {
                self.conn.execute(
                    "INSERT INTO reminder_policies (record_id, enabled, dismissed_for_expiry_utc)
                     VALUES (?1, 1, ?2)
                     ON CONFLICT(record_id) DO UPDATE SET dismissed_for_expiry_utc = excluded.dismissed_for_expiry_utc",
                    params![record_id, cur_exp_ms],
                )?;
            }
        }

        run_bounded_pruning(&self.conn, now_utc_ms)?;
        self.persist_vault_atomic()?;
        let queue = self.evaluate_expiry_queue(local_date_iso, local_offset_minutes, now_utc_ms, true)?;
        queue
            .into_iter()
            .find(|i| i.record_id == record_id)
            .ok_or_else(|| AkunError::RecordNotFound("Updated expiry item not found.".into()))
    }

    pub fn reconcile_manifest(&mut self, manifest_json: &str, now_utc_ms: i64) -> AkunResult<u64> {
        let manifest: ReminderManifest = serde_json::from_str(manifest_json).map_err(|_| {
            AkunError::InvalidRpcRequest("Malformed reminder_manifest.json for reconcile.".into())
        })?;
        self.manifest_generation = self.manifest_generation.max(manifest.generation) + 1;
        self.global_lead_days = if manifest.global_lead_days.is_empty() {
            DEFAULT_LEAD_DAYS.to_vec()
        } else {
            manifest.global_lead_days.clone()
        };
        self.overdue_alert_enabled = manifest.overdue_alert_enabled;
        self.lockscreen_private = manifest.lockscreen_private;

        for item in &manifest.items {
            if item.last_notified_tier_days.is_none() && item.last_notified_local_date.is_none() {
                continue;
            }
            // Only apply if record still has the same expiry timestamp
            let db_exp: Option<i64> = self
                .conn
                .query_row(
                    "SELECT COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc)
                     FROM records r
                     LEFT JOIN vpn_proxy_records v ON v.record_id = r.id
                     LEFT JOIN esim_records e ON e.record_id = r.id
                     LEFT JOIN subscriptions s ON s.record_id = r.id
                     WHERE r.id = ?1 AND r.is_archived = 0",
                    [&item.record_id],
                    |r| r.get(0),
                )
                .optional()?
                .flatten();
            if db_exp == Some(item.expires_at_utc) {
                self.conn.execute(
                    "INSERT INTO reminder_policies (record_id, enabled, last_notified_tier_days, last_notified_local_date)
                     VALUES (?1, 1, ?2, ?3)
                     ON CONFLICT(record_id) DO UPDATE SET
                       last_notified_tier_days = CASE
                           WHEN reminder_policies.last_notified_tier_days IS NULL THEN excluded.last_notified_tier_days
                           WHEN excluded.last_notified_tier_days IS NULL THEN reminder_policies.last_notified_tier_days
                           ELSE MIN(reminder_policies.last_notified_tier_days, excluded.last_notified_tier_days)
                       END,
                       last_notified_local_date = COALESCE(excluded.last_notified_local_date, reminder_policies.last_notified_local_date)",
                    params![
                        item.record_id,
                        item.last_notified_tier_days,
                        item.last_notified_local_date
                    ],
                )?;
            }
        }
        let _ = now_utc_ms;
        Ok(self.manifest_generation)
    }

    pub fn build_reminder_manifest(
        &self,
        local_date_iso: &str,
        local_offset_minutes: i32,
        now_utc_ms: i64,
    ) -> AkunResult<ReminderManifest> {
        let mut stmt = self.conn.prepare(
            "SELECT r.id, r.record_type,
                    COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) AS expires_at_utc,
                    COALESCE(v.expiry_local_date, e.expiry_local_date, s.expiry_local_date) AS expiry_local_date,
                    COALESCE(rp.enabled, 1) AS enabled,
                    rp.lead_days_json, rp.snoozed_until_utc, rp.dismissed_for_expiry_utc,
                    rp.last_notified_tier_days, rp.last_notified_local_date
             FROM records r
             LEFT JOIN vpn_proxy_records v ON v.record_id = r.id
             LEFT JOIN esim_records e ON e.record_id = r.id
             LEFT JOIN subscriptions s ON s.record_id = r.id
             LEFT JOIN reminder_policies rp ON rp.record_id = r.id
             WHERE r.is_archived = 0
               AND COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) IS NOT NULL
             ORDER BY expires_at_utc ASC",
        )?;

        let rows = stmt.query_map([], |row| {
            let record_id: String = row.get(0)?;
            let record_type: String = row.get(1)?;
            let expires_at_utc: i64 = row.get(2)?;
            let exp_local_opt: Option<String> = row.get(3)?;
            let enabled: i64 = row.get(4)?;
            let lead_json: Option<String> = row.get(5)?;
            let snoozed_until_utc: Option<i64> = row.get(6)?;
            let dismissed_for_expiry_utc: Option<i64> = row.get(7)?;
            let last_notified_tier_days: Option<i32> = row.get(8)?;
            let last_notified_local_date: Option<String> = row.get(9)?;

            let exp_local = exp_local_opt.unwrap_or_else(|| {
                format_iso_date(utc_ms_to_local_date(expires_at_utc, local_offset_minutes))
            });
            let lead_days: Option<Vec<i32>> =
                lead_json.and_then(|s| serde_json::from_str(&s).ok());
            let effective_tiers = lead_days
                .as_deref()
                .unwrap_or(&self.global_lead_days);

            let next_trigger_utc = if enabled == 0 {
                None
            } else {
                compute_next_trigger_utc(
                    &exp_local,
                    local_date_iso,
                    effective_tiers,
                    snoozed_until_utc,
                    dismissed_for_expiry_utc,
                    expires_at_utc,
                    last_notified_tier_days,
                    local_offset_minutes,
                    now_utc_ms,
                )
            };

            Ok((
                enabled != 0,
                ReminderManifestItem {
                    record_id,
                    record_type,
                    expires_at_utc,
                    expiry_local_date: exp_local,
                    tier_days: last_notified_tier_days,
                    lead_days,
                    snoozed_until_utc,
                    dismissed_for_expiry_utc,
                    last_notified_tier_days,
                    last_notified_local_date,
                    next_trigger_utc,
                },
            ))
        })?;

        let mut items = Vec::new();
        for r in rows {
            let (enabled, item) = r?;
            if enabled {
                items.push(item);
            }
        }

        Ok(ReminderManifest {
            schema_version: 1,
            generation: self.manifest_generation,
            updated_at_utc: now_utc_ms,
            global_lead_days: self.global_lead_days.clone(),
            overdue_alert_enabled: self.overdue_alert_enabled,
            lockscreen_private: self.lockscreen_private,
            items,
        })
    }

    pub fn write_reminder_manifest(
        &mut self,
        local_date_iso: &str,
        local_offset_minutes: i32,
        now_utc_ms: i64,
    ) -> AkunResult<ReminderManifest> {
        self.manifest_generation = self.manifest_generation.saturating_add(1);
        let manifest =
            self.build_reminder_manifest(local_date_iso, local_offset_minutes, now_utc_ms)?;
        let json = serde_json::to_string_pretty(&manifest)
            .map_err(|_| AkunError::StorageIoError("Failed to serialize manifest.".into()))?;
        atomic_write_file(&reminder_manifest_path(&self.vault_dir), json.as_bytes())?;
        Ok(manifest)
    }

    pub fn drain_conflicts(&self) -> AkunResult<Vec<SyncConflictView>> {
        let mut stmt = self.conn.prepare(
            "SELECT sc.conflict_id, sc.target_record_id, r.title, r.record_type,
                    sc.canonical_key, sc.incoming_payload_json, sc.conflicting_fields_json,
                    sc.client_id, sc.detected_at_utc, sc.status
             FROM sync_conflicts sc
             JOIN records r ON r.id = sc.target_record_id
             WHERE sc.status = 'pending'
             ORDER BY sc.detected_at_utc DESC",
        )?;
        let rows = stmt.query_map([], |r| {
            let rt: String = r.get(3)?;
            let fields_str: String = r.get(6)?;
            let fields: Vec<String> = serde_json::from_str(&fields_str).unwrap_or_default();
            Ok(SyncConflictView {
                conflict_id: r.get(0)?,
                target_record_id: r.get(1)?,
                record_title: r.get(2)?,
                record_type: RecordType::parse(&rt).unwrap_or(RecordType::Note),
                canonical_key: r.get(4)?,
                incoming_payload_json: r.get(5)?,
                conflicting_fields: fields,
                client_id: r.get(7)?,
                detected_at_utc: r.get(8)?,
                status: r.get(9)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn resolve_conflict(
        &mut self,
        req: &ConflictResolutionRequest,
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<String> {
        let (target_id, incoming_json): (String, String) = self.conn.query_row(
            "SELECT target_record_id, incoming_payload_json FROM sync_conflicts WHERE conflict_id = ?1 AND status = 'pending'",
            [&req.conflict_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;

        let new_status = match req.resolution.as_str() {
            "keep_local" => "resolved_local",
            "accept_incoming" => {
                let incoming: serde_json::Value = serde_json::from_str(&incoming_json)
                    .map_err(|_| AkunError::InvalidRpcRequest("Corrupt incoming conflict JSON.".into()))?;
                self.apply_incoming_fields(&target_id, &incoming, None, now_utc_ms, local_offset_minutes)?;
                "resolved_incoming"
            }
            "merge" => {
                let incoming: serde_json::Value = serde_json::from_str(&incoming_json)
                    .map_err(|_| AkunError::InvalidRpcRequest("Corrupt incoming conflict JSON.".into()))?;
                self.apply_incoming_fields(
                    &target_id,
                    &incoming,
                    Some(&req.accept_fields),
                    now_utc_ms,
                    local_offset_minutes,
                )?;
                "merged"
            }
            _ => {
                return Err(AkunError::InvalidRpcRequest(
                    "Invalid conflict resolution; use keep_local, accept_incoming, or merge.".into(),
                ))
            }
        };

        self.conn.execute(
            "UPDATE sync_conflicts SET status = ?2, resolved_at_utc = ?3 WHERE conflict_id = ?1",
            params![req.conflict_id, new_status, now_utc_ms],
        )?;
        self.write_audit(
            "conflict_resolved",
            Some(&target_id),
            "user",
            &format!("Resolved conflict {} as {}", req.conflict_id, new_status),
            now_utc_ms,
        )?;
        run_bounded_pruning(&self.conn, now_utc_ms)?;
        self.persist_vault_atomic()?;
        let today = format_iso_date(utc_ms_to_local_date(now_utc_ms, local_offset_minutes));
        self.write_reminder_manifest(&today, local_offset_minutes, now_utc_ms)?;
        Ok(new_status.to_string())
    }

    fn apply_incoming_fields(
        &mut self,
        target_id: &str,
        incoming: &serde_json::Value,
        only_fields: Option<&[String]>,
        now_utc_ms: i64,
        local_offset_minutes: i32,
    ) -> AkunResult<()> {
        let detail = self.get_record_detail(target_id, true)?;
        let allow = |f: &str| match only_fields {
            None => true,
            Some(list) => list.iter().any(|s| s == f),
        };
        let mut upsert = UpsertRecordRequest {
            record_id: Some(target_id.to_string()),
            record_type: detail.record_type,
            title: Some(detail.title.clone()),
            notes: Some(detail.notes.clone()),
            tags: Some(detail.tags.clone()),
            match_by_title: false,
            service_name: detail.credential.as_ref().map(|c| c.service_name.clone()),
            service_domain: detail.credential.as_ref().map(|c| c.service_domain.clone()),
            email_or_username: detail.credential.as_ref().map(|c| c.email_or_username.clone()),
            password_secret: detail.credential.as_ref().and_then(|c| c.password_secret.clone()),
            totp_secret: detail.credential.as_ref().and_then(|c| c.totp_secret.clone()),
            recovery_notes: detail.credential.as_ref().map(|c| c.recovery_notes.clone()),
            phone_number_e164: detail.esim.as_ref().map(|e| e.phone_number_e164.clone()),
            carrier_name: detail.esim.as_ref().map(|e| e.carrier_name.clone()),
            iccid: detail.esim.as_ref().and_then(|e| e.iccid.clone()),
            eid: detail.esim.as_ref().and_then(|e| e.eid.clone()),
            plan_name: detail.esim.as_ref().map(|e| e.plan_name.clone()),
            activated_at_utc: detail.esim.as_ref().and_then(|e| e.activated_at_utc),
            grace_days: detail.esim.as_ref().map(|e| e.grace_days),
            provider_name: detail
                .vpn_proxy
                .as_ref()
                .map(|v| v.provider_name.clone())
                .or_else(|| detail.subscription.as_ref().map(|s| s.vendor_name.clone())),
            protocol: detail.vpn_proxy.as_ref().and_then(|v| v.protocol.clone()),
            endpoint_host: detail.vpn_proxy.as_ref().and_then(|v| v.endpoint_host.clone()),
            plan_duration_days: detail.vpn_proxy.as_ref().and_then(|v| v.plan_duration_days),
            plan_duration_months: detail
                .vpn_proxy
                .as_ref()
                .and_then(|v| v.plan_duration_months)
                .or_else(|| detail.subscription.as_ref().and_then(|s| s.plan_duration_months)),
            billing_cycle_days: detail.subscription.as_ref().and_then(|s| s.billing_cycle_days),
            started_at_utc: detail
                .vpn_proxy
                .as_ref()
                .map(|v| v.started_at_utc)
                .or_else(|| detail.subscription.as_ref().map(|s| s.started_at_utc)),
            expires_at_utc: detail
                .vpn_proxy
                .as_ref()
                .map(|v| v.expires_at_utc)
                .or_else(|| detail.subscription.as_ref().map(|s| s.expires_at_utc))
                .or_else(|| detail.esim.as_ref().and_then(|e| e.expires_at_utc)),
            expiry_local_date: detail
                .vpn_proxy
                .as_ref()
                .map(|v| v.expiry_local_date.clone())
                .or_else(|| detail.subscription.as_ref().map(|s| s.expiry_local_date.clone()))
                .or_else(|| detail.esim.as_ref().and_then(|e| e.expiry_local_date.clone())),
            auto_renew: detail
                .vpn_proxy
                .as_ref()
                .map(|v| v.auto_renew)
                .or_else(|| detail.subscription.as_ref().map(|s| s.auto_renew)),
            config_secret: detail.vpn_proxy.as_ref().and_then(|v| v.config_secret.clone()),
            linked_account_id: detail
                .esim
                .as_ref()
                .and_then(|e| e.linked_account_id.clone())
                .or_else(|| detail.vpn_proxy.as_ref().and_then(|v| v.linked_account_id.clone()))
                .or_else(|| detail.subscription.as_ref().and_then(|s| s.linked_account_id.clone())),
            linked_email: None,
            reminder_enabled: detail.reminder_policy.as_ref().map(|r| r.enabled),
            lead_days: detail.reminder_policy.as_ref().and_then(|r| r.lead_days.clone()),
        };

        if allow("title") {
            if let Some(s) = incoming.get("title").and_then(|v| v.as_str()) {
                upsert.title = Some(s.to_string());
            }
        }
        if allow("notes") || allow("body") {
            if let Some(s) = incoming
                .get("notes")
                .or_else(|| incoming.get("body"))
                .and_then(|v| v.as_str())
            {
                upsert.notes = Some(s.to_string());
            }
        }
        if allow("password_secret") {
            if let Some(s) = incoming.get("password_secret").and_then(|v| v.as_str()) {
                upsert.password_secret = Some(s.to_string());
            }
        }
        if allow("totp_secret") {
            if let Some(s) = incoming.get("totp_secret").and_then(|v| v.as_str()) {
                upsert.totp_secret = Some(s.to_string());
            }
        }
        if allow("recovery_notes") {
            if let Some(s) = incoming.get("recovery_notes").and_then(|v| v.as_str()) {
                upsert.recovery_notes = Some(s.to_string());
            }
        }
        if allow("service_name") {
            if let Some(s) = incoming.get("service_name").and_then(|v| v.as_str()) {
                upsert.service_name = Some(s.to_string());
            }
        }
        if allow("plan_name") {
            if let Some(s) = incoming.get("plan_name").and_then(|v| v.as_str()) {
                upsert.plan_name = Some(s.to_string());
            }
        }
        if allow("iccid") {
            if let Some(s) = incoming.get("iccid").and_then(|v| v.as_str()) {
                upsert.iccid = Some(s.to_string());
            }
        }
        if allow("protocol") {
            if let Some(s) = incoming.get("protocol").and_then(|v| v.as_str()) {
                upsert.protocol = Some(s.to_string());
            }
        }
        if allow("endpoint_host") {
            if let Some(s) = incoming.get("endpoint_host").and_then(|v| v.as_str()) {
                upsert.endpoint_host = Some(s.to_string());
            }
        }
        if allow("config_secret") {
            if let Some(s) = incoming.get("config_secret").and_then(|v| v.as_str()) {
                upsert.config_secret = Some(s.to_string());
            }
        }
        if allow("expires_at_utc") {
            if let Some(v) = incoming.get("expires_at_utc").and_then(|v| v.as_i64()) {
                upsert.expires_at_utc = Some(v);
                upsert.expiry_local_date = Some(format_iso_date(utc_ms_to_local_date(
                    v,
                    local_offset_minutes,
                )));
            }
        }

        let _ = self.upsert_record_inner(
            &upsert,
            SourceOrigin::Manual,
            now_utc_ms,
            local_offset_minutes,
            false,
        )?;
        Ok(())
    }
}

fn read_existing_manifest_generation(vault_dir: &Path) -> Option<u64> {
    let mp = reminder_manifest_path(vault_dir);
    let raw = fs::read_to_string(mp).ok()?;
    let m: ReminderManifest = serde_json::from_str(&raw).ok()?;
    Some(m.generation)
}

pub fn resolve_optional_expiry(
    started_at_utc: i64,
    expires_at_utc: Option<i64>,
    expiry_local_date: Option<&str>,
    duration_months: Option<i64>,
    duration_days: Option<i64>,
    local_offset_minutes: i32,
) -> AkunResult<(Option<i64>, Option<String>)> {
    if expires_at_utc.is_none()
        && expiry_local_date.is_none()
        && duration_months.is_none()
        && duration_days.is_none()
    {
        return Ok((None, None));
    }
    let (u, d) = resolve_required_expiry(
        started_at_utc,
        expires_at_utc,
        expiry_local_date,
        duration_months,
        duration_days,
        local_offset_minutes,
    )?;
    Ok((Some(u), Some(d)))
}

pub fn resolve_required_expiry(
    started_at_utc: i64,
    expires_at_utc: Option<i64>,
    expiry_local_date: Option<&str>,
    duration_months: Option<i64>,
    duration_days: Option<i64>,
    local_offset_minutes: i32,
) -> AkunResult<(i64, String)> {
    if let Some(iso) = expiry_local_date.filter(|s| !s.trim().is_empty()) {
        let d = parse_iso_date(iso)?;
        let utc = expires_at_utc
            .unwrap_or_else(|| local_date_to_utc_ms(d, 23, local_offset_minutes));
        return Ok((utc, format_iso_date(d)));
    }
    if let Some(exp_utc) = expires_at_utc {
        let d = utc_ms_to_local_date(exp_utc, local_offset_minutes);
        return Ok((exp_utc, format_iso_date(d)));
    }
    let start_date = utc_ms_to_local_date(started_at_utc, local_offset_minutes);
    let end_date = if let Some(m) = duration_months {
        if m <= 0 {
            return Err(AkunError::InvalidRpcRequest(
                "duration_months must be positive.".into(),
            ));
        }
        add_months_clamped(start_date, m)
    } else if let Some(d) = duration_days {
        if d <= 0 {
            return Err(AkunError::InvalidRpcRequest(
                "duration_days must be positive.".into(),
            ));
        }
        add_days(start_date, d)
    } else {
        return Err(AkunError::InvalidRpcRequest(
            "Provide expires_at_utc, expiry_local_date, duration_months, or duration_days.".into(),
        ));
    };
    let utc = local_date_to_utc_ms(end_date, 23, local_offset_minutes);
    Ok((utc, format_iso_date(end_date)))
}
