# 03 — Encrypted Local Storage, Data Model & Expiry Reminders (R2 & R3)

**Scope:** Requirements **R2** (Encrypted Local Storage & Relational Data Model) and **R3** (Subscription Expiry Reminders)  
**Cross-File Alignment:** Implements contracts defined in `SPEC.md` § 1.1, § 2.3, and § 2.4; interfaces directly with `01_ARCHITECTURE_AND_FOOTPRINT.md` (JNI ABI & `rusqlite` flags) and `04_PC_AI_SYNC_BRIDGE.md` (bridge RPC & `sealed_inbox.akun` ingestion).  
**Phase Constraint:** Planning-only specification. Zero application source files exist in the workspace.

---

## 1. R2 Storage Architecture & App-Private File Layout

### 1.1 In-Memory SQLite + Atomic Encrypted Snapshot Model

AKUN keeps **zero plaintext SQLite database files on flash storage** (no `.db`, `-wal`, or `-shm` files on disk). All active vault operations execute inside an encrypted-session `:memory:` SQLite instance inside `akun-core` and persist atomically to a single encrypted file (`vault.akun`).

1. **Build & Runtime Contract (`01` <-> `03`):**
   - `rusqlite` is compiled with `default-features = false`, `features = ["bundled", "serialize"]`.
   - Size-tuning `SQLITE_OMIT_*` flags passed to `libsqlite3-sys` **MUST NOT** include `SQLITE_OMIT_DESERIALIZE`, `SQLITE_OMIT_FOREIGN_KEY`, `SQLITE_OMIT_ALTERTABLE`, or `SQLITE_OMIT_TRIGGER`.
   - Every `:memory:` connection open (new vault) or `sqlite3_deserialize` call **MUST** immediately execute:
     ```sql
     PRAGMA foreign_keys = ON;
     ```
   - `sqlite3_deserialize` **MUST** pass `SQLITE_DESERIALIZE_FREEONCLOSE | SQLITE_DESERIALIZE_RESIZEABLE` (never `SQLITE_DESERIALIZE_READONLY`), allocating the backing buffer via `sqlite3_malloc64` so SQLite owns and frees it cleanly on `sqlite3_close`.
2. **4 KiB Boundary Padding & Inner Framing:**
   - Before encryption, `sqlite3_serialize` output bytes (`db_bytes`, length `db_len`) are wrapped in a 4 KiB-padded plaintext frame:
     ```
     [db_len: u32 LE] || db_bytes[0..db_len] || zero_pad[0..pad_len]
     ```
     where `pad_len = (4096 - ((4 + db_len) % 4096)) % 4096`.
   - This serves two purposes: (a) masks exact record-count byte deltas up to 4 KiB buckets, and (b) preserves the exact `db_len` for `sqlite3_deserialize` without trailing padding corrupting SQLite page parsing.
3. **Atomic Write Sequence (`vault.akun`):**
   - Generate a fresh 24-byte `payload_nonce` via `OsRng`.
   - Assemble the 184-byte binary header (`header[0..184]`).
   - Encrypt the 4 KiB-aligned frame with `XChaCha20-Poly1305` using `DEK`, `payload_nonce`, and `AAD = header[0..184]`.
   - Write `header[0..184] || payload_ct` to `vault.akun.tmp`.
   - Call `File::sync_all()` (`fsync`) on `vault.akun.tmp`.
   - Atomically replace `vault.akun` via `fs::rename("vault.akun.tmp", "vault.akun")`, then `fsync` the parent directory descriptor where supported by the OS.
   - On startup or unlock, any leftover `vault.akun.tmp` from an interrupted write is deleted only after verifying `vault.akun` integrity.

### 1.2 App-Private On-Disk File Inventory

All files reside under `context.filesDir/akun/` (`0700` app-private directory, excluded from cloud backup and device transfer):

| File Name | Confidentiality & Key | Readable While Locked? | Purpose |
| :--- | :--- | :--- | :--- |
| `vault.akun` | `Argon2id` KEK wraps `DEK`; `DEK` encrypts SQLite payload via `XChaCha20-Poly1305` | Header (`0..184`) only (`salt`, Argon2 params, `sealed_pub`) | Primary encrypted relational vault |
| `bio_key_wrap.bin` | Android Keystore AES-256-GCM (`akun_bio_key`, user-auth gated) | Read-only into `BiometricPrompt.CryptoObject` | Wraps 256-bit `DEK` for biometric unlock |
| `bridge_peers.bin` | Android Keystore AES-256-GCM (`akun_bridge_peers_key`, non-auth-gated) | Yes (required for bridge HMAC verification) | Stores paired PC `client_id`, `hmac_secret`, label, revocation flag |
| `sealed_inbox.akun` | Ephemeral `X25519` + `HKDF-SHA256` + `XChaCha20-Poly1305` to `sealed_pub` | Append-only write; decrypted only on unlock | Bounded offline staging queue for PC/AI writes while locked |
| `reminder_manifest.json` | Plaintext JSON containing **zero secrets** (IDs + UTC timestamps + tier markers only) | Yes (`WorkManager` / `AlarmManager` / Boot receivers) | Locked-mode expiry scheduling and duplicate-alert prevention |

### 1.3 `vault.akun` Binary Header Layout (184 Bytes, AAD-Bound)

`vault.akun` uses a **single unauthenticated binary header** (no separate JSON header file) bound in full as Additional Authenticated Data (`AAD`) to the payload AEAD cipher.

| Offset | Size (Bytes) | Field Name | Type / Value | Description |
| :--- | :--- | :--- | :--- | :--- |
| `0` | `8` | `magic` | `[u8; 8]` = `b"AKUNv1\0\0"` | Format identifier |
| `8` | `2` | `version` | `u16` LE = `1` | Binary container format version |
| `10` | `2` | `flags` | `u16` LE | Bit `0`: biometric wrap expected (`1`/`0`; set to `1` on biometric enrollment and cleared to `0` on disable or invalidation); Bits `1..15`: reserved `0` |
| `12` | `32` | `salt` | `[u8; 32]` | Random `Argon2id` salt (`OsRng`) |
| `44` | `4` | `argon2_m_kib` | `u32` LE = `65536` | Memory cost in KiB (64 MiB) |
| `48` | `4` | `argon2_t` | `u32` LE = `3` | Time/iteration count |
| `52` | `4` | `argon2_p` | `u32` LE = `2` | Parallelism lanes |
| `56` | `24` | `wrapped_dek_nonce` | `[u8; 24]` | `XChaCha20-Poly1305` nonce for `DEK` wrap |
| `80` | `48` | `wrapped_dek_passphrase_ct` | `[u8; 48]` | Encrypted 32B `DEK` + 16B Poly1305 tag (`AAD = header[0..56]` with `flags` set to zero) |
| `128` | `32` | `sealed_pub` | `[u8; 32]` | Device `X25519` public key for `sealed_inbox.akun` |
| `160` | `24` | `payload_nonce` | `[u8; 24]` | `XChaCha20-Poly1305` nonce for padded SQLite payload |
| `184` | `N` (`N >= 4112`) | `payload_ct` | `[u8; N]` | Encrypted 4 KiB-aligned SQLite frame + 16B Poly1305 tag (`AAD = header[0..184]`) |

