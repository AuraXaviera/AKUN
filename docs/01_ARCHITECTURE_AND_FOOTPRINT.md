# AKUN — Core Architecture, FFI Boundary & Footprint Specification

**Document ID:** `01_ARCHITECTURE_AND_FOOTPRINT.md`  
**Scope:** Requirement R1 (Rust Core <-> Android UI Architecture, JNI Boundary, Service Ownership & Minimal Footprint Budget)  
**Phase:** Planning-Only (No source code, Gradle, Cargo, or XML files exist in this phase)  
**Contract Alignment:** `SPEC.md` § 1.1 (Cross-File Contracts) & § 2.1 (R1)

---

## 1. Architectural Overview & System Topology

AKUN strictly separates **cryptography, encrypted relational persistence, expiry mathematics, and sync conflict logic** inside a pure, cross-platform Rust core (`akun-core`) from a **minimalist native Android presentation & platform-integration shell** (`akun-android`). A thin JNI dynamic library (`akun-ffi` -> `libakun_core.so`) bridges the two across a coarse-grained, secret-minimized boundary.

### 1.1 High-Level Component & Data-Flow Diagram

```mermaid
flowchart TB
    subgraph PC["PC / AI Host (Windows / macOS / Linux)"]
        AI["AI Client / MCP Host"]
        MCP["akun-mcp (Rust stdio binary)"]
        ADB["adb forward tcp:18492 -> localabstract:akun_bridge_v1"]
        AI <-->|"MCP JSON-RPC over stdio"| MCP
        MCP <-->|"HTTP/1.1 POST /rpc over 127.0.0.1:18492"| ADB
    end

    subgraph ANDROID["Android App Process (minSdk 26 / targetSdk 35)"]
        subgraph UI["Presentation Layer (Views + ViewBinding, zero Material 3)"]
            ACT["MainActivity (FLAG_SECURE) + Fragments"]
            SCREENS["7 Hallmark Screens / Sheets + SecretBuffer"]
            BIO["BiometricPrompt.CryptoObject + KeystoreBioManager"]
            ACT --- SCREENS
            SCREENS --- BIO
        end

        subgraph PLAT["Android Platform Services & Workers"]
            FGS["AkunBridgeService (dataSync FGS + onTimeout)\nKotlin LocalServerSocket('akun_bridge_v1')"]
            KBM["KeystoreBridgeManager (bridge_peers.bin AES-GCM)"]
            WORK["WorkManager + AlarmManager\n+ Boot/Time Receivers"]
            CLIP["ClipboardGuard (EXTRA_IS_SENSITIVE + SHA-256 clear)"]
        end

        subgraph FFI["JNI Boundary (akun-ffi -> libakun_core.so)"]
            JNI["21 Coarse-Grained #[no_mangle] JNI Entrypoints\nCORE_STATE: Mutex<CoreState> + Zeroizing<Vec<u8>>"]
        end

        subgraph CORE["Pure Rust Core (akun-core, cross-platform)"]
            MOD["model"]
            CRY["crypto (Argon2id, XChaCha20-Poly1305, X25519, BLAKE3, HMAC)"]
            VLT["vault (:memory: rusqlite bundled+serialize, atomic I/O)"]
            EXP["expiry (local calendar math, manifest reconciliation)"]
            SYN["sync (canonical_key dedup, merge/conflict, RPC router)"]
            VLT --- CRY
            VLT --- MOD
            EXP --- MOD
            SYN --- MOD
            SYN --- CRY
        end

        subgraph DISK["App-Private FilesDir (allowBackup=false, excluded in dataExtractionRules)"]
            F1["vault.akun (Binary Header + AAD + Encrypted SQLite)"]
            F2["sealed_inbox.akun (X25519 Locked Staging Frames)"]
            F3["bio_key_wrap.bin (Keystore AES-GCM wrapped DEK)"]
            F4["bridge_peers.bin (Keystore AES-GCM paired PC HMAC keys)"]
            F5["reminder_manifest.json (Non-secret trigger/dedup state)"]
        end

        SCREENS -->|"UTF-8 JSON / jbyteArray"| JNI
        BIO -->|"Unwrapped DEK jbyteArray (zeroed)"| JNI
        FGS -->|"Request body + bridgeContextJson"| JNI
        KBM <-->|"Decrypt/Encrypt bridge_peers.bin"| F4
        KBM -->|"decrypted_peers_json"| FGS
        WORK -->|"Reads/Updates when locked"| F5
        WORK -->|"nativeSweepReminders, locked or unlocked"| JNI
        WORK -->|"nativeReconcileManifest when unlocked"| JNI
        JNI --> CORE
        VLT <--> F1
        SYN <--> F2
        BIO <--> F3
        EXP <--> F5
    end

    ADB <-->|"USB / localabstract:akun_bridge_v1"| FGS
```

### 1.2 Architectural Invariants

