# 04 — PC–Android Local Bridge & AI Auto-Write Sync (R4)

**Scope:** Requirement **R4** (AI-Friendly Auto-Write & Local PC–Android Auto-Save Bridge)  
**Cross-File Alignment:** Implements contracts defined in `SPEC.md` § 1.1 and § 2.5; coordinates FFI ownership (`nativeHandleBridgeRpc`, `nativeManageBridgePeers`) with `01_ARCHITECTURE_AND_FOOTPRINT.md` and `sealed_inbox.akun` / `records` schema contracts with `03_STORAGE_AND_EXPIRY.md`.  
**Phase Constraint:** Planning-only specification. Zero application source files exist in the workspace.

---

## 1. Local Transport Architecture & v1 Scope Boundary

### 1.1 Zero-Cloud USB/ADB Transport Stack

```
+-----------------------------------+        +-----------------------------------+
|            PC Host                |        |          Android Device           |
|                                   |        |                                   |
|  AI Client (Claude / IDE / Agent) |        |  AkunBridgeService (dataSync FGS) |
|         | stdio (MCP)             |        |    | LocalServerSocket            |
|         v                         |        |    | ("akun_bridge_v1")           |
|  akun-mcp (Cross-Platform Rust)   |        |    v                              |
|    - Signs HMAC-SHA256 headers    |  USB   |  HTTP/1.1 POST /rpc Parser        |
|    - std::net::TcpStream          | =====> |    | (max 1 MiB, 5s timeout)      |
|      127.0.0.1:18492              |  ADB   |    v                              |
|                                   |        |  JNI: nativeHandleBridgeRpc       |
+-----------------------------------+        |    |                              |
                                             |    +-> bridge_peers.bin (Keystore)|
                                             |    +-> Unlocked: :memory: SQLite  |
                                             |    +-> Locked: sealed_inbox.akun  |
                                             +-----------------------------------+
```

1. **Primary v1 Transport (`M0`–`M6`):**
   - **Android Socket:** Abstract Unix Domain Socket `localabstract:akun_bridge_v1`.
   - **PC Port Forwarding:** `adb forward tcp:18492 localabstract:akun_bridge_v1` (or user-configured loopback port via `--port` / `AKUN_BRIDGE_PORT`).
   - **Wire Protocol:** HTTP/1.1 `POST /rpc` carrying UTF-8 JSON-RPC 2.0 payloads + signed authentication headers over loopback TCP -> ADB tunnel.
2. **Cross-Platform PC MCP Server (`akun-mcp`):**
   - Compiled natively from the Rust workspace for **Windows, macOS, and Linux** (`x86_64` / `aarch64`), reusing `akun-core` types and canonical hashing/validation logic with zero platform-specific Unix socket dependencies.
   - Exposes **Model Context Protocol (MCP) over `stdio`** to any local AI coding assistant or desktop agent, and forwards requests over `std::net::TcpStream` (`127.0.0.1:18492`) with automatic HMAC-SHA256 signing and client-side `idempotency_key` generation.
   - When the Android Bridge is OFF (or `adb forward` is not active), `TcpStream::connect` receives `ConnectionRefused` / EOF and `akun-mcp` returns a structured actionable error:
     - Code: `BRIDGE_OFFLINE`
     - Message: `"Enable PC/AI Bridge inside AKUN on your phone and ensure adb forward tcp:18492 localabstract:akun_bridge_v1 is active."`
3. **Explicit v1 Scope Boundary (Out-of-Scope / Post-M6):**
   - **LAN Wi-Fi, mDNS discovery, mTLS, and Noise-PSK** transport are explicitly classified as **Out-of-Scope / Post-M6 Future Extensions**. v1 supports strictly local USB/ADB loopback transport (`127.0.0.1` <-> `localabstract:akun_bridge_v1`) with zero network sockets exposed on Wi-Fi or cellular interfaces.

---

## 2. Android Service, Socket Ownership & Lifecycle

### 2.1 `AkunBridgeService` (Android 14/15 `dataSync` Compliant)