**Header Validation Rules on Load:**
- Reject any file shorter than `184 + 4096 + 16` bytes or mismatched `magic`/`version`.
- Enforce parameter floor (`argon2_m_kib >= 65536`, `argon2_t >= 3`, `argon2_p >= 1`) and ceiling (`argon2_m_kib <= 262144`) to block downgrade or DoS header tampering.
- Pass `header[0..56]`, with the two `flags` bytes set to zero, as AAD when unwrapping `wrapped_dek_passphrase_ct` (the flags change without the passphrase, so binding them would make the passphrase stop working once biometrics are enabled; the payload AAD still authenticates them) and `header[0..184]` as AAD when decrypting `payload_ct`.
- **Header Mutation Rule:** Whenever any byte in `header[0..184]` changes (including `nativeChangePassphrase` updating `salt`/`wrapped_dek_*` or biometric enrollment/invalidation toggling `flags` bit 0), `akun-core` **MUST** generate a fresh 24-byte `payload_nonce`, re-encrypt the full SQLite payload under `DEK` with the updated `header[0..184]` as AAD, and persist atomically via `vault.akun.tmp` + `sync_all()` + `rename`.

---

## 2. Relational Entity-Relationship Model & Full SQLite DDL

### 2.1 Entity-Relationship Diagram

```
+-----------------------+
|      vault_meta       |  (singleton configuration row)
+-----------------------+

+-----------------------------------------------------------------------+
|                                records                                |
| PK: id (UUIDv7 TEXT)                                                  |
| record_type: 'note' | 'credential' | 'esim' | 'vpn_proxy' | 'subscription'
| canonical_key (NULLABLE), content_hash (BLAKE3), revision (INT)       |
+---+---------------+---------------+---------------+---------------+---+
    | 1:1 (CASCADE) | 1:1 (CASCADE) | 1:1 (CASCADE) | 1:1 (CASCADE) | 1:0..1 (CASCADE)
    v               v               v               v               v
+-----------+  +------------+  +-------------+  +-------------+  +-------------------+
|credentials|  |esim_records|  |vpn_proxy_   |  |subscriptions|  | reminder_policies |
|PK/FK:     |  |PK/FK:      |  |records      |  |PK/FK:       |  | PK/FK: record_id  |
|record_id  |  |record_id   |  |PK/FK:       |  |record_id    |  | lead_days_json    |
|password_  |  |linked_     |  |record_id    |  |linked_      |  | snoozed_until_utc |
|secret NULL|  |account_id -+->|linked_      |-+|account_id --+->| dismissed_for_... |
+-----+-----+  +------------+  |account_id   |  +-------------+  +-------------------+
      ^                        +------+------+
      |                               |
      +-------------------------------+  (logical FK: linked_account_id -> records.id ON DELETE SET NULL)

+-----------------------+   +-----------------------+   +-----------------------+
|    sync_conflicts     |   | sync_idempotency_log  |   |       audit_log       |
| PK: conflict_id       |   | PK: idempotency_key   |   | PK: id (UUIDv7)       |
| FK: target_record_id  |   | result_record_id      |   | event_type, actor     |
| -> records.id CASCADE |   | (max 1000 rows / 30d) |   | (max 500 rows / 90d)  |
+-----------------------+   +-----------------------+   +-----------------------+
```

### 2.2 Complete SQLite Schema DDL (`schema_version = 1`)