1. **Zero Cloud & Zero Network Socket Outside Localhost/ADB:** `akun-android` requests **zero** `INTERNET` permission in `AndroidManifest.xml`. All communication with PC AI tools uses `android.net.LocalServerSocket("akun_bridge_v1")` forwarded over USB/ADB (`adb forward`). LAN Wi-Fi / mTLS / Noise-PSK transport is explicitly out of scope for v1 (`M0`–`M6`).
2. **Strict Cross-Platform `akun-core`:** `akun-core` contains **zero** `jni`, `android`, `libc`, or `std::os::unix` calls. All file locking/atomic writes and time abstractions use portable `std::fs` + `sync_all()` + atomic rename and explicit injected `now_utc_ms` / `local_date_iso` parameters, enabling identical compilation and `cargo test` execution on Windows, macOS, Linux, and Android NDK targets.
3. **Single Source of Domain Truth:** Deduplication, canonical identity key generation, expiry calendar-day math, SQLite schema migrations, cryptographic envelope verification, and RPC dispatch execute solely in `akun-core`. Kotlin never parses `vault.akun` or performs crypto outside Android `KeyStore` / `BiometricPrompt` hardware key wrapping.
4. **In-Memory Plaintext Only While Unlocked:** SQLite runs exclusively in `:memory:` via `rusqlite` (`serialize`/`deserialize`), never writing an unencrypted `.db`, `-wal`, or `-shm` file to flash storage.

---

## 2. Crate & Android Module Blueprint (Future Build Phase)

> **Planning-Only Notice:** The directory tree below is a **future build-phase blueprint** for milestones `M0`–`M6`. **None** of these source, Cargo, Gradle, or XML files are created during the planning phase.

```text
akun/                                       # Future repository root
├── rust/
│   ├── Cargo.toml                          # Workspace: ["akun-core", "akun-ffi", "akun-mcp"]
│   ├── Cargo.lock
│   ├── akun-core/                          # Pure Rust domain library (zero Android/JNI deps)
│   │   ├── Cargo.toml
│   │   └── src/
│   │       ├── lib.rs                      # Public domain API + VaultSession state machine
│   │       ├── error.rs                    # AkunError enum -> stable FFI & JSON-RPC error codes
│   │       ├── model/                      # Record, Credential, EsimRecord, VpnProxyRecord, Subscription, Note
│   │       ├── crypto/                     # Argon2id, XChaCha20-Poly1305, X25519 sealed-box, HMAC-SHA256, BLAKE3, Zeroizing
│   │       ├── vault/                      # :memory: SQLite, PRAGMA foreign_keys=ON, vault.akun header+AAD, sealed_inbox.akun, pruning
│   │       ├── expiry/                     # Local calendar math, tier evaluation, Snooze/Dismiss/Renew, reminder_manifest.json
│   │       └── sync/                       # Canonical keys, non-destructive merge, sync_conflicts, idempotency, JSON-RPC 2.0 router
│   ├── akun-ffi/                           # Thin cdylib -> libakun_core.so (JNI + panic-safe envelope)
│   │   ├── Cargo.toml
│   │   └── src/
│   │       ├── lib.rs                      # JNI_OnLoad, static CORE_STATE: Mutex<CoreState>, 21 entrypoints
│   │       ├── envelope.rs                 # { ok, data / error } JSON + [0x00]/[0x01] binary secret envelope
│   │       └── secret_jni.rs               # jbyteArray <-> Zeroizing<Vec<u8>> marshaling
│   └── akun-mcp/                           # Standalone PC stdio MCP server (Windows/macOS/Linux)
│       ├── Cargo.toml
│       └── src/
│           ├── main.rs                     # stdio MCP loop + tool registry
│           ├── bridge_client.rs            # TcpStream 127.0.0.1:<port> HTTP/1.1 + HMAC-SHA256 signer
│           └── tools.rs                    # 9 MCP tool definitions & schema validation
└── android/
    ├── settings.gradle.kts
    ├── build.gradle.kts
    ├── gradle/libs.versions.toml
    └── app/
        ├── build.gradle.kts                # minSdk 26, targetSdk 35, R8 full mode, ABI filters
        ├── proguard-rules.pro              # Keep JNI native methods + kotlinx/JSON bridge models
        └── src/main/
            ├── AndroidManifest.xml         # allowBackup=false, dataExtractionRules, AkunBridgeService(dataSync)
            ├── res/
            │   ├── values/tokens.xml       # OKLCH-derived Light tokens, type scale, spacing
            │   ├── values-night/tokens.xml # OKLCH-derived Dark tokens (re-derived, zero #000/#FFF)
            │   ├── xml/data_extraction_rules.xml
            │   └── layout/                 # ViewBinding XML layouts for 7 screens/sheets
            └── kotlin/id/pribadi/akun/
                ├── AkunApp.kt              # ProcessLifecycleOwner auto-lock + System.loadLibrary("akun_core")
                ├── core/
                │   ├── AkunNative.kt       # external fun declarations matching akun-ffi ABI
                │   ├── SecretBuffer.kt     # AutoCloseable byte wrapper zeroing on close()
                │   └── VaultRepository.kt  # Single-flight Mutex + manifest generation sync
                ├── security/
                │   ├── KeystoreBioManager.kt    # API 26-29 vs 30+ KeyGenParameterSpec + StrongBox fallback
                │   ├── KeystoreBridgeManager.kt # akun_bridge_peers_key wrap/unwrap + atomic bridge_peers.bin I/O
                │   ├── ClipboardGuard.kt        # EXTRA_IS_SENSITIVE + SHA-256 foreground clear + WorkManager fallback
                │   └── WindowSecurity.kt        # FLAG_SECURE + screenshot blocking
                ├── bridge/
                │   ├── AkunBridgeService.kt     # START_NOT_STICKY dataSync FGS + onTimeout() + 30m idle shutdown
                │   ├── BridgeController.kt      # Allow Secret Read 5m timer, AdvanceNonceFloor, Stop Bridge banner state
                │   └── LocalRpcServer.kt        # LocalServerSocket("akun_bridge_v1") + HTTP/1.1 1 MiB framing
                ├── reminder/
                │   ├── ExpiryWorker.kt         # WorkManager 24h periodic + AlarmManager fallback
                │   ├── SystemRescheduleReceiver.kt # BOOT_COMPLETED, TIME_SET, TIMEZONE_CHANGED, MY_PACKAGE_REPLACED
                │   └── NotificationPrivacy.kt  # akun_expiry_urgent / upcoming + VISIBILITY_PRIVATE
                └── ui/                         # 7 screens/sheets + Hallmark custom focus/hit-target helpers
```

