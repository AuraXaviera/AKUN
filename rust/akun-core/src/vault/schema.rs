use rusqlite::Connection;

use crate::error::AkunResult;

pub const SCHEMA_VERSION: i64 = 1;

pub const SCHEMA_DDL: &str = r#"
PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS vault_meta (
    singleton_id         INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    schema_version       INTEGER NOT NULL,
    vault_id             TEXT NOT NULL,
    device_x25519_pub    BLOB NOT NULL,
    device_x25519_priv   BLOB NOT NULL,
    created_at_utc       INTEGER NOT NULL,
    last_sync_at_utc     INTEGER NULL
);

CREATE TABLE IF NOT EXISTS records (
    id              TEXT PRIMARY KEY,
    record_type     TEXT NOT NULL CHECK (
                        record_type IN ('note', 'credential', 'esim', 'vpn_proxy', 'subscription')
                    ),
    title           TEXT NOT NULL,
    canonical_key   TEXT NULL,
    notes           TEXT NOT NULL DEFAULT '',
    tags_json       TEXT NOT NULL DEFAULT '[]',
    is_archived     INTEGER NOT NULL DEFAULT 0 CHECK (is_archived IN (0, 1)),
    revision        INTEGER NOT NULL DEFAULT 1 CHECK (revision >= 1),
    content_hash    TEXT NOT NULL,
    source_origin   TEXT NOT NULL CHECK (source_origin IN ('manual', 'pc_bridge', 'ai_mcp')),
    created_at_utc  INTEGER NOT NULL,
    updated_at_utc  INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_records_canonical_key
    ON records(canonical_key)
    WHERE is_archived = 0;

CREATE UNIQUE INDEX IF NOT EXISTS idx_records_unique_active_key
    ON records(canonical_key)
    WHERE canonical_key IS NOT NULL
      AND is_archived = 0
      AND record_type IN ('credential', 'esim');

CREATE INDEX IF NOT EXISTS idx_records_type_active_updated
    ON records(record_type, is_archived, updated_at_utc DESC);

CREATE TABLE IF NOT EXISTS credentials (
    record_id          TEXT PRIMARY KEY
                       REFERENCES records(id) ON DELETE CASCADE,
    service_name       TEXT NOT NULL,
    service_domain     TEXT NOT NULL DEFAULT '',
    email_or_username  TEXT NOT NULL,
    password_secret    TEXT NULL,
    totp_secret        TEXT NULL,
    recovery_notes     TEXT NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS idx_credentials_email_lower
    ON credentials(LOWER(email_or_username));

CREATE TABLE IF NOT EXISTS esim_records (
    record_id          TEXT PRIMARY KEY
                       REFERENCES records(id) ON DELETE CASCADE,
    phone_number_e164  TEXT NOT NULL,
    carrier_name       TEXT NOT NULL,
    iccid              TEXT NULL,
    eid                TEXT NULL,
    linked_account_id  TEXT NULL
                       REFERENCES records(id) ON DELETE SET NULL,
    plan_name          TEXT NOT NULL DEFAULT '',
    activated_at_utc   INTEGER NULL,
    expires_at_utc     INTEGER NULL,
    expiry_local_date  TEXT NULL,
    grace_days         INTEGER NOT NULL DEFAULT 0 CHECK (grace_days >= 0)
);

CREATE INDEX IF NOT EXISTS idx_esim_linked_account
    ON esim_records(linked_account_id);

CREATE INDEX IF NOT EXISTS idx_esim_expires
    ON esim_records(expires_at_utc)
    WHERE expires_at_utc IS NOT NULL;

CREATE TABLE IF NOT EXISTS vpn_proxy_records (
    record_id             TEXT PRIMARY KEY
                          REFERENCES records(id) ON DELETE CASCADE,
    provider_name         TEXT NOT NULL,
    protocol              TEXT NULL,
    endpoint_host         TEXT NULL,
    linked_account_id     TEXT NULL
                          REFERENCES records(id) ON DELETE SET NULL,
    plan_duration_days    INTEGER NULL CHECK (plan_duration_days IS NULL OR plan_duration_days > 0),
    plan_duration_months  INTEGER NULL CHECK (plan_duration_months IS NULL OR plan_duration_months > 0),
    started_at_utc        INTEGER NOT NULL,
    expires_at_utc        INTEGER NOT NULL,
    expiry_local_date     TEXT NOT NULL,
    auto_renew            INTEGER NOT NULL DEFAULT 0 CHECK (auto_renew IN (0, 1)),
    config_secret         TEXT NULL
);

CREATE INDEX IF NOT EXISTS idx_vpn_linked_account
    ON vpn_proxy_records(linked_account_id);

CREATE INDEX IF NOT EXISTS idx_vpn_expires
    ON vpn_proxy_records(expires_at_utc);

CREATE TABLE IF NOT EXISTS subscriptions (
    record_id             TEXT PRIMARY KEY
                          REFERENCES records(id) ON DELETE CASCADE,
    vendor_name           TEXT NOT NULL,
    linked_account_id     TEXT NULL
                          REFERENCES records(id) ON DELETE SET NULL,
    plan_duration_months  INTEGER NULL CHECK (plan_duration_months IS NULL OR plan_duration_months > 0),
    started_at_utc        INTEGER NOT NULL,
    expires_at_utc        INTEGER NOT NULL,
    expiry_local_date     TEXT NOT NULL,
    billing_cycle_days    INTEGER NULL CHECK (billing_cycle_days IS NULL OR billing_cycle_days > 0),
    auto_renew            INTEGER NOT NULL DEFAULT 0 CHECK (auto_renew IN (0, 1))
);

CREATE INDEX IF NOT EXISTS idx_subscriptions_linked_account
    ON subscriptions(linked_account_id);

CREATE INDEX IF NOT EXISTS idx_subscriptions_expires
    ON subscriptions(expires_at_utc);

CREATE TABLE IF NOT EXISTS reminder_policies (
    record_id                 TEXT PRIMARY KEY
                              REFERENCES records(id) ON DELETE CASCADE,
    enabled                   INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
    lead_days_json            TEXT NULL,
    snoozed_until_utc         INTEGER NULL,
    dismissed_for_expiry_utc  INTEGER NULL,
    last_notified_tier_days   INTEGER NULL,
    last_notified_local_date  TEXT NULL
);

CREATE TABLE IF NOT EXISTS sync_conflicts (
    conflict_id              TEXT PRIMARY KEY,
    target_record_id         TEXT NOT NULL
                             REFERENCES records(id) ON DELETE CASCADE,
    canonical_key            TEXT NULL,
    incoming_payload_json    TEXT NOT NULL,
    conflicting_fields_json  TEXT NOT NULL,
    client_id                TEXT NOT NULL,
    idempotency_key          TEXT NOT NULL UNIQUE,
    detected_at_utc          INTEGER NOT NULL,
    status                   TEXT NOT NULL CHECK (
                                 status IN ('pending', 'resolved_local', 'resolved_incoming', 'merged')
                             ),
    resolved_at_utc          INTEGER NULL
);

CREATE INDEX IF NOT EXISTS idx_sync_conflicts_status_detected
    ON sync_conflicts(status, detected_at_utc DESC);

CREATE TABLE IF NOT EXISTS sync_idempotency_log (
    idempotency_key   TEXT PRIMARY KEY,
    client_id         TEXT NOT NULL,
    applied_at_utc    INTEGER NOT NULL,
    result_record_id  TEXT NULL,
    result_status     TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sync_idempotency_applied
    ON sync_idempotency_log(applied_at_utc DESC);

-- Queued PC writes that could not be applied. Kept until the user saves or discards them.
CREATE TABLE IF NOT EXISTS rejected_sync_ops (
    reject_id        TEXT PRIMARY KEY,
    op               TEXT NOT NULL,
    label            TEXT NOT NULL,
    error_message    TEXT NOT NULL,
    payload_json     TEXT NOT NULL,
    client_id        TEXT NOT NULL,
    received_at_utc  INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS audit_log (
    id              TEXT PRIMARY KEY,
    event_type      TEXT NOT NULL,
    record_id       TEXT NULL,
    actor           TEXT NOT NULL,
    summary         TEXT NOT NULL,
    created_at_utc  INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_audit_log_created
    ON audit_log(created_at_utc DESC);
"#;

pub fn init_schema(conn: &Connection) -> AkunResult<()> {
    conn.execute_batch(SCHEMA_DDL)?;
    Ok(())
}

pub fn enforce_foreign_keys(conn: &Connection) -> AkunResult<()> {
    conn.execute_batch("PRAGMA foreign_keys = ON;")?;
    Ok(())
}

/// Enforces bounded retention caps from 03_STORAGE_AND_EXPIRY.md § 2.3:
/// - audit_log: max 500 newest rows, 90 days
/// - sync_idempotency_log: max 1,000 newest rows, 30 days
/// - resolved sync_conflicts: max 200 newest rows, 30 days (pending never pruned)
pub fn run_bounded_pruning(conn: &Connection, now_utc_ms: i64) -> AkunResult<()> {
    const NINETY_DAYS_MS: i64 = 7_776_000_000;
    const THIRTY_DAYS_MS: i64 = 2_592_000_000;

    conn.execute(
        "DELETE FROM audit_log
         WHERE created_at_utc < ?1
            OR id NOT IN (SELECT id FROM audit_log ORDER BY created_at_utc DESC, id DESC LIMIT 500)",
        [now_utc_ms - NINETY_DAYS_MS],
    )?;

    conn.execute(
        "DELETE FROM sync_idempotency_log
         WHERE applied_at_utc < ?1
            OR idempotency_key NOT IN (
                SELECT idempotency_key FROM sync_idempotency_log ORDER BY applied_at_utc DESC LIMIT 1000
            )",
        [now_utc_ms - THIRTY_DAYS_MS],
    )?;

    conn.execute(
        "DELETE FROM sync_conflicts
         WHERE status != 'pending'
           AND (
               resolved_at_utc < ?1
               OR conflict_id NOT IN (
                   SELECT conflict_id FROM sync_conflicts
                   WHERE status != 'pending'
                   ORDER BY resolved_at_utc DESC LIMIT 200
               )
           )",
        [now_utc_ms - THIRTY_DAYS_MS],
    )?;

    Ok(())
}