```sql
PRAGMA foreign_keys = ON;

CREATE TABLE vault_meta (
    singleton_id         INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    schema_version       INTEGER NOT NULL,
    vault_id             TEXT NOT NULL,
    device_x25519_pub    BLOB NOT NULL,
    device_x25519_priv   BLOB NOT NULL, -- encrypted inside vault.akun; zeroized on lock
    created_at_utc       INTEGER NOT NULL,
    last_sync_at_utc     INTEGER NULL
);

CREATE TABLE records (
    id              TEXT PRIMARY KEY, -- UUIDv7
    record_type     TEXT NOT NULL CHECK (
                        record_type IN ('note', 'credential', 'esim', 'vpn_proxy', 'subscription')
                    ),
    title           TEXT NOT NULL,
    canonical_key   TEXT NULL,
    notes           TEXT NOT NULL DEFAULT '',
    tags_json       TEXT NOT NULL DEFAULT '[]',
    is_archived     INTEGER NOT NULL DEFAULT 0 CHECK (is_archived IN (0, 1)),
    revision        INTEGER NOT NULL DEFAULT 1 CHECK (revision >= 1),
    content_hash    TEXT NOT NULL, -- 64-char hex BLAKE3 digest over normalized fields
    source_origin   TEXT NOT NULL CHECK (source_origin IN ('manual', 'pc_bridge', 'ai_mcp')),
    created_at_utc  INTEGER NOT NULL,
    updated_at_utc  INTEGER NOT NULL
);

-- Non-unique lookup index across all active records (allows multi-plan VPNs/subscriptions & notes)
CREATE INDEX idx_records_canonical_key
    ON records(canonical_key)
    WHERE is_archived = 0;

-- Partial unique index strictly for unambiguous 1-to-1 machine-dedup types
CREATE UNIQUE INDEX idx_records_unique_active_key
    ON records(canonical_key)
    WHERE canonical_key IS NOT NULL
      AND is_archived = 0
      AND record_type IN ('credential', 'esim');

CREATE INDEX idx_records_type_active_updated
    ON records(record_type, is_archived, updated_at_utc DESC);

CREATE TABLE credentials (
    record_id          TEXT PRIMARY KEY
                       REFERENCES records(id) ON DELETE CASCADE,
    service_name       TEXT NOT NULL,
    service_domain     TEXT NOT NULL DEFAULT '',
    email_or_username  TEXT NOT NULL,
    password_secret    TEXT NULL, -- NULL permitted when auto-stubbed by link_esim
    totp_secret        TEXT NULL,
    recovery_notes     TEXT NOT NULL DEFAULT ''
);

CREATE INDEX idx_credentials_email_lower
    ON credentials(LOWER(email_or_username));

CREATE TABLE esim_records (
    record_id          TEXT PRIMARY KEY
                       REFERENCES records(id) ON DELETE CASCADE,
    phone_number_e164  TEXT NOT NULL,
    carrier_name       TEXT NOT NULL, -- e.g. 'by.U'
    iccid              TEXT NULL,
    eid                TEXT NULL,
    linked_account_id  TEXT NULL
                       REFERENCES records(id) ON DELETE SET NULL, -- e.g. Gmail credential
    plan_name          TEXT NOT NULL DEFAULT '',
    activated_at_utc   INTEGER NULL,
    expires_at_utc     INTEGER NULL,
    expiry_local_date  TEXT NULL, -- ISO-8601 'YYYY-MM-DD' anchored at entry so TIMEZONE_CHANGED never shifts by 1 day
    grace_days         INTEGER NOT NULL DEFAULT 0 CHECK (grace_days >= 0)
);

CREATE INDEX idx_esim_linked_account
    ON esim_records(linked_account_id);

CREATE INDEX idx_esim_expires
    ON esim_records(expires_at_utc)
    WHERE expires_at_utc IS NOT NULL;

CREATE TABLE vpn_proxy_records (
    record_id             TEXT PRIMARY KEY
                          REFERENCES records(id) ON DELETE CASCADE,
    provider_name         TEXT NOT NULL, -- e.g. 'Ghost VPN'
    protocol              TEXT NULL,     -- 'WireGuard' | 'OpenVPN' | 'SOCKS5' | 'HTTPS' | custom
    endpoint_host         TEXT NULL,
    linked_account_id     TEXT NULL
                          REFERENCES records(id) ON DELETE SET NULL,
    plan_duration_days    INTEGER NULL CHECK (plan_duration_days IS NULL OR plan_duration_days > 0),
    plan_duration_months  INTEGER NULL CHECK (plan_duration_months IS NULL OR plan_duration_months > 0),
    started_at_utc        INTEGER NOT NULL,
    expires_at_utc        INTEGER NOT NULL,
    expiry_local_date     TEXT NOT NULL, -- ISO-8601 'YYYY-MM-DD'
    auto_renew            INTEGER NOT NULL DEFAULT 0 CHECK (auto_renew IN (0, 1)),
    config_secret         TEXT NULL
);

CREATE INDEX idx_vpn_linked_account
    ON vpn_proxy_records(linked_account_id);

CREATE INDEX idx_vpn_expires
    ON vpn_proxy_records(expires_at_utc);

CREATE TABLE subscriptions (
    record_id             TEXT PRIMARY KEY
                          REFERENCES records(id) ON DELETE CASCADE,
    vendor_name           TEXT NOT NULL,
    linked_account_id     TEXT NULL
                          REFERENCES records(id) ON DELETE SET NULL,
    plan_duration_months  INTEGER NULL CHECK (plan_duration_months IS NULL OR plan_duration_months > 0),
    started_at_utc        INTEGER NOT NULL,
    expires_at_utc        INTEGER NOT NULL,
    expiry_local_date     TEXT NOT NULL, -- ISO-8601 'YYYY-MM-DD'
    billing_cycle_days    INTEGER NULL CHECK (billing_cycle_days IS NULL OR billing_cycle_days > 0),
    auto_renew            INTEGER NOT NULL DEFAULT 0 CHECK (auto_renew IN (0, 1))
);

CREATE INDEX idx_subscriptions_linked_account
    ON subscriptions(linked_account_id);

CREATE INDEX idx_subscriptions_expires
    ON subscriptions(expires_at_utc);

CREATE TABLE reminder_policies (
    record_id                 TEXT PRIMARY KEY
                              REFERENCES records(id) ON DELETE CASCADE,
    enabled                   INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
    lead_days_json            TEXT NULL, -- e.g. '[30,7,3,1,0]', NULL inherits global default
    snoozed_until_utc         INTEGER NULL,
    dismissed_for_expiry_utc  INTEGER NULL,
    last_notified_tier_days   INTEGER NULL,
    last_notified_local_date  TEXT NULL  -- ISO-8601 'YYYY-MM-DD'
);

CREATE TABLE sync_conflicts (
    conflict_id              TEXT PRIMARY KEY,
    target_record_id         TEXT NOT NULL
                             REFERENCES records(id) ON DELETE CASCADE,
    canonical_key            TEXT NULL,
    incoming_payload_json    TEXT NOT NULL,
    conflicting_fields_json  TEXT NOT NULL, -- e.g. '["password_secret","notes"]'
    client_id                TEXT NOT NULL,
    idempotency_key          TEXT NOT NULL UNIQUE,
    detected_at_utc          INTEGER NOT NULL,
    status                   TEXT NOT NULL CHECK (
                                 status IN ('pending', 'resolved_local', 'resolved_incoming', 'merged')
                             ),
    resolved_at_utc          INTEGER NULL
);

CREATE INDEX idx_sync_conflicts_status_detected
    ON sync_conflicts(status, detected_at_utc DESC);

CREATE TABLE sync_idempotency_log (
    idempotency_key   TEXT PRIMARY KEY,
    client_id         TEXT NOT NULL,
    applied_at_utc    INTEGER NOT NULL,
    result_record_id  TEXT NULL, -- NULL permitted when recording batch_idempotency_key
    result_status     TEXT NOT NULL -- 'created' | 'unchanged' | 'updated' | 'merged' | 'conflict_queued' | 'batch_committed'
);

CREATE INDEX idx_sync_idempotency_applied
    ON sync_idempotency_log(applied_at_utc DESC);

-- Queued PC writes that could not be applied at unlock (04 section 3.3). Kept until the user
-- saves them as a note or discards them.
CREATE TABLE rejected_sync_ops (
    reject_id        TEXT PRIMARY KEY,
    op               TEXT NOT NULL,
    label            TEXT NOT NULL,
    error_message    TEXT NOT NULL,
    payload_json     TEXT NOT NULL,
    client_id        TEXT NOT NULL,
    received_at_utc  INTEGER NOT NULL
);

CREATE TABLE audit_log (
    id              TEXT PRIMARY KEY, -- UUIDv7
    event_type      TEXT NOT NULL,    -- 'vault_unlock' | 'record_upsert' | 'record_delete' | 'expiry_renew' | 'sync_batch' | 'conflict_resolved' | 'peer_revoked'
    record_id       TEXT NULL,
    actor           TEXT NOT NULL,    -- 'user' | 'bridge:<client_id>' | 'system'
    summary         TEXT NOT NULL,    -- strictly non-secret description
    created_at_utc  INTEGER NOT NULL
);

CREATE INDEX idx_audit_log_created
    ON audit_log(created_at_utc DESC);
```