---

## 3. Core Technology & Boundary Trade-Off Decisions

### 3.1 FFI Boundary Trade-Off (`jni` + JSON/ByteArray vs. `UniFFI` vs. JNA/Fine-Grained JNI)

| Dimension | **Selected: Coarse-Grained `jni` + UTF-8 JSON & `ByteArray`** | Rejected: `UniFFI` (Kotlin Bindings) | Rejected: Fine-Grained Per-Field JNI (`GetFieldID` / `NewObject`) |
| :--- | :--- | :--- | :--- |
| **APK & DEX Footprint** | **Minimal (~0 KB extra JVM deps)** — `serde` + `serde_json` are already required in Rust for R4 JSON-RPC/MCP. | **+1.6 to 2.0 MB bloat** — standard `UniFFI` Kotlin bindings pull `net.java.dev.jna:jna` AAR + generated wrapper classes. | Moderate C/Rust boilerplate; high DEX method count for dozens of JNI glue classes. |
| **JNI Crossing Overhead** | **Low (21 logical entrypoints total)** — 1 crossing per user/bridge operation. | Low–Moderate (FFI struct buffer copies + JNA native dispatch overhead). | **High** — constructing nested lists of records across JNI requires hundreds of `NewObject`/`NewStringUTF` calls. |
| **Secret Lifetime Control** | **Exact** — passphrases enter strictly as `jbyteArray` (zeroed in Kotlin `finally` + Rust `Zeroizing`); `nativeExportDekForBio` & `nativeRevealSecret` return binary `[0x00][bytes]` envelopes wrapped directly in `SecretBuffer` so secret bytes never enter JVM `String` heap. | Weakened — `UniFFI` defaults to `kotlin.String` (immutable in JVM heap until GC) for string fields unless custom `ByteBuffer` hacks are added. | Poor — `NewStringUTF` pins plaintext secrets on the JVM heap during list hydration. |
| **ABI Stability & Maintenance** | **21 logical entrypoints** (`22` `external fun` signatures) returning `{ ok, data / error }` or `[0x00]`/`[0x01]` binary envelopes. Trivial to test via `cargo test` + JVM host tests. | Generated glue complicates custom `ByteArray` zeroization and opaque handle locking. | Fragile — every schema field change requires updating both Rust JNI glue and Kotlin classes. |

### 3.2 Android UI Framework Trade-Off (Native Views + ViewBinding vs. Jetpack Compose + Material 3)

| Dimension | **Selected: Native Android Views + `ViewBinding` + `RecyclerView` + `SpringAnimation` (ZERO `material` / `ConstraintLayout` libs)** | Rejected: Jetpack Compose + Material 3 | Rejected: Flutter / React Native |
| :--- | :--- | :--- | :--- |
| **Release APK Size (`arm64-v8a`)** | **<= 4.0 MB total** (lean `core-ktx`, `activity-ktx`, `fragment-ktx`, `recyclerview`, `biometric`, `work-runtime-ktx`, `lifecycle`, `dynamicanimation`; zero `com.google.android.material` or `constraintlayout`). | **~6.5–8.5 MB+** (`compose.ui`, `compose.foundation`, `material3`, `material-icons-extended`, Compose compiler runtime). | **~12–22 MB+** (engine + Dart/JS runtime). |
| **RAM RSS (Locked / Unlocked)** | **<= 32 MB locked / <= 48 MB unlocked** — flat `View` hierarchies + `RecyclerView` view recycling. | **~45–70 MB+** (slot table, composition tree, Skia/shader caches). | **~75–120 MB+**. |
| **Cold Start Time** | **<= 250 ms** to interactive Lock Screen (XML layout inflation + `System.loadLibrary`). | **~450–800 ms** (Compose runtime init + first composition + shader compilation). | **~700–1200 ms**. |
| **Hallmark Anti-Slop Control** | **Pixel-exact** — direct token XML attributes (`@color/...`, `@dimen/...`), custom 1dp hairline drawables, explicit `TouchDelegate` `>= 48dp` hit boxes, zero forced Material 3 ripple/elevation defaults. | Material 3 injects default surface tints, 4dp/8dp elevation overlays, oversized pill shapes, and ripple washes that must be fought per component. | Imitates native feel awkwardly; adds accessibility and `FLAG_SECURE` quirks. |