1. **Explicit User Activation & Service Lifecycle:**
   - Bridge Mode is **OFF by default**. It activates only when the user explicitly toggles Bridge Mode ON inside AKUN's **Bridge Status** sheet (either foreground-only while the sheet is open or persistent via `AkunBridgeService`).
   - `AkunBridgeService.onStartCommand` **MUST** return `START_NOT_STICKY` so Android 14/15 never attempts an illegal background FGS restart after process termination.
2. **Foreground Service Manifest, Permissions & Notification Fallback:**
   - `android:foregroundServiceType="dataSync"`
   - Calls `ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)`.
   - Permissions: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, and contextual `POST_NOTIFICATIONS` (API 33+, requested when toggling Bridge Mode ON).
   - Ongoing notification channel: `akun_bridge_status` (`IMPORTANCE_LOW`), showing Gate-63-clean status text (e.g., Title `"PC bridge listening on ADB"`, Body `"Tap to manage paired clients or stop"`) and a single **`Stop Bridge`** action (`PendingIntent` invoking `ACTION_STOP_BRIDGE`).
   - **`POST_NOTIFICATIONS` Denied Fallback:** Because Android 14+ suppresses the ongoing shade notification when `POST_NOTIFICATIONS` is denied, AKUN displays a persistent in-app **`Stop Bridge`** banner at the top of the active Bridge/Vault shell whenever `AkunBridgeService` is running without notification permission.
3. **Idle TTL, Socket Close & Android 15 `onTimeout()` Compliance:**
   - **Default Idle Timeout:** **30 minutes** (`1,800,000 ms`). Every valid authenticated RPC resets the idle countdown; when idle expires, `AkunBridgeService` calls `localServerSocket?.close()` to unblock any pending `accept()` call and invokes `stopSelf()`.
   - **Android 15 `dataSync` Quota Guard (`Service.onTimeout`):** Implements `override fun onTimeout(startId: Int, fgsType: Int)` and `override fun onDestroy()` to immediately call `localServerSocket?.close()`, clear in-memory nonce/rate-limiter/secret-read state, and call `stopSelf()` before Android 15's 6-hour OS `dataSync` quota terminates the process.

### 2.2 Kotlin `LocalServerSocket` & HTTP/1.1 Framing Boundary

In accordance with `SPEC.md` § 1.1 (`01` <-> `04` boundary), **Kotlin owns the socket accept loop and HTTP/1.1 framing**, while **Rust (`akun-core`) owns authentication, authorization, crypto, and storage**:

1. `AkunBridgeService` opens `android.net.LocalServerSocket("akun_bridge_v1")` on a dedicated single-thread/bounded executor (`max 4` concurrent client sockets).
2. Accepted `LocalSocket` streams set `soTimeout = 5000` (5-second read timeout).
3. Minimal HTTP/1.1 parser enforces:
   - Request line must be `POST /rpc HTTP/1.1` (reject other paths with `404 Not Found` and other methods with `405 Method Not Allowed`).
   - `Content-Length` header required (chunked transfer rejected with `411 Length Required` / `400 Bad Request`).
   - Hard max body size: **`1 MiB` (`1,048,576` bytes)** -> reject larger payloads before buffering with `413 Payload Too Large`.
   - Extracts raw body UTF-8 bytes, required auth headers, Keystore-decrypted peer store (`KeystoreBridgeManager`), temporary `Allow Secret Read` state (`BridgeController`), and current clock/timezone context into `bridgeContextJson`:
     ```json
     {
       "client_id": "<X-Akun-Client-Id>",
       "timestamp_utc": 1797638400,
       "nonce": "<X-Akun-Nonce>",
       "signature_hex": "<X-Akun-Signature>",
       "body_sha256_hex": "<sha256_of_raw_body>",
       "decrypted_peers_json": "{\"schema_version\":1,\"nonce_window_floor_utc\":1797638370,\"peers\":[...]}",
       "allow_secret_read_active": false,
       "allow_secret_read_ttl_sec": 0,
       "now_utc_ms": 1797638400123,
       "local_date_iso": "2026-12-19",
       "local_offset_minutes": 420
     }
     ```