### 2.3 Bounded Retention & Pruning Policy

To preserve the `<= 48 MiB` RSS budget and fast `sqlite3_serialize` snapshot writes, `akun-core` runs deterministic bounded pruning at the end of every unlock ingestion and every write/commit transaction:

| Table | Row Cap | Age Cap | Execution Rule |
| :--- | :--- | :--- | :--- |
| `audit_log` | **500** newest rows | **90 days** (`now - 7,776,000,000 ms`) | Delete rows older than 90d, then delete any rows beyond the newest 500 |
| `sync_idempotency_log` | **1,000** newest rows | **30 days** (`now - 2,592,000,000 ms`) | Delete rows older than 30d, then delete any rows beyond the newest 1,000 |
| `sync_conflicts` (resolved only) | **200** newest resolved rows | **30 days** (`resolved_at_utc`) | Only rows with `status != 'pending'`; pending conflicts are **never** pruned automatically |

```sql
-- Example executed inside transaction with :now_utc_ms
DELETE FROM audit_log
WHERE created_at_utc < (:now_utc_ms - 7776000000)
   OR id NOT IN (SELECT id FROM audit_log ORDER BY created_at_utc DESC, id DESC LIMIT 500);

DELETE FROM sync_idempotency_log
WHERE applied_at_utc < (:now_utc_ms - 2592000000)
   OR idempotency_key NOT IN (
       SELECT idempotency_key FROM sync_idempotency_log ORDER BY applied_at_utc DESC LIMIT 1000
   );

DELETE FROM sync_conflicts
WHERE status != 'pending'
  AND (
      resolved_at_utc < (:now_utc_ms - 2592000000)
      OR conflict_id NOT IN (
          SELECT conflict_id FROM sync_conflicts
          WHERE status != 'pending'
          ORDER BY resolved_at_utc DESC LIMIT 200
      )
  );
```

### 2.4 Concrete Linked-Record Query Patterns

1. **Reverse Lookup — Find All eSIMs, VPNs, and Subscriptions Linked to a Gmail Credential (`:account_id`):**
   ```sql
   SELECT 'esim' AS link_type, r.id, r.title, e.carrier_name AS provider,
          e.phone_number_e164 AS identifier, e.expires_at_utc
   FROM esim_records e
   JOIN records r ON r.id = e.record_id
   WHERE e.linked_account_id = :account_id AND r.is_archived = 0
   UNION ALL
   SELECT 'vpn_proxy' AS link_type, r.id, r.title, v.provider_name AS provider,
          COALESCE(v.protocol, 'VPN') AS identifier, v.expires_at_utc
   FROM vpn_proxy_records v
   JOIN records r ON r.id = v.record_id
   WHERE v.linked_account_id = :account_id AND r.is_archived = 0
   UNION ALL
   SELECT 'subscription' AS link_type, r.id, r.title, s.vendor_name AS provider,
          'Subscription' AS identifier, s.expires_at_utc
   FROM subscriptions s
   JOIN records r ON r.id = s.record_id
   WHERE s.linked_account_id = :account_id AND r.is_archived = 0
   ORDER BY expires_at_utc ASC NULLS LAST;
   ```

2. **Forward Lookup — Resolve eSIM (`by.U`) and Its Linked Gmail Account (Including Stub Status):**
   ```sql
   SELECT r_esim.id AS esim_id, e.phone_number_e164, e.carrier_name, e.iccid, e.expires_at_utc,
          r_acc.id AS linked_account_id, c.service_name, c.email_or_username,
          (c.password_secret IS NOT NULL) AS has_password_secret
   FROM esim_records e
   JOIN records r_esim ON r_esim.id = e.record_id
   LEFT JOIN records r_acc ON r_acc.id = e.linked_account_id AND r_acc.is_archived = 0
   LEFT JOIN credentials c ON c.record_id = r_acc.id
   WHERE e.phone_number_e164 = :phone_e164 AND r_esim.is_archived = 0;
   ```

3. **Unified Tracked Expiry Feed (Joined With Active Linked Account Email):**
   ```sql
   SELECT r.id, r.record_type, r.title,
          COALESCE(v.provider_name, e.carrier_name, s.vendor_name) AS provider_name,
          COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) AS expires_at_utc,
          COALESCE(v.expiry_local_date, e.expiry_local_date, s.expiry_local_date) AS expiry_local_date,
          c.email_or_username AS linked_email,
          COALESCE(rp.enabled, 1) AS reminder_enabled,
          rp.lead_days_json, rp.snoozed_until_utc, rp.dismissed_for_expiry_utc,
          rp.last_notified_tier_days, rp.last_notified_local_date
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
     AND (r_acc.id IS NULL OR r_acc.is_archived = 0)
     AND COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) IS NOT NULL
   ORDER BY expires_at_utc ASC;
   ```

4. **Masked Ledger Search (Zero Secrets Projected in `nativeQueryRecords`):**
   ```sql
   SELECT r.id, r.record_type, r.title, r.updated_at_utc,
          c.service_name, c.email_or_username, (c.password_secret IS NOT NULL) AS has_password,
          e.phone_number_e164, e.carrier_name,
          v.provider_name, v.protocol,
          COALESCE(v.expires_at_utc, e.expires_at_utc, s.expires_at_utc) AS expires_at_utc
   FROM records r
   LEFT JOIN credentials c ON c.record_id = r.id
   LEFT JOIN esim_records e ON e.record_id = r.id
   LEFT JOIN vpn_proxy_records v ON v.record_id = r.id
   LEFT JOIN subscriptions s ON s.record_id = r.id
   WHERE r.is_archived = 0
     AND (:type_filter IS NULL OR r.record_type = :type_filter)
     AND (
         :q IS NULL OR
         r.title LIKE '%' || :q || '%' ESCAPE '\' OR
         c.email_or_username LIKE '%' || :q || '%' ESCAPE '\' OR
         c.service_name LIKE '%' || :q || '%' ESCAPE '\' OR
         e.phone_number_e164 LIKE '%' || :q || '%' ESCAPE '\' OR
         e.carrier_name LIKE '%' || :q || '%' ESCAPE '\' OR
         v.provider_name LIKE '%' || :q || '%' ESCAPE '\'
     )
   ORDER BY r.updated_at_utc DESC
   LIMIT :limit OFFSET :offset;
   ```