### 3.3 Storage & SQLite Contract (`rusqlite` `["bundled", "serialize"]`)

Per `SPEC.md` § 1.1.1 & § 2.1.2:
1. **Cargo Dependency Lock:**
   `rusqlite = { version = "0.32", default-features = false, features = ["bundled", "serialize"] }` (pin exact minor/patch in `Cargo.lock` during `M0`).
2. **Forbidden `SQLITE_OMIT_*` Exclusions:**
   Build scripts or `LIBSQLITE3_FLAGS` used to strip SQLite for footprint **MUST NEVER** define any of:
   - `SQLITE_OMIT_DESERIALIZE` (required for `sqlite3_serialize` / `sqlite3_deserialize`)
   - `SQLITE_OMIT_FOREIGN_KEY` (required for `ON DELETE CASCADE` / `ON DELETE SET NULL` relational integrity)
   - `SQLITE_OMIT_ALTERTABLE` (required for future forward schema migrations)
   - `SQLITE_OMIT_TRIGGER` (required for integrity/audit triggers if introduced)
3. **Amalgamation-Safe Size-Reducing `SQLITE_OMIT_*` Flags:**
   Because `rusqlite` `bundled` compiles `libsqlite3-sys`'s pre-generated `sqlite3.c` amalgamation (where SQLite warns that many `SQLITE_OMIT_*` flags are unsupported outside full source builds), `LIBSQLITE3_FLAGS` is restricted by default to amalgamation-safe defines:
   - `-DSQLITE_OMIT_LOAD_EXTENSION`
   - `-DSQLITE_OMIT_DEPRECATED`
   - `-DSQLITE_OMIT_PROGRESS_CALLBACK`
   Any additional `SQLITE_OMIT_*` flags (e.g., `SQLITE_OMIT_TRACE`, `SQLITE_OMIT_SHARED_CACHE`) are explicitly gated on passing both Android NDK (`aarch64-linux-android`) and host MSVC/GCC `cargo test` compilation in Milestone `M0` (`05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md`).
4. **Runtime Mandatory Invariants:**
   - Every `:memory:` connection open or `deserialize` call **MUST** invoke `sqlite3_deserialize` with flags `SQLITE_DESERIALIZE_FREEONCLOSE | SQLITE_DESERIALIZE_RESIZEABLE` (never `SQLITE_DESERIALIZE_READONLY`).
   - Immediately execute `PRAGMA foreign_keys = ON;` on the opened/deserialized `Connection` before any query or DML executes.

---

## 4. `akun-ffi` JNI ABI Surface & Memory Lifecycle

### 4.1 Complete Native Entrypoint Specification (21 Logical Entrypoints / 22 Native Functions)

**Single Rust-Side Concurrency Lock (`CORE_STATE: Mutex<CoreState>`):**  
`akun-ffi` owns a single global `static CORE_STATE: Mutex<CoreState>` holding `Option<ActiveSession>` (active handle, `:memory:` SQLite connection, `DEK`, `sealed_priv`), `ReplayNonceCache` (1,024 entries), `RateLimiter` (20 req/s + 5-failure 60s backoff), and serialized `sealed_inbox.akun` file I/O. Routing all stateful session and bridge operations through `CORE_STATE` eliminates handle-vs-locked TOCTOU races between UI lifecycle calls (`nativeLock`) and concurrent `LocalRpcServer` threads (`nativeHandleBridgeRpc`), as well as concurrent append corruption on `sealed_inbox.akun`.

All native methods reside in Kotlin object `id.pribadi.akun.core.AkunNative` and map 1:1 to `#[no_mangle] pub extern "system" fn Java_id_pribadi_akun_core_AkunNative_<method>` in `akun-ffi`.