4. Calls JNI `nativeHandleBridgeRpc(vaultDir, rpcRequestJson, bridgeContextJson)` (no `handleOrZero` parameter; `akun-ffi` acquires its single global `CORE_STATE: Mutex<CoreState>` owning `Option<ActiveSession>`, `ReplayNonceCache`, `RateLimiter`, and `sealed_inbox.akun` file I/O, eliminating handle-vs-locked TOCTOU and concurrent socket append races) and writes the returned JSON-RPC 2.0 response with HTTP `200 OK` (or `401`/`403`/`429` mapped from error status) and `Connection: close`.

---

## 3. Abstract Socket Threat Model, `bridge_peers.bin` & Authorization Matrix

### 3.1 Protecting `localabstract:akun_bridge_v1` Against Rogue Local Apps

Because Android's `localabstract:` namespace does not enforce Linux filesystem UID ACLs, any local app on the device could connect to `@akun_bridge_v1` while the bridge is active. AKUN mitigates this with mandatory client authentication, encrypted bodies, and anti-abuse controls inside `akun-core`. Kotlin also closes any connection whose `peerCredentials.uid` is not root (`0`) or shell (`2000`), the only UIDs `adbd` uses:

1. **External Keystore-Protected Peer Store (`bridge_peers.bin`):**
   - Encrypted on disk as `iv[12] || aes_gcm_ct[...]` using a non-user-auth-gated Android Keystore AES-256-GCM key (`akun_bridge_peers_key`).
   - **Keystore Ownership Boundary:** Because `akun_bridge_peers_key` is non-exportable from Android Keystore, Kotlin `KeystoreBridgeManager` owns decrypting `bridge_peers.bin` and atomically re-encrypting updates (`bridge_peers.bin.tmp` + `sync_all()` + `rename`).
   - Readable while `vault.akun` is **locked**, enabling `KeystoreBridgeManager` to pass `decrypted_peers_json` into `nativeHandleBridgeRpc` so `akun-core` authenticates PC peers and rejects unauthorized local apps without decrypting `vault.akun`.
   - Decrypted JSON payload schema:
     ```json
     {
       "schema_version": 1,
       "nonce_window_floor_utc": 1797638100,
       "peers": [
         {
           "client_id": "019412b0-7f1a-7000-8a11-3c9e0b12a001",
           "hmac_secret_b64": "<32-byte-secret-base64>",
           "label": "Workstation Laptop",
           "paired_at_utc": 1797552000,
           "last_seen_utc": 1797638400,
           "revoked": false
         }
       ]
     }
     ```
2. **Pairing, Revocation & Nonce-Floor Lifecycle (`nativeManageBridgePeers`):**
   - `nativeManageBridgePeers(currentPeersJson: String, actionJson: String)` executes purely over JSON strings (works locked or unlocked) and supports `Pair`, `Revoke`, `List`, and `AdvanceNonceFloor { now_utc_sec }`, returning `{ updated_peers_json, result }` so `KeystoreBridgeManager` re-encrypts `bridge_peers.bin` atomically.
   - **Pair PC (UI requires Unlocked vault):** User taps `Pair PC` in the Bridge sheet -> `akun-core` generates a UUIDv7 `client_id` + 256-bit `OsRng` `hmac_secret`, displays a 6-digit verification fingerprint + copyable pairing token (`akun-pair://v1?id=<client_id>&secret=<b64>&port=18492`) for `akun-mcp pair` -> `KeystoreBridgeManager` persists `updated_peers_json` into `bridge_peers.bin` and logs `peer_paired` in `audit_log`.
   - **Revoke Peer (UI requires Unlocked vault):** Sets `revoked = true` in `updated_peers_json`, persists `bridge_peers.bin` immediately, and logs `peer_revoked` in `audit_log`. Revoked peers receive `BRIDGE_PEER_REVOKED` (`403`) on any subsequent request.