---

## 3. Cryptography, Key Management & Platform Hardening

### 3.1 Key Derivation & 2-Layer DEK/KEK Hierarchy

1. **Master Key Derivation (`Argon2id`):**
   - Parameters: `m = 65536 KiB` (64 MiB), `t = 3` iterations, `p = 2` parallel lanes, `salt = 32` bytes (`OsRng`), output `KEK = 32` bytes (`Zeroizing<[u8; 32]>`).
   - Tuned for `<= 450 ms` execution on mid-range ARM64 devices (Snapdragon 6/7-class) while providing strong offline brute-force resistance.
2. **2-Layer Key Hierarchy:**
   - **Data Encryption Key (`DEK`):** 256-bit random key (`Zeroizing<[u8; 32]>`) generated via `OsRng` at vault creation. Never derived directly from the passphrase.
   - **Passphrase Wrap:** `DEK` is encrypted using `XChaCha20-Poly1305(key = KEK, nonce = wrapped_dek_nonce, aad = header[0..56] with flags = 0)` -> `wrapped_dek_passphrase_ct[48]`.
   - **Sealed-Inbox Asymmetric Keypair:** Random 256-bit `X25519` static secret (`sealed_priv`, stored inside `vault_meta.device_x25519_priv` encrypted inside `vault.akun`) and matching public key (`sealed_pub`, stored in `vault.akun` header `128..160`).
3. **Passphrase Change (`nativeChangePassphrase`):**
   - Verifies `oldPassphraseBytes` against `wrapped_dek_passphrase_ct` to confirm user authority.
   - Generates a fresh 32-byte `salt`, fresh `wrapped_dek_nonce`, and fresh `payload_nonce`, derives `new_KEK` via `Argon2id`, and re-wraps the **existing `DEK`**.
   - Re-encrypts the full padded SQLite payload under `DEK` using the new `payload_nonce` and the updated `header[0..184]` as AAD, then atomically rewrites `vault.akun` via temp + `sync_all()` + `rename`.
   - Because `DEK` is unchanged, existing `bio_key_wrap.bin` stays completely valid and does not break biometric unlock.

### 3.2 `sealed_inbox.akun` X25519 Framing & Crash-Safe Unlock Order

When the vault is **locked**, authenticated PC/AI write requests from `nativeHandleBridgeRpc` cannot modify `vault.akun` (because `DEK` is not in RAM). Instead, under `akun-ffi`'s single global `CORE_STATE: Mutex<CoreState>`, `akun-core` seals each write operation to `sealed_pub` and appends a length-prefixed frame to `sealed_inbox.akun`.

1. **Bounds & DoS Caps:**
   - Max single frame payload: **256 KiB** (`262,144` bytes). Oversized requests fail immediately with `PAYLOAD_TOO_LARGE`.
   - Max queue capacity: **512 frames** OR **4 MiB** (`4,194,304` bytes) total file size, whichever limit is reached first -> reject with `SEALED_INBOX_FULL`.
2. **Binary Frame Format:**
   ```
   [total_frame_len: u32 LE]  -- byte count EXCLUDING this 4-byte length prefix
   [frame_version: u8 = 1]
   [ephemeral_x25519_pub: 32 bytes]
   [nonce: 24 bytes]
   [client_id_len: u16 LE] [client_id: UTF-8 bytes]
   [idempotency_key_len: u16 LE] [idempotency_key: UTF-8 bytes]
   [received_at_utc: i64 LE]
   [ciphertext_with_poly1305_tag: remaining bytes]
   ```
   - Minimum valid `total_frame_len`: `85` bytes (`1 + 32 + 24 + 2 + 2 + 8 + 16` tag) plus non-zero `client_id_len` and `idempotency_key_len`, and `total_frame_len <= 262_144`.
   - Durability on append: every frame append is serialized under `CORE_STATE` and calls `File::sync_all()` immediately after writing to `sealed_inbox.akun` so committed writes survive sudden power loss.
   - Ephemeral ECDH shared secret: `ss = X25519(eph_priv, sealed_pub)`.
   - Symmetric frame key: `K_frame = HKDF-SHA256(ikm = ss, salt = eph_pub || sealed_pub, info = b"AKUNv1-SEALED-INBOX")`.
   - Ciphertext: `XChaCha20-Poly1305(key = K_frame, nonce = nonce, aad = frame_header_bytes[frame_version..before_ciphertext], plaintext = rpc_operation_json)`.
   - `eph_priv`, `ss`, and `K_frame` are `Zeroizing` buffers dropped immediately after sealing.
   - Inside `rpc_operation_json`, `client_id` and `idempotency_key` are duplicated and verified equal to the AAD-bound header fields on unlock.
3. **Crash-Safe Unlock Ingestion & Partial Trailing Frame Recovery (Mandatory Sequence):**
   - Step 1: Decrypt `vault.akun` into `:memory:` SQLite and execute `PRAGMA foreign_keys = ON;`.
   - Step 2: If `sealed_inbox.akun` exists and is non-empty, iterate sequential frames using `vault_meta.device_x25519_priv`. If the **final trailing frame at EOF** is truncated (incomplete `u32` length prefix, truncated frame header, or fewer bytes remaining than `total_frame_len`), halt iteration cleanly without failing unlock: retain all preceding valid frames `0..K` and flag `partial_trailing_frame_discarded = true`. (Mid-file corruption or tag failure on a complete frame still surfaces a hard integrity error.)
   - Step 3: Open a single `:memory:` SQLite transaction; process each valid frame `0..K` through `sync_idempotency_log` + canonical dedup/merge/conflict rules (`04_PC_AI_SYNC_BRIDGE.md` § 4), log `partial_trailing_frame_discarded` in `audit_log` if triggered, run bounded pruning, and commit the `:memory:` transaction.
   - Step 4: Serialize `:memory:` and atomically write `vault.akun.tmp` + `sync_all()` + `rename` -> `vault.akun` **FIRST**.
   - Step 5: **Only after `vault.akun` rename succeeds**, truncate/delete `sealed_inbox.akun`, and return `{ handle, pending_sealed_count, pending_conflicts, warning: "partial_trailing_frame_discarded" | null }`.
   - *Crash Recovery Guarantee:* If power loss occurs between Step 4 and Step 5, `sealed_inbox.akun` still exists on disk, while `vault.akun` already contains `sync_idempotency_log` rows for all ingested frames. On the next unlock, every replayed frame hits `sync_idempotency_log` as a safe no-op, and Step 5 then cleans `sealed_inbox.akun`.