| # | Kotlin Signature (`AkunNative`) | Direction & Purpose | Secret / Memory Rules |
| :--- | :--- | :--- | :--- |
| 1 | `nativeInitEnv(vaultDir: String): ByteArray` | Initializes path context; reports `{ vault_exists, sealed_pub_b64, pending_sealed_count }` | Zero secrets returned. |
| 2 | `nativeVaultExists(vaultDir: String): Boolean` | Fast non-throwing check for `vault.akun` presence | Pure `stat` check. |
| 3 | `nativeCreateVault(vaultDir: String, passphraseBytes: ByteArray, nowUtcMs: Long, localOffsetMinutes: Int): ByteArray` | Generates random DEK + X25519 keypair, runs Argon2id, writes `vault.akun`, opens session in `CORE_STATE`; returns `{ handle, sealed_pub_b64 }` | `passphraseBytes` copied into `Zeroizing<Vec<u8>>`; caller zeroes `ByteArray` in `finally`. |
| 4 | `nativeUnlockWithPassphrase(vaultDir: String, passphraseBytes: ByteArray, nowUtcMs: Long, localOffsetMinutes: Int): ByteArray` | Derives KEK via Argon2id, unwraps DEK, decrypts `vault.akun`, ingests `sealed_inbox.akun` crash-safely, returns `{ handle, pending_sealed_count, pending_conflicts, warning? }` | `passphraseBytes` zeroed immediately in Rust & Kotlin `finally`. |
| 5 | `nativeUnlockWithDek(vaultDir: String, dekBytes: ByteArray, nowUtcMs: Long, localOffsetMinutes: Int): ByteArray` | Unlocks using 32-byte `DEK` unwrapped by `BiometricPrompt.CryptoObject` from `bio_key_wrap.bin`; ingests `sealed_inbox.akun` | `dekBytes` must be 32 bytes; copied to `Zeroizing<[u8; 32]>`; Kotlin zeroes `dekBytes` in `finally`. |
| 6 | `nativeExportDekForBio(handle: Long): ByteArray` | Returns binary envelope `[0x00][32-byte DEK]` on success, or `[0x01][UTF-8 error JSON]` on failure, ONLY during active biometric enrollment | Kotlin wraps returned byte slice directly in `SecretBuffer` (never JVM `String` or JSON `dek_b64`), encrypts via `Cipher` (`CryptoObject`) into `bio_key_wrap.bin`, and zeroes immediately in `finally`. |
| 7 | `nativeChangePassphrase(handle: Long, oldPassphraseBytes: ByteArray, newPassphraseBytes: ByteArray): ByteArray` | Verifies `oldPassphraseBytes` against `vault.akun`, derives new `KEK` with fresh 32-byte salt, re-wraps **same `DEK`**, generates fresh `payload_nonce`, atomically rewrites `vault.akun` | Preserves `bio_key_wrap.bin` validity; both passphrase arrays zeroed in `finally`. |
| 8 | `nativeLock(handle: Long): ByteArray` | Under `CORE_STATE`, zeroizes `DEK` + `sealed_priv`, closes `:memory:` SQLite (freeing serialized buffer), clears active session | Idempotent on already-locked state. |
| 9 | `nativeImportVault(vaultDir: String, backupBytes: ByteArray, passphraseBytes: ByteArray, nowUtcMs: Long, localOffsetMinutes: Int): ByteArray` | Restores an exported `vault.akun` and unlocks it. The passphrase must open the backup before anything is written; an existing vault is never replaced (`VAULT_ALREADY_EXISTS`); the biometric flag is cleared | Auto-lock has no JNI call: Kotlin measures background time and calls `nativeLock`. |
| 10 | `nativeQueryRecords(handle: Long, filterJson: String): ByteArray` | Queries filtered summaries (`{ type?, query?, tag?, include_archived?, limit?, offset? }`) with linked parent/child preview metadata | **Secrets omitted/masked** (`has_password: bool`, never `password_secret`). |
| 11 | `nativeGetRecordDetail(handle: Long, recordId: String): ByteArray` | Fetches full record metadata, linked eSIM/VPN/Credential relationships, and masked field flags | Secrets masked by default (`password_secret: null`, `has_password: true`). |
| 12 | `nativeRevealSecret(handle: Long, recordId: String, fieldName: String): ByteArray` | Fetches single secret (`fieldName` in `"password_secret" \| "totp_secret" \| "config_secret"`) returning binary envelope `[0x00][UTF-8 secret bytes]` or `[0x01][UTF-8 error JSON]` | Kotlin wraps returned bytes directly in `SecretBuffer : AutoCloseable` (never allocates JVM `String`); cleared on `close()`, lock, or screen exit. |
| 13 | `nativeUpsertRecord(handle: Long, recordJson: String, nowUtcMs: Long, localOffsetMinutes: Int): ByteArray` | Inserts or updates Note, Credential, eSIM, VPN/Proxy, or Subscription inside SQLite transaction; updates `vault.akun` + `reminder_manifest.json` | Writes `audit_log` + enforces bounded pruning; zeroizes transient JSON buffer on drop. |
| 14 | `nativeDeleteRecord(handle: Long, recordId: String, hardDelete: Boolean, nowUtcMs: Long, localOffsetMinutes: Int): ByteArray` | Soft-archives (`is_archived = 1` for Undo window) or hard-deletes (`DELETE` with `PRAGMA foreign_keys = ON` cascade/set-null) | Re-serializes `vault.akun` atomically + updates `reminder_manifest.json`. |
| 15 | `nativeEvaluateExpiryQueue(handle: Long, localDateIso: String, localOffsetMinutes: Int, nowUtcMs: Long): ByteArray` | Evaluates all tracked eSIMs, VPN/Proxies, and Subscriptions against `localDateIso` & `localOffsetMinutes`, returning urgency-sorted queue (`days_remaining`, status) | Uses tabular numeric fields; emits refreshed `reminder_manifest.json`. |
| 16 | `nativeAckExpiryReminder(handle: Long, recordId: String, actionJson: String, localDateIso: String, localOffsetMinutes: Int, nowUtcMs: Long): ByteArray` | Applies `snooze`, `dismiss`, or `renew` (with calendar clamping), updates `reminder_policies` + `audit_log`, persists `vault.akun` & manifest | Returns updated item state + next trigger UTC. |
| 17 | `nativeReconcileManifest(handle: Long, manifestJson: String): ByteArray` | Merges locked-mode `reminder_manifest.json` alert history (`last_notified_tier_days`, `last_notified_local_date`) back into `reminder_policies` | Prevents duplicate notifications after unlock/reboot/timezone change. |
| 18 | `nativeHandleBridgeRpc(vaultDir: String, rpcRequestJson: String, bridgeContextJson: String): ByteArray` | Inspects `CORE_STATE` under `Mutex` (zero handle TOCTOU); verifies HMAC-SHA256, 300s timestamp window, `ReplayNonceCache`, revocation in `decrypted_peers_json`, and `RateLimiter`; routes unlocked R/W (respecting `allow_secret_read_active`) or locked `sealed_inbox.akun` | `bridgeContextJson` passes `{ client_id, timestamp_utc, nonce, signature_hex, body_sha256_hex, decrypted_peers_json, allow_secret_read_active, allow_secret_read_ttl_sec, now_utc_ms, local_date_iso, local_offset_minutes }`. |
| 19 | `nativeManageBridgePeers(currentPeersJson: String, actionJson: String): ByteArray` | Works locked or unlocked; executes `Pair`, `Revoke`, `List`, or `AdvanceNonceFloor { now_utc_sec }` (`floor = max(stored, now - 30)` for 30s clock-skew grace); returns `{ updated_peers_json, result }` | Pure transform over unwrapped peer JSON; Kotlin `KeystoreBridgeManager` re-encrypts `bridge_peers.bin` atomically under `akun_bridge_peers_key`. |
| 20 | `nativeDrainConflicts(handle: Long): ByteArray` & `nativeResolveConflict(handle: Long, resolutionJson: String, nowUtcMs: Long, localOffsetMinutes: Int): ByteArray` | Lists pending `sync_conflicts` (secrets masked) and `rejected` queued writes. Applies `keep_local`, `accept_incoming`, or `merge` to conflicts, and `discard_rejected` or `save_rejected_as_note` to rejected writes | Updates `records`, `sync_conflicts.status`, `rejected_sync_ops`, `audit_log`, and commits `vault.akun`. |
| 21 | `nativeSweepReminders(vaultDir: String, localDateIso: String, localOffsetMinutes: Int, nowUtcMs: Long): ByteArray` | Reads, evaluates, and rewrites `reminder_manifest.json` under the `CORE_STATE` lock, and copies the "already notified" state into an open session; returns `{ triggers_to_fire, next_alarm_utc_ms, lockscreen_private }` | Works locked or unlocked. Keeps all expiry tier/snooze/dismiss logic inside `akun-core`. |