3. **Mandatory HMAC-SHA256 Signing & Anti-Replay Verification:**
   - Every HTTP request MUST include `X-Akun-Client-Id`, `X-Akun-Timestamp` (UTC epoch seconds), `X-Akun-Nonce` (16-byte lowercase hex), and `X-Akun-Signature`.
   - Canonical signing string (UTF-8 bytes):
     ```
     "<timestamp_utc>\n<nonce_hex>\n<client_id>\n<body_sha256_hex>"
     ```
   - Verified in constant time against `HMAC-SHA256(hmac_secret, canonical_string)`.
   - **Timestamp & Replay Guards:**
     - Reject if `|now_utc_sec - timestamp_utc| > 300` seconds OR `timestamp_utc < nonce_window_floor_utc`.
     - Bounded in-memory `ReplayNonceCache` (inside `CORE_STATE: Mutex<CoreState>`) of **1,024** `(client_id, nonce)` entries with 300s TTL; duplicate nonce returns `BRIDGE_NONCE_REPLAYED`.
     - On `AkunBridgeService` start/restart (locked or unlocked), Kotlin calls `nativeManageBridgePeers(currentPeersJson, AdvanceNonceFloor { now_utc_sec })` and persists `updated_peers_json` to `bridge_peers.bin`; `AdvanceNonceFloor` sets `nonce_window_floor_utc = max(stored_floor, now_utc_sec - 30)` so pre-restart nonces stay blocked while granting a **30-second clock-skew grace** for slight PC clock lag inside the 300s window.
4. **Rate Limiting & Failure Backoff:**
   - Token bucket (inside `CORE_STATE`): max **20 requests/second** across the bridge socket.
   - Failure backoff: **5 consecutive authentication failures** trigger a **60-second lockout/backoff** (`BRIDGE_RATE_LIMITED`, HTTP `429` / JSON-RPC `-32029`).

5. **Encrypted Bodies (envelope v2):**
   - Signatures alone protect the server, not the client: another app can claim the `akun_bridge_v1` name first and receive whatever the PC sends. Every request and authenticated response body is therefore `{"v":2,"n":"<nonce_b64>","ct":"<ciphertext_b64>"}`, sealed with `XChaCha20-Poly1305`.
   - One key per direction is derived from `hmac_secret` with `HKDF-SHA256`. The AAD binds direction, `client_id`, timestamp, and request nonce, so a response cannot be replayed for another request.
   - The phone refuses unencrypted requests. `akun-mcp` refuses unencrypted results (`BRIDGE_PEER_UNVERIFIED`); only errors sent before authentication may be plaintext.
   - The app and `akun-mcp` must be updated together. Existing pairings keep working.
6. **Pairing Secret on the PC:** `akun-mcp` stores `hmac_secret` with DPAPI (current user) on Windows and with file mode `0600` elsewhere. An older plaintext config is upgraded on first use.

### 3.2 Unlocked vs. Locked Authorization Matrix

| Operation / Method | Vault **UNLOCKED** (`CORE_STATE` session active) | Vault **LOCKED** (`CORE_STATE` session is `None`) |
| :--- | :--- | :--- |
| `vault_status` | Allowed: returns lock state, auth status, schema version, `allow_secret_read` TTL, `pending_conflicts` count | Allowed (non-secret status only): `locked: true`, `bridge_authenticated: true`, `sealed_queue_count`, `pending_conflicts: null` |
| `upsert_credential`, `link_esim`, `upsert_subscription`, `upsert_note` | Allowed: direct `:memory:` SQLite dedup/merge/conflict + atomic `vault.akun` write | **Allowed via Sealed Queue (`SEALED_QUEUED`)**: encrypted with `sealed_pub` (`X25519`) and appended to `sealed_inbox.akun` |
| `batch_sync` | Allowed: executes up to 100 items atomically in `:memory:` SQLite | **Allowed via Sealed Queue (`SEALED_QUEUED`)**: seals valid items individually/framed within `256 KiB/frame`, `512 frames / 4 MiB` cap |
| `list_records`, `list_expiring` | Allowed (metadata only): `password_secret`, `totp_secret`, `config_secret` **always masked** | **DENIED (`LOCKED_READ_DENIED`)**: zero existing records, titles, emails, or vault counts readable |
| `get_record(include_secrets = false)` | Allowed (metadata only, secrets masked) | **DENIED (`LOCKED_READ_DENIED`)** |
| `get_record(include_secrets = true)` | **Gated:** Allowed **only** while user's temporary **`Allow Secret Read`** toggle is active (5-minute auto-expiry, resets on lock); else `SECRET_READ_DISABLED` | **DENIED (`LOCKED_READ_DENIED`)** |

### 3.3 Writes That Cannot Be Applied