### 3.3 Biometric Key Wrapping (`bio_key_wrap.bin`) & API 26–35 Keystore Flow

1. **External Wrapper Format (`bio_key_wrap.bin`):**
   - `iv[12] || aes_gcm_ct[48]` (60 bytes total: 12-byte Keystore GCM IV + 32-byte `DEK` + 16-byte GCM auth tag).
   - Stored outside `vault.akun` so `BiometricPrompt.CryptoObject(Cipher)` can be initialized on the Lock screen before `vault.akun` is decrypted.
2. **Android Keystore Key Generation (`alias = "akun_bio_key"`):**
   - Algorithm: `AES` / `BLOCK_MODE_GCM` / `ENCRYPTION_PADDING_NONE` / `256` bits.
   - Invalidation: `.setInvalidatedByBiometricEnrollment(true)`.
   - **API 30+ (`Build.VERSION.SDK_INT >= 30`):**
     ```kotlin
     .setUserAuthenticationRequired(true)
     .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
     ```
   - **API 26–29 (`Build.VERSION.SDK_INT in 26..29`):**
     ```kotlin
     .setUserAuthenticationRequired(true)
     .setUserAuthenticationValidityDurationSeconds(-1)
     ```
   - **StrongBox -> TEE Fallback (API 28+):** Attempt key generation with `.setIsStrongBoxBacked(true)` first; catch `StrongBoxUnavailableException`, `ProviderException`, or `KeyStoreException` and retry cleanly without StrongBox (TEE-backed hardware Keystore).
   - **Hardware Availability & Prompt Constraint:** Before rendering the `Use biometrics` button or launching `BiometricPrompt`, verify `BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS`. Always configure `BiometricPrompt.PromptInfo.Builder().setTitle(...).setNegativeButtonText("Use passphrase").setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG).build()` paired with `BiometricPrompt.CryptoObject(cipher)` (never auth-without-crypto).
3. **Enrollment & Unlock Sequence:**
   - *Enroll (while unlocked):* Init `Cipher.ENCRYPT_MODE` with `akun_bio_key` -> show `BiometricPrompt` -> on `onAuthenticationSucceeded`, call `nativeExportDekForBio(handle)` (returns binary envelope `[0x00][32-byte DEK]` wrapped directly in `SecretBuffer`, never a JVM `String`) -> encrypt `DEK` with `cipher.doFinal(dek)` -> zero `dek` in `finally` -> atomically write `iv || ct` to `bio_key_wrap.bin` and set `vault.akun` header `flags` bit 0 (`1`) via atomic re-encryption.
   - *Unlock (while locked):* Read `iv || ct` -> init `Cipher.DECRYPT_MODE` with `GCMParameterSpec(128, iv)` -> show `BiometricPrompt(CryptoObject(cipher))` -> on success, unwrap `dek = cipher.doFinal(ct)` -> pass `dek` to `nativeUnlockWithDek(vaultDir, dek, nowUtcMs, localOffsetMinutes)` -> zero `dek` immediately in `finally`.
4. **Invalidation & Lockout Recovery:**
   - If `KeyPermanentlyInvalidatedException` is thrown (e.g., user enrolled a new fingerprint/face) or `BiometricPrompt` returns `ERROR_LOCKOUT` / `ERROR_LOCKOUT_PERMANENT`:
     - On `KeyPermanentlyInvalidatedException`: delete Keystore alias `akun_bio_key` and delete `bio_key_wrap.bin`, then display a calm inline message on the Lock screen: `"Biometrics changed. Unlock with your master passphrase to re-enable."` (On subsequent passphrase unlock, clear `flags` bit 0 to `0` if not re-enrolled.)
     - On hardware lockout: fall back immediately to Master Passphrase input (never locking the user out of their vault).

### 3.4 Platform Hardening (`minSdk = 26`, `targetSdk = 35`)

1. **Backup & Extraction Exclusion:**
   - `AndroidManifest.xml` sets `android:allowBackup="false"`, `android:fullBackupContent="false"`, and `android:dataExtractionRules="@xml/data_extraction_rules"`.
   - `res/xml/data_extraction_rules.xml`:
     ```xml
     <data-extraction-rules>
         <cloud-backup>
             <exclude domain="file" path="akun/" />
         </cloud-backup>
         <device-transfer>
             <exclude domain="file" path="akun/" />
         </device-transfer>
     </data-extraction-rules>
     ```
2. **`FLAG_SECURE` Window Protection:**
   - Applied by default (`window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)`) on `MainActivity` and all biometric/unlock/detail sheets, blocking screenshots, screen recording, and OS recent-apps thumbnail previews. User-configurable in Settings (default `ON`).
3. **Auto-Lock Policy:**
   - Options: `Immediate` (`0s`), `30s`, `2m` (default), `5m`.
   - Counts only time in the background. `ProcessLifecycleOwner` `ON_STOP` records `SystemClock.elapsedRealtime()` and starts a timer that calls `nativeLock` when the timeout passes (`Immediate` locks at once). The timer pauses in deep sleep, so the same check also runs on `ON_START` before any unlocked UI is shown and before every bridge request.
   - Locking closes the open sheet, hides the undo bar, and removes the tab screens. Revealed secrets are masked again as soon as the app is left (`onStop`), whatever the timeout.
   - Manual `Lock` button in top bar / Settings calls `nativeLock(handle)` immediately, closing `:memory:` SQLite, zeroizing `DEK`, and resetting `Allow Secret Read` (`04_PC_AI_SYNC_BRIDGE.md`).