*(Note: Entrypoints `#1`–`#21` map to 22 JNI `external fun` signatures because `#20` groups the paired conflict methods `nativeDrainConflicts` and `nativeResolveConflict`.)*

### 4.2 JSON Response & Error Envelope Contract

Every JSON-returning FFI method returns a UTF-8 JSON envelope (while `#6` `nativeExportDekForBio` and `#12` `nativeRevealSecret` return a binary envelope `[0x00][secret bytes]` or `[0x01][UTF-8 error JSON]` so secret bytes never enter the JVM `String` heap). Rust panics are forbidden from unwinding across JNI (`panic = "abort"` in release plus `std::panic::catch_unwind` guard in `akun-ffi` debug/test builds):

```json
// Success Envelope
{
  "ok": true,
  "data": { ... }
}

// Error Envelope
{
  "ok": false,
  "error": {
    "code": "INVALID_PASSPHRASE",
    "message": "Master passphrase is incorrect.",
    "retryable": true
  }
}
```

**Stable Error Code Enumeration (`AkunError`):**
- Auth & Crypto: `VAULT_NOT_FOUND`, `VAULT_ALREADY_EXISTS`, `INVALID_PASSPHRASE`, `HEADER_CORRUPT_OR_TAMPERED`, `DEK_INVALID`, `VAULT_LOCKED`, `INVALID_HANDLE`.
- Storage & Schema: `SQLITE_CONSTRAINT_VIOLATION`, `RECORD_NOT_FOUND`, `LINKED_PARENT_NOT_FOUND`, `STORAGE_IO_ERROR`, `SEALED_INBOX_FULL`.
- Bridge & Auth: `BRIDGE_AUTH_FAILED`, `BRIDGE_TIMESTAMP_EXPIRED`, `BRIDGE_NONCE_REPLAYED`, `BRIDGE_PEER_REVOKED`, `BRIDGE_RATE_LIMITED`, `LOCKED_READ_DENIED`, `SECRET_READ_DISABLED`, `PAYLOAD_TOO_LARGE`, `INVALID_RPC_REQUEST`.
- Internal: `INTERNAL_PANIC_PREVENTED` (never leaks stack traces, SQL queries, or secret bytes).