- While locked, a write is first run against an empty in-memory vault. Invalid data is refused immediately and never queued.
- At unlock each queued write runs in its own savepoint. One that still fails is rolled back and stored in `rejected_sync_ops`; the Bridge screen offers `Save as note` and `Discard`. Frames that fail authentication are skipped and logged.
- The queue can never prevent unlocking. If storage fails during ingestion, the vault opens as saved on disk and the queue is kept for the next unlock (`warning: "sealed_inbox_deferred"`).
- In a locked `batch_sync`, errors are reported per item, because earlier items are already queued.

---

## 4. Auto-Save Workflow, Deterministic Dedup & Conflict Engine

### 4.1 End-to-End Auto-Save & Unlock Ingestion Flow

1. **While Vault Is Unlocked:**
   - User connects phone via USB (`adb forward tcp:18492 localabstract:akun_bridge_v1`) and enables Bridge Mode.
   - AI agent (or PC sync script) invokes `akun-mcp` tools (`upsert_credential`, `link_esim`, `upsert_subscription`, `batch_sync`) with deterministic or caller-supplied `idempotency_key`.
   - `akun-core` verifies HMAC/nonce -> checks `sync_idempotency_log` -> evaluates `canonical_key` & `BLAKE3` `content_hash` -> executes `NOOP`, `Safe Non-Destructive Merge`, `Optimistic Update`, or `Conflict Queue` -> runs bounded pruning -> writes `vault.akun` atomically + updates `reminder_manifest.json` -> returns per-item result.
2. **While Vault Is Locked (`sealed_inbox.akun`):**
   - `akun-core` verifies HMAC/nonce against `bridge_peers.bin` -> checks queue limits (`<= 256 KiB/frame`, `<= 512 frames` and `<= 4 MiB` total; else `SEALED_INBOX_FULL`) -> encrypts payload using `sealed_pub` (`X25519` + `HKDF-SHA256` + `XChaCha20-Poly1305`) binding `client_id` and `idempotency_key` -> appends to `sealed_inbox.akun` -> returns `status: "sealed_queued"`.
   - On next user unlock, `akun-core` ingests `sealed_inbox.akun` into `:memory:` SQLite, commits `vault.akun` atomically **first**, and truncates `sealed_inbox.akun` **after** (`03_STORAGE_AND_EXPIRY.md` § 3.2).

### 4.2 Deterministic `canonical_key` & `BLAKE3` `content_hash` Rules

1. **Normalization Rules (Cross-Platform Pure Rust):**
   - Trim leading/trailing whitespace; collapse internal whitespace runs to single ASCII space.
   - `email_or_username`: ASCII/Unicode lowercase (`trim().to_lowercase()`).
   - `domain_or_service` (for `cred|` keys):
     1. Strip `https://`/`http://`, path, query, and port; lowercase; strip leading `www.` and `accounts.` (e.g., `"https://accounts.google.com/signin"` -> `"google.com"`).
     2. If `service_domain` is empty, use the normalized `service_name`. The email host is **not** used: one mailbox signs in to many services, and they would all collapse into one record. Exception: when the service is the mail provider itself (rule 3), the key is the mailbox account.
     3. **Google/Gmail Alias Normalization:** When `email_or_username` ends with `@gmail.com` and the normalized domain/service is one of `google`, `google.com`, `accounts.google.com`, or `gmail.com`, canonicalize `<norm_domain_or_service>` to `"gmail.com"` so `link_esim` stubs and `upsert_credential("gmail.com", ...)` always converge to `cred|gmail.com|<email>`.
   - `phone_number_e164`: strip spaces/hyphens/parentheses; require leading `+` and digits (`+62851...`).
2. **Canonical Identity Keys (`canonical_key`):**