4. **Dual-Strategy Clipboard Auto-Clear (Android 10–15 Background Restrictions):**
   - **Strategy 1 (OS Masking, API 33+):** Every copied secret attaches `PersistableBundle` with `ClipDescription.EXTRA_IS_SENSITIVE = true`, hiding the secret from Android 13–15 clipboard popups and keyboard suggestion strips.
   - **Strategy 2 (Verified Scoped Clear, `15s` / `30s` default / `60s` / `Off`):**
     - On copy, Kotlin computes `lastCopiedSha256 = SHA-256(secretBytes)` and schedules:
       1. A foreground-scoped coroutine/`Handler` timer (`delayMs`).
       2. A `ProcessLifecycleOwner` `ON_START` / `onWindowFocusChanged(true)` expiry check when the user returns to AKUN.
       3. A best-effort `WorkManager` `OneTimeWorkRequest` (`setInitialDelay`) if the app is backgrounded.
     - **AKUN has focus:** the clipboard can be read, so it is cleared only if it still holds the copied secret (own `ClipDescription` marker, or a matching SHA-256). Anything else the user copied is kept.
     - **AKUN has no focus (Android 10+):** the clipboard cannot be read, and this is the normal case after switching to the app where the secret is pasted. It is cleared without looking. Trade-off: text copied in another app within the timeout is cleared too.
     - The pending clear time (never the secret or its hash) is stored in preferences so the `WorkManager` fallback still works after process death.

---

## 4. R3 Subscription Expiry Reminders Contract

### 4.1 Deterministic Date & Duration Math (`akun-core`)

1. **Storage Representation:**
   - All timestamps (`started_at_utc`, `expires_at_utc`, `snoozed_until_utc`, `dismissed_for_expiry_utc`) are stored as UTC epoch milliseconds (`i64`).
   - Alongside `expires_at_utc`, `esim_records`, `vpn_proxy_records`, and `subscriptions` persist `expiry_local_date` (`TEXT` `"YYYY-MM-DD"`) computed at entry/renewal, ensuring `TIMEZONE_CHANGED` never shifts a user-chosen calendar expiry date by 1 day.
2. **Calendar Month Clamping:**
   - Adding `N` months (`plan_duration_months`) clamps the day-of-month to the target month's maximum day count in the Gregorian calendar:
     - `2026-01-31` + `1 month` -> `2026-02-28` (non-leap year)
     - `2028-01-31` + `1 month` -> `2028-02-29` (leap year)
     - `2026-03-31` + `1 month` -> `2026-04-30`
     - `2028-02-29` + `12 months` -> `2029-02-28`
   - Adding `plan_duration_days` adds exact calendar days (`+ N * 86,400,000 ms` / Gregorian day offset).
3. **`days_remaining` Local Calendar Day Formula:**
   - Kotlin passes the device's current local calendar date (`localDateIso: "YYYY-MM-DD"`) and `localOffsetMinutes` (from `java.time.LocalDate.now()` / `ZoneId.systemDefault()`) into `akun-core` (`nativeEvaluateExpiryQueue`, `nativeAckExpiryReminder`, `nativeSweepReminders`).
   - `akun-core` compares the stored `expiry_local_date` directly (falling back to `expires_at_utc` + `localOffsetMinutes` only if `expiry_local_date` is null on legacy rows) and computes:
     ```
     days_remaining = (expiry_local_date - today_local_date).num_days()
     ```
     - `> 0`: Future days left (`"12 days left"`)
     - `0`: Expires today (`"Expires today"`)
     - `< 0`: Overdue (`"Expired 2 days ago"`)

### 4.2 Expiry State Machine & User Actions

```
[Active]  -- (days_remaining <= max_lead_tier && > 0) --> [Approaching]
    ^                                                          |
    | Renew(duration/date)                                     | (days_remaining == 0)
    |                                                          v
    +<-------------------------------------------------- [ExpiringToday]
    |                                                          |
    |                                                          | (days_remaining < 0)
    |                                                          v
    +<---------------------------------------------------- [Expired]
```

| Action (`nativeAckExpiryReminder`) | State Mutation in `reminder_policies` & Subscription Table | Notification / Alarm Side Effect |
| :--- | :--- | :--- |
| **`Renew(duration \| new_date)`** | Computes new `expires_at_utc` from `max(current_expires_at_utc, today_utc)` (or explicit date), resets `snoozed_until_utc = NULL`, `dismissed_for_expiry_utc = NULL`, `last_notified_tier_days = NULL`, writes `audit_log` (`expiry_renew`) | Cancels existing `PendingIntent`, updates `reminder_manifest.json`, schedules next future tier |
| **`Snooze(24h \| 3d)`** | Sets `snoozed_until_utc = now_utc_ms + duration_ms` | Cancels current alarm, schedules single wake-up at `snoozed_until_utc` |
| **`Dismiss`** | Sets `dismissed_for_expiry_utc = current_expires_at_utc` | Silences notifications for this expiry cycle until renewed; record remains visible in Expiry Queue |

### 4.3 Lead-Time Tiers & External `reminder_manifest.json` (Locked-Mode Dedup)

1. **Configurable Tiers:**
   - Global default lead tiers: `[30, 7, 3, 1, 0]` days before expiry (plus optional `-1` overdue reminder toggle in Settings).
   - Each record can override via `reminder_policies.lead_days_json` (e.g., `[7, 1, 0]`); `NULL` inherits the global default.
   - **Matching Rule:** On `today_local_date`, find the smallest tier `T` in `lead_days` such that `days_remaining <= T` (e.g., if `days_remaining == 5` and tiers are `[30, 7, 3, 1, 0]`, active tier `T = 7`). An alert fires only if:
     - `enabled == 1`, AND
     - `dismissed_for_expiry_utc != expires_at_utc`, AND
     - `snoozed_until_utc == NULL || now_utc_ms >= snoozed_until_utc`, AND
     - `(last_notified_tier_days IS NULL || T < last_notified_tier_days)` OR (for overdue `T == -1`, `last_notified_local_date != today_local_date`).
2. **External Non-Secret `reminder_manifest.json`:**
   Because `vault.akun` cannot be decrypted or modified when locked, background workers read and atomically update `reminder_manifest.json` via `akun-core` (`nativeSweepReminders`):
   ```json
   {
     "schema_version": 1,
     "generation": 4,
     "updated_at_utc": 1797638400000,
     "global_lead_days": [30, 7, 3, 1, 0],
     "overdue_alert_enabled": false,
     "lockscreen_private": true,
     "items": [
       {
         "record_id": "019412ab-...",
         "record_type": "vpn_proxy",
         "expires_at_utc": 1797897600000,
         "expiry_local_date": "2026-12-22",
         "tier_days": 7,
         "lead_days": null,
         "snoozed_until_utc": null,
         "dismissed_for_expiry_utc": null,
         "last_notified_tier_days": 7,
         "last_notified_local_date": "2026-12-15",
         "next_trigger_utc": 1797638400000
       }
     ]
   }
   ```
   - **Zero Secrets Rule:** `reminder_manifest.json` never stores provider names (`Ghost VPN`), carriers (`by.U`), emails (`user@gmail.com`), phone numbers, or notes.
   - **Atomic Concurrency & `generation` Guard:** Both Rust (`akun-core`) and Kotlin (`ExpiryWorker` / `VaultRepository`) **MUST** write `reminder_manifest.json` atomically via `reminder_manifest.json.tmp` + `sync_all()` + `rename`. The `CORE_STATE` lock serializes (this replaces the earlier Kotlin `Mutex`) `ExpiryWorker` manifest updates against `VaultRepository` unlock/upsert/renew writes, and `ExpiryWorker` checks `manifest.generation` immediately before replacing on disk (aborting/re-evaluating if `generation` incremented while an unlocked write occurred).