### 4.3 Cross-Boundary Secret & Zeroization Lifecycle

```text
[User enters Passphrase]
  -> EditText Editable copied char-by-char into UTF-8 ByteArray (NEVER .toString())
  -> Editable.clear() immediately after unlock click
  -> AkunNative.nativeUnlockWithPassphrase(vaultDir, passphraseBytes, nowUtcMs, localOffsetMinutes)
     -> Rust copies jbyteArray into Zeroizing<Vec<u8>>
     -> Argon2id -> Zeroizing<[u8; 32]> KEK -> unwraps DEK -> Zeroizing<[u8; 32]> DEK
     -> KEK & passphraseBytes dropped & zeroed before JNI returns
  -> Kotlin finally { passphraseBytes.fill(0) }

[User taps Reveal / Copy on a Credential]
  -> AkunNative.nativeRevealSecret(handle, recordId, "password_secret")
  -> Rust returns binary envelope [0x00][UTF-8 secret bytes] (never JSON String)
  -> Kotlin strips 0x00 tag and wraps bytes directly in SecretBuffer(bytes) : AutoCloseable
     -> Copy path: sets ClipData with PersistableBundle(EXTRA_IS_SENSITIVE = true),
        computes SHA-256 into ClipboardGuard, closes SecretBuffer immediately.
     -> Reveal path: renders into TextView via CharBuffer/custom CharSequence;
        onPause / onStop / auto-lock / view detached -> secretBuffer.close() -> bytes.fill(0).
```

---

## 5. Bridge Socket, Keystore Peers & Service Boundary (`01` <-> `04` Contract)

1. **Socket Ownership (Kotlin):**
   - `AkunBridgeService` (`android:foregroundServiceType="dataSync"`) creates and owns `android.net.LocalServerSocket("akun_bridge_v1")` (max 4 concurrent client sockets).
   - Kotlin's accept loop enforces single-request bounded HTTP/1.1 `POST /rpc` framing:
     - **Max HTTP body size:** `1 MiB` (`1,048,576` bytes); oversized bodies immediately receive `413 Payload Too Large` (`PAYLOAD_TOO_LARGE`) without touching Rust.
     - **Socket read timeout:** `5,000 ms` (`soTimeout = 5000`) to prevent slowloris socket exhaustion.
   - Kotlin unwraps `bridge_peers.bin` via `KeystoreBridgeManager`, reads `Allow Secret Read` timer state from `BridgeController`, packages `{ client_id, timestamp_utc, nonce, signature_hex, body_sha256_hex, decrypted_peers_json, allow_secret_read_active, allow_secret_read_ttl_sec, now_utc_ms, local_date_iso, local_offset_minutes }` as `bridgeContextJson`, and calls `AkunNative.nativeHandleBridgeRpc(vaultDir, bodyJson, bridgeContextJson)`.
2. **Android 14 / 15 Foreground Service Lifecycle:**
   - Manifest declares `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC`, plus `POST_NOTIFICATIONS` (requested contextually when enabling Bridge Mode).
   - Starts with `START_NOT_STICKY` and `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)` displaying an ongoing low-noise notification (`VISIBILITY_PRIVATE`) with a `Stop Bridge` action button. If `POST_NOTIFICATIONS` is denied, `BridgeController` renders an in-app persistent `Stop Bridge` status banner so the user always retains a one-tap kill switch.
   - On service startup (whether vault is locked or unlocked), Kotlin calls `nativeManageBridgePeers(currentPeersJson, { action: "AdvanceNonceFloor", now_utc_sec })` (setting `nonce_window_floor_utc = max(stored_floor, now_utc_sec - 30)` for 30s clock-skew grace) and atomically re-encrypts `bridge_peers.bin` via `KeystoreBridgeManager` (`.tmp` + `sync_all()` + `rename`).
   - Enforces a **30-minute idle timeout** (resets on valid authenticated RPC).
   - Implements Android 15's mandatory `override fun onTimeout(startId: Int, fgsType: Int)` (and `onDestroy()`) calling `localServerSocket.close()` explicitly to unblock any pending `accept()` call, clearing transient state, and calling `stopSelf()` before the OS `dataSync` 6-hour quota triggers a `ForegroundServiceDidNotStopInTimeException`.
3. **Locked vs. Unlocked Behavior at Boundary:**
   - Because `bridge_peers.bin` is encrypted by a non-auth-gated Android Keystore AES-256-GCM key (`akun_bridge_peers_key`) owned by `KeystoreBridgeManager`, Kotlin unwraps `bridge_peers.bin` into `bridgeContextJson` even while the vault is locked. Inside `nativeHandleBridgeRpc`, `akun-ffi` acquires `CORE_STATE: Mutex<CoreState>`, verifies HMAC-SHA256 + replay nonce + revocation, and atomically routes unlocked sessions to `:memory:` SQLite or locked sessions to `sealed_inbox.akun` (`LOCKED_READ_DENIED` on reads).