| `record_type` | Active Unique Index Enforced? | `canonical_key` Construction Rule | Disambiguation Behavior |
| :--- | :--- | :--- | :--- |
| `credential` | **Yes** (`WHERE canonical_key IS NOT NULL AND is_archived = 0`) | `cred\|<norm_domain_or_service>\|<norm_email_or_username>` | 1 active record per normalized domain/service + account (e.g., `cred\|gmail.com\|user@gmail.com`) |
| `esim` | **Yes** (`WHERE canonical_key IS NOT NULL AND is_archived = 0`) | `esim\|<e164_phone_number>` | 1 active record per phone number |
| `vpn_proxy` | **No** (lookup index only) | `vpn\|<norm_provider>\|<norm_linked_email_or_title>` | Supports multiple plans under same vendor/account; matched by explicit `record_id` or `(canonical_key, started_at_utc)` |
| `subscription` | **No** (lookup index only) | `sub\|<norm_vendor>\|<norm_linked_email_or_title>` | Supports multiple plans; matched by `record_id` or `(canonical_key, started_at_utc)` |
| `note` | **No** (lookup index only) | `NULL` by default; `note\|<norm_title>` only if `match_by_title: true` | Free-form notes never collide unexpectedly |

3. **`BLAKE3` `content_hash` Calculation:**
   - Computed as 64-char hex `BLAKE3` digest over a canonical domain-tagged serialization of normalized fields (excluding volatile metadata like `updated_at_utc` or `revision`):
     - `credential` (`cred_v1`): `"AKUN:CRED:v1\0" || service_name || service_domain || email_or_username || password_secret || totp_secret || recovery_notes || notes`
     - `esim` (`esim_v1`): `"AKUN:ESIM:v1\0" || phone_number_e164 || carrier_name || iccid || eid || linked_account_id || plan_name || activated_at_utc || expires_at_utc || expiry_local_date || notes`
     - `vpn_proxy` (`vpn_v1`): `"AKUN:VPN:v1\0" || provider_name || protocol || endpoint_host || linked_account_id || started_at_utc || expires_at_utc || expiry_local_date || config_secret || notes`
     - `subscription` (`sub_v1`): `"AKUN:SUB:v1\0" || vendor_name || linked_account_id || plan_duration_months || billing_cycle_days || started_at_utc || expires_at_utc || expiry_local_date || auto_renew || notes`
     - `note` (`note_v1`): `"AKUN:NOTE:v1\0" || title || notes || tags_json`

### 4.3 3-Way Dedup & Conflict Resolution Logic (Never Silent Overwrite)

```
Incoming Operation (client_id, idempotency_key)
  |
  +--> [1] Check sync_idempotency_log(idempotency_key)
  |       +-- Found --> Return cached result_status & result_record_id (NOOP)
  |
  +--> [2] Lookup target record:
  |        - If record_id is provided -> match records.id
  |        - Else if record_type in ('credential', 'esim', 'note') -> match active canonical_key
  |        - Else (vpn_proxy / subscription) -> match (canonical_key, started_at_utc)
  |       +-- Not found --> Insert new record (rev=1), log idempotency + audit -> "created"
  |
  +--> [3] Compare incoming content_hash == local.content_hash
  |       +-- Equal --> Log idempotency -> "unchanged"
  |
  +--> [4] Inspect field-level diffs across non-empty incoming fields
          |-- (a) Incoming base_revision == local.revision
          |       --> Update fields, revision += 1, recompute hash -> "updated"
          |
          |-- (b) Every differing local field is currently NULL or empty ('')
          |       (e.g. filling password_secret on a link_esim credential stub,
          |        or adding iccid/expires_at_utc)
          |       --> Safe Non-Destructive Merge, revision += 1 -> "merged"
          |
          +-- (c) Any differing local field is already non-empty AND
                  base_revision is absent or != local.revision
                  --> Insert row into sync_conflicts (status='pending'),
                      leave local record UNTOUCHED -> "conflict_queued"
```

**`link_esim` Auto-Stub & Subsequent Merge Example:**
1. AI calls `link_esim` for `by.U` (`+628515550199`) linked to `user@gmail.com`, before the Gmail password is known.
2. `akun-core` derives `service_domain = "gmail.com"` from the email host (or `"gmail.com"` for `@gmail.com`, else email host) and checks for `cred|gmail.com|user@gmail.com`. Finding none, it inserts a credential stub (`service_name = "Google"`, `service_domain = "gmail.com"`, `email_or_username = "user@gmail.com"`, `canonical_key = "cred|gmail.com|user@gmail.com"`, `password_secret = NULL`, `source_origin = "ai_mcp"`) and links `esim_records.linked_account_id` to it.
3. Later, PC auto-save calls `upsert_credential("gmail.com", "user@gmail.com", password_secret = "s3cr3t!")` (without `base_revision`).
4. Both operations resolve to `cred|gmail.com|user@gmail.com`, and because `local.password_secret IS NULL`, Step 4(b) triggers **Safe Non-Destructive Merge** (`"merged"`), populating `password_secret` without creating a second row or a spurious conflict.