3. **Sweep (`nativeSweepReminders`) & Unlock Reconciliation (`nativeReconcileManifest`):**
   - `ExpiryWorker` calls `nativeSweepReminders(vaultDir, localDateIso, localOffsetMinutes, nowUtcMs)`, locked or unlocked. `akun-core` reads, evaluates, and rewrites the manifest under its lock. If a session is open, the "already notified" state is copied into it, so its next manifest rewrite cannot make an alert fire twice.
   - An elapsed snooze fires once even if its tier was already notified, then the snooze is cleared. Changing an expiry date resets snooze, dismissal, and notified tiers.
   - A sweep is also queued after every save, archive, renewal, snooze, dismissal, resolved conflict, and PC write.
   - Immediately upon unlock (or before evaluating reminders), Kotlin passes the current on-disk `reminder_manifest.json` to `nativeReconcileManifest(handle, manifestJson)`.
   - `akun-core` merges any newer `last_notified_tier_days` / `last_notified_local_date` (matching `expires_at_utc`) from the manifest back into `reminder_policies`, increments `generation`, commits atomically, and emits an updated `reminder_manifest.json` reflecting any unlocked edits/renewals/deletions.
   - Result: Alerts fired while locked **never re-fire** after unlock, `BOOT_COMPLETED`, or `TIMEZONE_CHANGED`.

### 4.4 Android Scheduling, Permissions & Notification Channels

1. **Contextual `POST_NOTIFICATIONS` Flow (API 33+):**
   - Never requested on cold app launch.
   - Requested with a clear, one-sentence rationale sheet only when the user: (a) enables expiry reminders, (b) saves a tracked eSIM/VPN/subscription with an expiry date, or (c) toggles Bridge Mode ON.
   - If denied, AKUN degrades gracefully: renders a non-blocking inline warning banner in the **Expiry Queue** and **Settings** with an `"Open notification settings"` button (`ACTION_APP_NOTIFICATION_SETTINGS`). All urgency calculations and in-app badges continue working normally.
2. **Dual Scheduling Architecture (`WorkManager` + `AlarmManager`):**
   - **Primary Baseline (Zero Special Permissions):**
     - `WorkManager` `PeriodicWorkRequest` (24-hour interval, `ExistingPeriodicWorkPolicy.UPDATE`) runs a daily expiry sweep against `reminder_manifest.json`.
     - `AlarmManager.setAndAllowWhileIdle` schedules the next concrete `next_trigger_utc` wake-up (no `SCHEDULE_EXACT_ALARM` permission required).
   - **Optional Exact-Alarm Precision Upgrade (API 31–35):**
     - Manifest declares `android.permission.SCHEDULE_EXACT_ALARM`.
     - Before calling `setExactAndAllowWhileIdle`, Kotlin checks `alarmManager.canScheduleExactAlarms()` and wraps the call in `try { ... } catch (_: SecurityException) { alarmManager.setAndAllowWhileIdle(...) }`.
     - Register a broadcast receiver for `AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` to reschedule pending `reminder_manifest.json` alarms if the user grants or revokes exact-alarm access in system settings.
   - **Deterministic `PendingIntent` Cancellation:**
     - Each item's `PendingIntent` uses a deterministic request code derived from `record_id` (`record_id.hashCode()` paired with unique `Uri` `akun://expiry/<record_id>`) and `PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE`.
     - Renew, Snooze, Dismiss, Archive, or Delete while unlocked immediately calls `alarmManager.cancel(pendingIntent)` and updates `reminder_manifest.json`.
3. **System Broadcast Receivers:**
   - `Intent.ACTION_BOOT_COMPLETED`
   - `Intent.ACTION_TIME_CHANGED` (`TIME_SET`)
   - `Intent.ACTION_TIMEZONE_CHANGED`
   - `Intent.ACTION_MY_PACKAGE_REPLACED`
   - All four receivers use `goAsync()` (or enqueue a `WorkManager` `OneTimeWorkRequest`) to read `reminder_manifest.json` under the manifest `Mutex` without unlocking `vault.akun`, call `nativeSweepReminders`, and re-register `AlarmManager` + `WorkManager`.
4. **Notification Channels & Gate-63-Clean Lockscreen Privacy:**
   - **`akun_expiry_urgent`** (`IMPORTANCE_HIGH`): triggers when `days_remaining <= 3` or `Expired`.
   - **`akun_expiry_upcoming`** (`IMPORTANCE_DEFAULT`): triggers for `7`-day and `30`-day tiers.
   - **Lockscreen Privacy Mode (`lockscreen_private = true` by default):**
     - `NotificationCompat.Builder` sets `VISIBILITY_PRIVATE`.
     - Public lockscreen representation (`setPublicVersion`) displays strictly generic copy with zero secrets, zero provider names, zero middle-dot chains, and zero em-dashes:
       - Single item: Title `"AKUN reminder"`, body `"1 tracked subscription requires attention"`
       - Multiple items: Title `"AKUN reminder"`, body `"2 tracked subscriptions require attention"`
     - Private/unlocked representation (shown only when `lockscreen_private == false` or after device unlock inside the app's Expiry Queue):
       - Inside unlocked Expiry Queue UI: provider/carrier on primary line (`"Ghost VPN"`), linked email and tabular countdown on separate clean lines (`"user@gmail.com"`, `"3 days left"`).
     - Tapping the notification opens `MainActivity` with route intent `EXTRA_TARGET_TAB = "expiring"`; if the vault is locked, `MainActivity` holds the pending route in memory and navigates straight to **Expiry Queue** immediately after successful Passphrase or Biometric unlock.