---

## 6. Footprint Targets & Build Hardening Plan

### 6.1 Objective Footprint Targets (`arm64-v8a` Release)

| Metric | Hard Target | Stretch Target | Measurement Method |
| :--- | :--- | :--- | :--- |
| **Native library (`libakun_core.so`, `arm64-v8a`)** | **<= 2.0 MB** (was 1.8 MB before `panic = "unwind"`, section 6.3) | ~1.9 MB | `ls -lh` / `llvm-size` on stripped release `.so` inside APK |
| **Release APK (`arm64-v8a` split)** | **<= 4.0 MB** | ~2.8–3.5 MB | Gradle `assembleRelease` + `apkanalyzer apk file-size` |
| **PC `akun-mcp` binary (host release)** | **<= 3.5 MB** | ~2.0–2.8 MB | Stripped host release binary (`x86_64`/`aarch64`) |
| **Cold start to Lock screen interactive** | **<= 250 ms** | ~140–190 ms | `adb shell am start -W` / Macrobenchmark `StartupTimingMetric` |
| **Process RSS (Locked, idle)** | **<= 32 MB** | ~22–28 MB | `adb shell dumpsys meminfo id.pribadi.akun` (`TOTAL PSS` / `RSS`) |
| **Process RSS (Unlocked, 1,000 records loaded)** | **<= 48 MB** | ~34–42 MB | `dumpsys meminfo` after unlocking 1,000-row fixture vault |

### 6.2 Footprint Budget Breakdown (Release `arm64-v8a` APK)

| Component | Budgeted APK Contribution | Notes |
| :--- | :--- | :--- |
| `lib/arm64-v8a/libakun_core.so` | **1.40 MB** | `rusqlite` bundled SQLite (~650 KB) + `argon2` + `chacha20poly1305` + `x25519-dalek` + `blake3` + `serde_json` + `jni` |
| `classes.dex` (R8 minified) | **0.88 MB** | Kotlin stdlib + `core-ktx` + `activity-ktx` + `fragment-ktx` + `recyclerview` + `biometric` + `work-runtime-ktx` + `lifecycle` + `dynamicanimation` (zero `ConstraintLayout`, zero `material`) |
| `res/` + `resources.arsc` | **0.35 MB** | System fonts only (0 KB font assets), vector drawables only, `resConfigs("en")` or target locales |
| Manifest + META-INF + Signing | **0.10 MB** | `strip` native debug symbols; exclude unused Kotlin/coroutines metadata |
| **Total Estimated `arm64-v8a` APK** | **~2.73 MB** | **~1.27 MB safety margin under the 4.0 MB ceiling** |

### 6.3 Cargo Release Profile & Packaging Configuration

1. **`rust/Cargo.toml` (`[profile.release]`):**
   - `opt-level = "z"` (optimize strictly for binary size)
   - `lto = "fat"` (cross-crate dead-code elimination across `akun-core`, `rusqlite`, `argon2`, `serde`)
   - `codegen-units = 1` (maximum optimization & inlining control)
   - `panic = "unwind"` (required: `akun-ffi` turns panics into `INTERNAL_PANIC_PREVENTED` with `catch_unwind`, which `"abort"` disables. After a panic the open session is dropped, so the vault locks instead of leaving the core unusable)
   - `strip = "symbols"` (strips symbol/debug tables from `libakun_core.so`)
   - All crates configured with `default-features = false`, enabling only minimal required features (e.g., `rusqlite = { default-features = false, features = ["bundled", "serialize"] }`, `serde = { default-features = false, features = ["derive", "std"] }`).
2. **Android Gradle & R8 Plan (`android/app/build.gradle.kts`):**
   - `minSdk = 26`, `targetSdk = 35`.
   - `isMinifyEnabled = true` (`proguard-android-optimize.txt` / R8 full mode).
   - `isShrinkResources = true`.
   - `splits.abi`: `enable = true`, `include("arm64-v8a", "armeabi-v7a", "x86_64")` (`arm64-v8a` is primary production target; `x86_64` for CI emulator testing).
   - `packaging.resources.excludes`: `/META-INF/{AL2.0,LGPL2.1}`, `META-INF/*.kotlin_module`, `DebugProbesKt.bin`, `kotlin-tooling-metadata.json`.
   - **Zero `com.google.android.material`** dependency; **zero** bundled `.ttf`/`.otf` fonts; **zero** PNG/WebP raster drawables where `VectorDrawable` applies.
3. **AndroidManifest Hardening (`01` <-> `03` Contract):**
   - `android:allowBackup="false"`
   - `android:fullBackupContent="false"`
   - `android:dataExtractionRules="@xml/data_extraction_rules"` (explicitly excluding `vault.akun`, `sealed_inbox.akun`, `bio_key_wrap.bin`, `bridge_peers.bin`, `reminder_manifest.json` from cloud backup and device-to-device transfer on API 31+)
   - `android:networkSecurityConfig` / zero `INTERNET` permission.
   - `WindowManager.LayoutParams.FLAG_SECURE` applied on `MainActivity` by default (toggleable in Settings, default `ON`).