**Conflict Approval Sheet Resolution:**
- Pending rows in `sync_conflicts` appear on the Android **Bridge** screen with the names of the changed fields. The user picks **`Keep Local`** or **`Accept Incoming`**; `Merge` per field is available through `nativeResolveConflict`. Accepting applies every listed field and leaves all others untouched.
- An explicit `record_id` of another record type is an error. Changing the identity behind a `record_id` (service, email, phone number, provider, start date) without a current `base_revision` is a conflict.

---

## 5. JSON-RPC 2.0 & MCP Tool Schemas

### 5.1 HTTP/1.1 + HMAC Request Wire Envelope

```http
POST /rpc HTTP/1.1
Host: 127.0.0.1:18492
Content-Type: application/json; charset=utf-8
Content-Length: 248
X-Akun-Client-Id: 019412b0-7f1a-7000-8a11-3c9e0b12a001
X-Akun-Timestamp: 1797638400
X-Akun-Nonce: 9a4f1c2e8b0d3a7f5e1c9d4b2a8f6e01
X-Akun-Signature: 4c8d...9f12

{"v":2,"n":"<nonce_b64>","ct":"<sealed JSON-RPC request>"}
```

The sealed plaintext is the JSON-RPC request, for example `{"jsonrpc":"2.0","id":"req-1","method":"vault_status","params":{}}`. Examples below show plaintext.

### 5.2 Complete MCP Tool Catalog (9 Tools)

`idempotency_key` is required on the wire but optional for MCP callers: `akun-mcp` creates one per call. New notes get a key derived from their content, so a retry does not create a second note. Reuse a key only to retry the same call.

| Tool / RPC Method | Parameters (JSON Schema Summary) | Returns / Behavior |
| :--- | :--- | :--- |
| `vault_status` | `{}` (empty object) | `{ locked, bridge_authenticated, schema_version, allow_secret_read_active, allow_secret_read_ttl_sec, sealed_queue_count, pending_conflicts }` (`pending_conflicts` is `null` when locked) |
| `upsert_credential` | `{ idempotency_key: string!, service_name: string!, service_domain?: string, email_or_username: string!, password_secret?: string\|null, totp_secret?: string\|null, recovery_notes?: string, notes?: string, tags?: string[], base_revision?: int, record_id?: string }` | `{ status: "created"\|"unchanged"\|"updated"\|"merged"\|"conflict_queued"\|"sealed_queued", record_id?, conflict_id?, revision? }` |
| `link_esim` | `{ idempotency_key: string!, phone_number_e164: string!, carrier_name: string!, linked_email?: string, iccid?: string, eid?: string, plan_name?: string, activated_at_utc?: int64, expires_at_utc?: int64, grace_days?: int, notes?: string, record_id?: string, base_revision?: int }` | Resolves or auto-stubs `linked_email` credential (`password_secret = NULL`), upserts `esim_records` linked to `linked_account_id`; returns `{ status, esim_record_id, linked_account_id, stub_created }` |
| `upsert_subscription` | `{ idempotency_key: string!, kind: "vpn_proxy"\|"subscription"!, provider_name: string!, linked_email?: string, protocol?: string, endpoint_host?: string, started_at_utc: int64!, expires_at_utc?: int64, duration_days?: int, duration_months?: int, auto_renew?: bool, config_secret?: string, lead_days?: int[], notes?: string, record_id?: string, base_revision?: int }` | Computes `expires_at_utc` via calendar clamping if duration provided; resolves/stubs `linked_email`; updates `reminder_policies` + `reminder_manifest.json` |
| `upsert_note` | `{ idempotency_key: string!, record_id?: string, title: string!, body: string!, tags?: string[], match_by_title?: bool, base_revision?: int }` | Creates or updates free-form encrypted note (`canonical_key = NULL` unless `match_by_title: true`) |
| `list_records` | `{ record_type?: "note"\|"credential"\|"esim"\|"vpn_proxy"\|"subscription", query?: string, tag?: string, limit?: int (<=100), offset?: int }` | Unlocked only (`LOCKED_READ_DENIED` when locked). Returns masked summaries (`has_password: bool`, secrets **never** included) |
| `get_record` | `{ record_id: string!, include_secrets?: bool (default false) }` | Unlocked only. Masks secrets unless `include_secrets == true` AND user's 5m `Allow Secret Read` toggle is active (`SECRET_READ_DISABLED` otherwise) |
| `list_expiring` | `{ days_ahead?: int (default 30) }` | Unlocked only. Returns `{ items: [{ record_id, record_type, provider_name, linked_email, expires_at_utc, days_remaining, state }] }` |
| `batch_sync` | `{ batch_idempotency_key: string!, items: Array<TypedOperation> (1..100) }` | Each item specifies `{ op: "upsert_credential"\|"link_esim"\|"upsert_subscription"\|"upsert_note", params: {...} }` with per-item `idempotency_key`. Returns `{ results: [...] }` with per-item status (`created\|unchanged\|merged\|conflict_queued\|sealed_queued\|error`) |

### 5.3 Concrete Request & Response Examples

#### Example A — `link_esim` (Unlocked, Auto-Stubs Gmail Credential)

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "rpc-101",
  "method": "link_esim",
  "params": {
    "idempotency_key": "pc-20261219-esim-byu-01",
    "phone_number_e164": "+628515550199",
    "carrier_name": "by.U",
    "linked_email": "user@gmail.com",
    "plan_name": "Yang Bikin Nagih 20GB",
    "expires_at_utc": 1798588800000
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "rpc-101",
  "result": {
    "status": "created",
    "esim_record_id": "019412c1-0001-7000-8000-000000000011",
    "linked_account_id": "019412c1-0000-7000-8000-000000000010",
    "stub_created": true,
    "revision": 1
  }
}
```

#### Example B — `batch_sync` (Vault **LOCKED** -> Sealed-Inbox Queue)

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "rpc-102",
  "method": "batch_sync",
  "params": {
    "batch_idempotency_key": "pc-batch-20261219-02",
    "items": [
      {
        "op": "upsert_subscription",
        "params": {
          "idempotency_key": "pc-20261219-ghostvpn-01",
          "kind": "vpn_proxy",
          "provider_name": "Ghost VPN",
          "linked_email": "user@gmail.com",
          "protocol": "WireGuard",
          "started_at_utc": 1797638400000,
          "duration_months": 1
        }
      }
    ]
  }
}
```

**Response (Locked):**
```json
{
  "jsonrpc": "2.0",
  "id": "rpc-102",
  "result": {
    "vault_locked": true,
    "results": [
      {
        "idempotency_key": "pc-20261219-ghostvpn-01",
        "status": "sealed_queued",
        "sealed_queue_count": 1
      }
    ]
  }
}
```

#### Example C — Locked Read Denied (`list_records`) & Secret Read Gated (`get_record`)

**`list_records` while LOCKED:**
```json
{
  "jsonrpc": "2.0",
  "id": "rpc-103",
  "error": {
    "code": -32001,
    "message": "Vault is locked. Reads are denied while locked.",
    "data": { "error_code": "LOCKED_READ_DENIED" }
  }
}
```

**`get_record` with `include_secrets: true` while `Allow Secret Read` is OFF (Unlocked):**
```json
{
  "jsonrpc": "2.0",
  "id": "rpc-104",
  "error": {
    "code": -32002,
    "message": "Plaintext secret read is disabled. Enable Allow Secret Read in AKUN Bridge settings.",
    "data": { "error_code": "SECRET_READ_DISABLED" }
  }
}
```

### 5.4 CSV Import (`akun-mcp sync-csv`)

- Columns are found by header name (Chrome, Edge, Firefox, Safari, Bitwarden). A file without a recognised header is refused, because guessing could file a password under a visible field.
- Quoted commas, quotes, and line breaks are supported, and passwords are not trimmed. Rows without a username or password are reported with their line number and skipped.
- The exit code is nonzero if any item failed.
