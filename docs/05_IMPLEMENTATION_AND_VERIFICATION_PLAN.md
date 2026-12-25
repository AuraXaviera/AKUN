# 05 — Phased Implementation & Verification Plan (R5)

**Project:** AKUN — Lightweight Personal Encrypted Vault & Subscription Tracker  
**Scope:** Planning-Only Specification (Milestone Roadmap `M0`–`M6` & Objective Verification Matrix)  
**Target Build Start:** Milestone `M0` (subsequent build phase)

---

## 1. Cross-Document Alignment & Build Guardrails

Before executing any milestone (`M0`–`M6`), the implementing team must enforce these cross-file invariants defined across [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md), [02_UI_DESIGN_HALLMARK.md](02_UI_DESIGN_HALLMARK.md), [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md), and [04_PC_AI_SYNC_BRIDGE.md](04_PC_AI_SYNC_BRIDGE.md):

1. **Planning-Only -> Build Boundary:** No application code exists yet. Milestone `M0` initializes the repository and build scripts.
2. **SQLite Bundled & Runtime Contract (`01` <-> `03`):**
   - `rusqlite` MUST use `default-features = false, features = ["bundled", "serialize"]`.
   - `LIBSQLITE3_FLAGS` MUST be restricted to amalgamation-safe flags (`-DSQLITE_OMIT_LOAD_EXTENSION -DSQLITE_OMIT_DEPRECATED -DSQLITE_OMIT_PROGRESS_CALLBACK`), with any additional `SQLITE_OMIT_*` flags gated on `M0` NDK + MSVC compile verification, and **MUST NEVER** include `SQLITE_OMIT_DESERIALIZE`, `SQLITE_OMIT_FOREIGN_KEY`, `SQLITE_OMIT_ALTERTABLE`, or `SQLITE_OMIT_TRIGGER`.
   - Every `:memory:` open or `sqlite3_deserialize` call (`SQLITE_DESERIALIZE_FREEONCLOSE | SQLITE_DESERIALIZE_RESIZEABLE`, never `READONLY`) MUST immediately execute `PRAGMA foreign_keys = ON;`.
3. **App-Private On-Disk File Contract (`01` <-> `03` <-> `04`):**
   - `vault.akun`: Single unauthenticated binary header (`AKUNv1\0\0`, `flags` bit 0 biometric indicator, salt, Argon2id params, passphrase-wrapped DEK, `sealed_pub`, payload nonce) bound as AAD to the `XChaCha20-Poly1305` encrypted 4 KiB-padded SQLite snapshot. Any header modification (`flags` or passphrase re-wrap) generates a fresh `payload_nonce` and re-encrypts the full payload.
   - `sealed_inbox.akun`: Bounded append-only `X25519` sealed frames (`total_frame_len: u32 LE` excluding the 4-byte prefix; `<= 256 KiB`/frame -> `PAYLOAD_TOO_LARGE`; `<= 512` frames or `4 MiB` total; `sync_all()` on every append). Unlock discards any truncated EOF trailing frame (`partial_trailing_frame_discarded`), commits `vault.akun.tmp` + `fsync` + atomic `rename` **before** truncating `sealed_inbox.akun`.
   - `bio_key_wrap.bin`: Keystore AES-256-GCM wrapped `DEK` + 12-byte IV stored outside `vault.akun` for `BiometricPrompt.CryptoObject` initialization while locked.
   - `bridge_peers.bin`: Keystore-protected (`akun_bridge_peers_key`, owned by `KeystoreBridgeManager.kt`) paired PC store (`client_id`, `hmac_secret_b64`, `label`, `paired_at_utc`, `revoked`, `nonce_window_floor_utc`) readable while locked.
   - `reminder_manifest.json`: Non-secret schedule & alert-dedup state (`generation: u64`, `items[]: { record_id, next_trigger_utc, tier_days: i32, expiry_local_date, last_notified_tier_days, last_notified_local_date }`), written atomically (`.tmp` + `sync_all()` + `rename`) in both Rust and Kotlin and serialized in-process via a Kotlin `Mutex` + `generation` check.
4. **Bridge Socket & FFI Ownership (`01` <-> `04`):**
   - `akun-ffi` holds a single Rust-side global `static CORE_STATE: Mutex<CoreState>` owning `Option<ActiveSession>`, `ReplayNonceCache`, `RateLimiter`, and `sealed_inbox.akun` file I/O (eliminating handle-vs-locked TOCTOU and concurrent append races).
   - Kotlin `AkunBridgeService` (`START_NOT_STICKY`) + `android.net.LocalServerSocket("akun_bridge_v1")` owns socket accept + HTTP/1.1 `POST /rpc` framing (`<= 1 MiB` body, 5 s read timeout) and delegates to Rust `nativeHandleBridgeRpc(vaultDir, rpcRequestJson, bridgeContextJson)`.
   - v1 scope excludes LAN Wi-Fi / mTLS / Noise-PSK transport; transport is strictly USB/ADB `localabstract` + `127.0.0.1` TCP + PC `akun-mcp` stdio.
5. **Android-Native Hallmark Verification (`02` <-> `05`):**
   - Hallmark's web `scripts/sloplint.mjs` does **not** parse Android XML/Kotlin. All anti-slop UI verification uses Android Lint, custom Gradle/XML resource & layout checks, Robolectric/Espresso assertions, and light/dark snapshot reviews defined in § 3.4.

---

## 2. Step-by-Step Implementation Milestones (`M0`–`M6`)

### Milestone `M0` — Repo, Rust Cross-Platform Workspace & Android Skeleton Bootstrap

- **Goal:** Establish a clean, deterministic build and test harness supporting host-native Rust tests (Windows/macOS/Linux), Android NDK cross-compilation (`aarch64-linux-android`, `x86_64-linux-android`), and a lean Android Views + ViewBinding app shell with `minSdk = 26`, `targetSdk = 35`.
- **Rust Crates & Build Config:**
  - Cargo workspace members: `rust/akun-core`, `rust/akun-ffi`, `rust/akun-mcp`.
  - Release profile in root `Cargo.toml` (`[profile.release]`): `opt-level = "z"`, `lto = "fat"`, `codegen-units = 1`, `panic = "unwind"`, `strip = "symbols"`.
  - `cargo-ndk` toolchain configuration targeting `aarch64-linux-android` (production) and `x86_64-linux-android` (emulator instrumentation tests); optional `armeabi-v7a` documented for 32-bit compatibility.
  - Strict cross-platform guard: `akun-core` and `akun-mcp` forbid Unix-only `libc`/`std::os::unix` imports so `cargo test` runs natively on Windows, macOS, and Linux.
- **Android Dependencies & Config:**
  - Gradle Kotlin DSL (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, `viewBinding = true`, R8 full mode + `isShrinkResources = true`).
  - Core skeleton dependencies only: `androidx.core:core-ktx`, `androidx.activity:activity-ktx`, `androidx.fragment:fragment-ktx` (needed for `Fragment`s + `BiometricPrompt(FragmentActivity)`), `androidx.lifecycle:lifecycle-runtime-ktx`, `androidx.lifecycle:lifecycle-process`.
  - **Explicitly excluded:** `com.google.android.material`, `androidx.compose.*`, `androidx.constraintlayout:constraintlayout`, `net.java.dev.jna:jna`, `androidx.security:security-crypto`.
  - `AndroidManifest.xml` security baseline: `android:allowBackup="false"`, `android:fullBackupContent="false"`, `android:dataExtractionRules="@xml/data_extraction_rules"` excluding `vault.akun`, `sealed_inbox.akun`, `bio_key_wrap.bin`, `bridge_peers.bin`, and `reminder_manifest.json`.
- **Owned Modules / Files:**
  - `rust/Cargo.toml`, `rust/akun-core/Cargo.toml`, `rust/akun-ffi/Cargo.toml`, `rust/akun-mcp/Cargo.toml`
  - `android/build.gradle.kts`, `android/app/build.gradle.kts`, `android/app/src/main/AndroidManifest.xml`, `android/app/src/main/res/xml/data_extraction_rules.xml`
  - `scripts/build-rust-android.ps1` / `scripts/build-rust-android.sh`, `scripts/verify-all.ps1` / `scripts/verify-all.sh`
- **Objective Exit Criteria:**
  1. `cargo test --workspace` compiles and passes empty/smoke tests on host OS (Windows/macOS/Linux) with `LIBSQLITE3_FLAGS="-DSQLITE_OMIT_LOAD_EXTENSION -DSQLITE_OMIT_DEPRECATED -DSQLITE_OMIT_PROGRESS_CALLBACK"`.
  2. `cargo ndk -t arm64-v8a -t x86_64 -o android/app/src/main/jniLibs build --release -p akun-ffi` produces stripped `libakun_core.so` binaries for both ABIs with the amalgamation-safe `LIBSQLITE3_FLAGS`.
  3. `./gradlew assembleRelease` produces a signed/unsigned `arm64-v8a` APK with zero `com.google.android.material`, `constraintlayout`, or `jna` classes in the merged DEX/dependency tree (`./gradlew :app:dependencies --configuration releaseRuntimeClasspath`).
  4. Merged manifest inspection confirms `allowBackup="false"`, `fullBackupContent="false"`, `minSdkVersion="26"`, `targetSdkVersion="35"`, and `dataExtractionRules` present.

---

### Milestone `M1` — `akun-core` Encrypted Storage, Cryptography & Relational Schema

- **Goal:** Implement the complete cryptographic vault lifecycle (`vault.akun` + `sealed_inbox.akun`), `:memory:` SQLite schema with foreign-key enforcement, bounded log pruning, and deterministic persistence.
- **Rust Crates (`default-features = false` unless noted):**
  - `rusqlite` (`features = ["bundled", "serialize"]`; `LIBSQLITE3_FLAGS` restricted to amalgamation-safe `-DSQLITE_OMIT_LOAD_EXTENSION -DSQLITE_OMIT_DEPRECATED -DSQLITE_OMIT_PROGRESS_CALLBACK` verified in `M0`)
  - `argon2` (`Argon2id` KDF)
  - `chacha20poly1305` (`XChaCha20-Poly1305` AEAD)
  - `x25519-dalek` (`StaticSecret`, `PublicKey` / `EphemeralSecret`)
  - `hkdf` + `sha2` + `hmac` (HKDF-SHA256 for X25519 sealed frames; HMAC-SHA256 primitives)
  - `blake3` (normalized `content_hash`)
  - `base64` (standard URL-safe / base64 encoding for `_b64` fields & pairing URI)
  - `zeroize` (`Zeroize`, `ZeroizeOnDrop`, `Zeroizing`)
  - `rand_core` (`OsRng`)
  - `serde` (`derive`), `serde_json`
  - `uuid` (`features = ["v7", "rng", "serde"]`)
- **Owned Modules (`rust/akun-core/src/`):**
  - `crypto/kdf.rs`: Argon2id (`m = 65536 KiB`, `t = 3`, `p = 2`, 32B salt, 32B KEK).
  - `crypto/vault_format.rs`: `vault.akun` 184-byte binary header parser/serializer (`magic = b"AKUNv1\0\0"`, `version`, `flags` with bit 0 biometric wrap state, `salt`, `argon2_m_kib`, `argon2_t`, `argon2_p`, `wrapped_dek_nonce`, `wrapped_dek_passphrase_ct`, `sealed_pub`, `payload_nonce`), full-header AAD binding, fresh `payload_nonce` + full payload re-encryption whenever `header[0..184]` changes, 4 KiB padding/unpadding, atomic `.tmp` + `fsync` + `rename`.
  - `crypto/sealed_inbox.rs`: X25519 + HKDF-SHA256 + `XChaCha20-Poly1305` frame sealing/opening (`total_frame_len: u32 LE` excluding the 4-byte prefix; `sync_all()` on every append; `256 KiB` per-frame cap -> `PAYLOAD_TOO_LARGE`; `512` frames / `4 MiB` total queue bounds -> `SEALED_INBOX_FULL`; partial trailing EOF frame recovery discarding truncated tail with `partial_trailing_frame_discarded` warning).
  - `model/`: Strongly typed entities (`Record`, `Credential`, `EsimRecord`, `VpnProxyRecord`, `SubscriptionRecord`, `ReminderPolicy`, `SyncConflict`, `AuditEntry`).
  - `vault/schema.rs`: Complete DDL (`vault_meta`, `records`, `credentials` with nullable `password_secret`, `esim_records` / `vpn_proxy_records` / `subscriptions` storing `expiry_local_date TEXT` alongside `expires_at_utc`, `subscriptions.plan_duration_months`, `reminder_policies`, `sync_conflicts`, `sync_idempotency_log` with `result_record_id TEXT NULLABLE`, `audit_log`), partial unique index `idx_records_unique_active_key` restricted to `('credential', 'esim')`, non-unique `idx_records_canonical_key`.
  - `vault/session.rs`: `:memory:` open + `sqlite3_deserialize` (`FREEONCLOSE | RESIZEABLE`) + immediate `PRAGMA foreign_keys = ON;`, CRUD operations, crash-safe `sealed_inbox.akun` ingestion (`vault.akun` atomic rename **before** inbox truncate), bounded pruning (`audit_log <= 500` rows / 90d, `sync_idempotency_log <= 1000` rows / 30d, resolved `sync_conflicts <= 200` rows / 30d), passphrase change preserving `DEK` with fresh `payload_nonce`.
- **Objective Exit Criteria:**
  1. `cargo test -p akun-core` passes 100% of crypto, tamper-rejection (bit-flip in binary header AAD and ciphertext), wrong-passphrase, `Zeroizing` drop, and atomic persistence tests.
  2. Foreign-key tests prove `by.U` eSIM -> Gmail `credential` and `Ghost VPN` -> Gmail `credential` linkage (`ON DELETE SET NULL` on credential deletion, `ON DELETE CASCADE` on `records` deletion).
  3. Crash-simulation test verifies that interrupting between `vault.akun` commit and `sealed_inbox.akun` truncation never loses data and replays idempotently on subsequent unlock.
  4. Pruning tests verify `audit_log`, `sync_idempotency_log`, and resolved `sync_conflicts` stay strictly within caps when seeded past limits.

---

### Milestone `M2` — `akun-core` Expiry Engine & Sync / Dedup Engine

- **Goal:** Implement deterministic calendar-day expiry math, reminder manifest reconciliation, canonical identity key generation, safe non-destructive merge, conflict queueing, and JSON-RPC/MCP dispatch inside `akun-core`.
- **Rust Crates:** Uses `M1` crates + `chrono` (`default-features = false`, `features = ["alloc"]`, or `time` with `alloc` — zero timezone DB bloat by accepting explicit local ISO date / offset minutes from host/Android) + `proptest` (`[dev-dependencies]` for property-based testing).
- **Owned Modules (`rust/akun-core/src/`):**
  - `expiry/calendar.rs`: UTC epoch ms + `expiry_local_date` (`YYYY-MM-DD`) storage (preventing `TIMEZONE_CHANGED` 1-day drift), month clamping (`Jan 31 + 1m -> Feb 28/29`), `days_remaining = (expiry_local - today_local).num_days()` using injected `localDateIso` + `localOffsetMinutes`, state classification (`Active`, `Approaching`, `ExpiringToday`, `Expired`).
  - `expiry/policy.rs`: Tier evaluation (`[30, 7, 3, 1, 0]` default + optional `-1` overdue + per-record `lead_days_json`), `Renew`, `Snooze`, `Dismiss` state transitions.
  - `expiry/manifest.rs`: Non-secret `reminder_manifest.json` (`generation: u64`, `items[].tier_days: i32`) generator, stateless `evaluate_locked_manifest()` returning `{ triggers_to_fire, updated_manifest_json, next_alarm_utc_ms }` (so Kotlin never duplicates expiry math), and `reconcile_manifest()` importer syncing locked-mode `last_notified_tier_days` and `last_notified_local_date` back into `reminder_policies`.
  - `sync/canonical.rs`: Deterministic `canonical_key` builder (`cred|<norm_domain_or_service>|<norm_email>` normalizing `www.`/`accounts.` + aliasing `google`/`google.com`/`accounts.google.com`/`gmail.com` -> `gmail.com` for `@gmail.com` and deriving empty `service_domain` from email host; `esim|<e164>`; `vpn|<norm_provider>|<norm_linked_or_title>`; `sub|<norm_vendor>|<norm_linked_or_title>`; `note` non-unique), explicit `BLAKE3` domain tags (`cred_v1`, `esim_v1`, `vpn_v1`, `sub_v1`, `note_v1`) for normalized `content_hash`.
  - `sync/dedup.rs`: 3-way classification (`unchanged` vs Safe Non-Destructive Merge on `NULL`/empty fields such as `link_esim` stub completion vs `conflict_queued` on non-empty divergence without matching `base_revision`; `(canonical_key, started_at_utc)` lookup for `vpn_proxy`/`subscription` when `record_id` omitted), `sync_idempotency_log` replay (including `batch_idempotency_key` with `result_record_id = NULL`).
  - `sync/rpc.rs`: JSON-RPC 2.0 router for all 9 MCP methods (`vault_status`, `upsert_credential`, `link_esim`, `upsert_subscription`, `upsert_note`, `list_records`, `get_record`, `list_expiring`, `batch_sync`), `Allow Secret Read` gating via `bridgeContextJson` when unlocked, `LOCKED_READ_DENIED` + `SEALED_QUEUED` routing when locked, HMAC-SHA256 + 300s timestamp window + `AdvanceNonceFloor` (`max(stored_floor, now_utc_sec - 30)` 30s clock-skew grace on bridge restart) + 1,024-entry nonce replay cache (`BRIDGE_NONCE_REPLAYED`) + revocation (`BRIDGE_PEER_REVOKED`) + rate-limit state machine (`BRIDGE_RATE_LIMITED`: 20 req/s, 5 consecutive auth failures -> 60s backoff).
- **Objective Exit Criteria:**
  1. Property & boundary unit tests pass for leap years (`2024-02-29`, `2025-02-28`, `2100-02-28`), negative `days_remaining`, `Renew` from expired vs active states, and `Snooze`/`Dismiss` suppression.
  2. `link_esim` auto-stubs a `credential` with `password_secret = NULL` when the Gmail record does not yet exist, and a later `upsert_credential` with the password executes Safe Non-Destructive Merge (`merged`) without creating duplicates or conflicts.
  3. Multiple `vpn_proxy` records for the same provider + Gmail account (e.g., two active/historical plans) coexist cleanly without triggering `credential`/`esim` unique-index collisions.
  4. Locked `batch_sync` returns `sealed_queued`, rejects `list_records`/`get_record`/`list_expiring` with `LOCKED_READ_DENIED`, and enforces HMAC, replay nonce, revoked peer, and rate-limit rules.

---

### Milestone `M3` — `akun-ffi` JNI Bridge, Keystore Integration & Footprint Baseline

- **Goal:** Expose the exact coarse-grained JNI ABI from `akun-ffi`, implement Android Keystore biometric & bridge-peer wrapping, wrap short-lived secrets in `SecretBuffer`, and lock the native footprint baseline.
- **Rust Crates (`rust/akun-ffi/Cargo.toml`):**
  - `akun-core` (workspace path)
  - `jni` (`default-features = false`)
  - `serde_json`, `zeroize`
- **Android Dependencies:**
  - `androidx.biometric:biometric` (for `BiometricManager` / `BiometricPrompt.CryptoObject` integration in `M3`/`M4` tests)
- **Owned Modules:**
  - `rust/akun-ffi/src/lib.rs`: Single global lock `static CORE_STATE: Mutex<CoreState>` owning `Option<ActiveSession>`, `ReplayNonceCache`, `RateLimiter`, and `sealed_inbox.akun` file I/O (eliminating handle-vs-locked TOCTOU and concurrent append races), panic-safe `catch_unwind`/abort-safe error envelope mapper (`{ "ok": true|false, ... }` or binary secret tag `[0x00][bytes]` vs `[0x01][UTF-8 error JSON]`), and the exact **21 logical ABI entrypoints (22 native JNI functions)** matching [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md) § 4.1:
    - `#1` `nativeInitEnv(vaultDir)` (no `deviceId`; returns `{ vault_exists, sealed_pub_b64, pending_sealed_count }`), `#2` `nativeVaultExists(vaultDir)`, `#3` `nativeCreateVault(vaultDir, passphraseBytes, nowUtcMs, localOffsetMinutes)`, `#4` `nativeUnlockWithPassphrase(vaultDir, passphraseBytes, nowUtcMs, localOffsetMinutes)`, `#5` `nativeUnlockWithDek(vaultDir, dekBytes, nowUtcMs, localOffsetMinutes)`, `#6` `nativeExportDekForBio(handle)` (returns binary envelope `[0x00][32-byte DEK]` wrapped directly in `SecretBuffer` vs `[0x01][UTF-8 error JSON]`, never `String`), `#7` `nativeChangePassphrase`, `#8` `nativeLock`, `#9` `nativeLock`, `#10` `nativeQueryRecords(handle, filterJson)` (with `limit`/`offset`), `#11` `nativeGetRecordDetail`, `#12` `nativeRevealSecret(handle, recordId, fieldName)` (`"password_secret" | "totp_secret" | "config_secret"`, binary envelope `[0x00][UTF-8 secret bytes]` wrapped in `SecretBuffer` vs `[0x01][UTF-8 error JSON]`, never `String`), `#13` `nativeUpsertRecord(handle, recordJson, nowUtcMs, localOffsetMinutes)`, `#14` `nativeDeleteRecord`, `#15` `nativeEvaluateExpiryQueue(handle, localDateIso, localOffsetMinutes, nowUtcMs)`, `#16` `nativeAckExpiryReminder(handle, recordId, actionJson, localDateIso, localOffsetMinutes, nowUtcMs)`, `#17` `nativeReconcileManifest`, `#18` `nativeHandleBridgeRpc(vaultDir, rpcRequestJson, bridgeContextJson)` (inspects `CORE_STATE` under `Mutex`; receives `decrypted_peers_json`, `allow_secret_read_active`, `allow_secret_read_ttl_sec`, `now_utc_ms`, `local_date_iso`, `local_offset_minutes`), `#19` `nativeManageBridgePeers(currentPeersJson, actionJson)` (`Pair`/`Revoke`/`List`/`AdvanceNonceFloor { now_utc_sec }`, works locked or unlocked, returns `{ updated_peers_json, result }`), `#20` paired `nativeDrainConflicts` & `nativeResolveConflict`, `#21` `nativeSweepReminders(manifestJson, localDateIso, localOffsetMinutes, nowUtcMs)`.
  - `android/app/src/main/kotlin/id/pribadi/akun/core/AkunNative.kt`: `external fun` declarations for all 21 logical entrypoints (22 native JNI functions) + `ByteArray` zeroing `finally` helpers (`VaultRepository.kt` with `Mutex` + `generation` check for `reminder_manifest.json`).
  - `android/app/src/main/kotlin/id/pribadi/akun/core/SecretBuffer.kt`: `AutoCloseable` wrapper parsing binary secret envelope `[0x00][bytes]` directly into mutable `ByteArray` (never creating a JVM `String`) and zeroing contents on `close()`.
  - `android/app/src/main/kotlin/id/pribadi/akun/security/KeystoreBioManager.kt`:
    - Biometric Keystore alias `akun_bio_key` with explicit API split (`API 30+` `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` vs `API 26–29` `setUserAuthenticationValidityDurationSeconds(-1)`), `setInvalidatedByBiometricEnrollment(true)`, StrongBox attempt (`API 28+`) catching `StrongBoxUnavailableException`, `ProviderException`, and `KeyStoreException` for TEE fallback, `BiometricManager.canAuthenticate(BIOMETRIC_STRONG) == BIOMETRIC_SUCCESS` gate, `PromptInfo.setNegativeButtonText(...)`, and `KeyPermanentlyInvalidatedException` cleanup of alias + `bio_key_wrap.bin`.
  - `android/app/src/main/kotlin/id/pribadi/akun/security/KeystoreBridgeManager.kt`:
    - Non-auth-gated Bridge Keystore alias `akun_bridge_peers_key` (`AES/GCM/NoPadding`) decrypting/encrypting `bridge_peers.bin` atomically (`.tmp` + `fsync` + `rename`) around `nativeManageBridgePeers` and `nativeHandleBridgeRpc` (available in `M3`/`M6`).
- **Objective Exit Criteria:**
  1. Release `libakun_core.so` (`arm64-v8a`) measures **<= 2.0 MB**.
  2. Instrumented / JNI test verifies passphrase `ByteArray` is zeroed (`0x00`) immediately after `nativeCreateVault` and `nativeUnlockWithPassphrase`, and `SecretBuffer.close()` zeroes revealed password bytes.
  3. Calling `nativeQueryRecords` / `nativeRevealSecret` with handle `0` or invalidated handle returns structured `{ "ok": false, "error": { "code": "VAULT_LOCKED", ... } }` without JVM crash.
  4. `nativeChangePassphrase` preserves `DEK` so `nativeUnlockWithDek` using the existing `bio_key_wrap.bin` continues to succeed.

---

### Milestone `M4` — Minimalist iOS-Style Android UI & Hallmark Anti-Slop Compliance

- **Goal:** Build all 7 screens/sheets in lightweight native Android Views + ViewBinding, implementing the combined **Hallmark v2.0.0** Anti-Slop Floor + **Apple Design Skill (`dickwu/apple-design-skill`)** Apple HIG specification (`17sp` body, Large Title collapse, `14dp` inset grouped lists with disclosure chevrons, sheet grabbers + `Cancel`/`Save`, filled active tab icons + urgent/conflict badges, system-respecting haptics, TalkBack-safe Undo bar), security window/clipboard hardening, and passing both the Android-native Anti-Slop audit and Apple HIG 5-lens review.
- **Android Dependencies:**
  - `androidx.core:core-ktx`, `androidx.activity:activity-ktx`, `androidx.fragment:fragment-ktx`, `androidx.recyclerview:recyclerview`, `androidx.biometric:biometric`, `androidx.work:work-runtime-ktx` (wired here for `ClipboardGuard` best-effort background clear so `M4` compiles standalone), `androidx.lifecycle:lifecycle-runtime-ktx`, `androidx.lifecycle:lifecycle-process`, `androidx.dynamicanimation:dynamicanimation`.
  - **Zero** `com.google.android.material`, **zero** Jetpack Compose, **zero** `ConstraintLayout` (use `LinearLayout` with `layout_weight="1"` and `FrameLayout`).
- **Owned Modules (`android/app/src/main/`):**
  - `res/values/tokens.xml` (`colors.xml`) & `res/values-night/tokens.xml` (`colors.xml`): Exact sRGB hex translations of the locked OKLCH surface ladder (`paper`, `paper_2`, `paper_3`, `ink`, `ink_2`, `muted`, `rule`, `accent` at `oklch(50.5% 0.170 245)`, `accent_ink`, `status_ok`, `status_warn` at `oklch(51% 0.155 68)`, `status_urgent`, `focus_ring`) — zero `#000000` / `#FFFFFF`, all pairs `>= 4.5:1` / `>= 3:1` including on `paper_3`.
  - `res/values/styles.xml` & `res/drawable/*.xml`: 1dp hairline containers, 1.5dp uniform-stroke vector icons, focus-ring selectors (`>= 3:1` contrast), `36–40dp` visual controls with `>= 48dp` touch targets (`TouchDelegate` / outer padding), `tnum` text styles, sentence-case untracked headers.
  - `kotlin/id/pribadi/akun/ui/`:
    1. `LockScreenView` / `MainActivity`: Passphrase input (constant border, `minHeight` 1-line error reserve, `>= 48dp` reveal toggle), `BiometricPrompt` trigger (shown only when `BiometricManager.canAuthenticate(BIOMETRIC_STRONG) == BIOMETRIC_SUCCESS`, with `setNegativeButtonText`), `KeyPermanentlyInvalidatedException` inline recovery prompt, pending sealed-inbox banner (`count > 0` only).
    2. `VaultHomeFragment` / `LedgerAdapter`: Search bar + segmented filter (`All`, `Credentials`, `eSIM`, `VPN/Proxy`, `Notes`), conditional Expiring Soon Strip (`"Ghost VPN expires in 3d"` + `Review`), grouped ledger rows with inline linked indicators (separate clean lines, zero `A · B · C` chains), bottom navigation (`Vault`, `Expiring`, `Bridge`, `Settings`), 4 explicit data states (`Loading` skeleton, `Empty`, `Error`, `Full`).
    3. `RecordDetailSheet` / `RecordEditorView`: Masked secret fields, Copy chip (`EXTRA_IS_SENSITIVE` on API 33+ + `lastCopiedSha256` foreground/return auto-clear + `WorkManager` best-effort clear), `SecretBuffer` Reveal toggle, clickable Linked Records rows (`by.U` -> Gmail, Gmail -> linked eSIMs & VPNs), custom in-layout `UndoBarView` (5–10s inside `paper_2` + `rule`, zero Material `Snackbar`) for archive/delete.
    4. `LinkedAssetForms`: Dedicated eSIM (`by.U`, E.164, ICCID/EID, Gmail picker) and VPN/Proxy (`Ghost VPN`, Account picker, start date, duration preset `1m`/`3m`/`6m`/`1y` or explicit date, lead-time override) creation/edit sheets.
    5. `ExpiryQueueFragment`: Sorted urgency sections (`Expired`, `Today`, `<= 7 days`, `<= 30 days`, `Later`) with `tnum` `days_remaining`, wrapped/2-row action strip (or `Renew` + `Actions` overflow) keeping `Renew`/`Snooze`/`Dismiss` clean at `320dp` + `fontScale = 1.3f` with `>= 48dp` touch targets.
    6. `BridgeConflictSheet`: Bridge toggle + status (`Off` / `Listening on ADB` / `Paired Session Active`), persistent in-app `Stop Bridge` banner when `POST_NOTIFICATIONS` is denied, `Pair PC` / `Revoke`, `Allow Secret Read` (default OFF, 5m auto-expiry), field-level conflict diff (`Keep Local`, `Accept Incoming`, `Merge`).
    7. `SettingsFragment`: Auto-lock timeout, Biometric enrollment toggle, Clipboard auto-clear timer, `FLAG_SECURE` toggle (default ON), Reminder lead-times & lockscreen privacy toggle (default ON), Notification permission shortcut, Encrypted backup export (`ACTION_CREATE_DOCUMENT`), Change Master Passphrase, Wipe Vault (explicit destructive confirmation).
  - `kotlin/id/pribadi/akun/security/`: `ClipboardGuard.kt` (dual-strategy `EXTRA_IS_SENSITIVE` + `lastCopiedSha256` + `ProcessLifecycleOwner` / `onWindowFocusChanged` + `WorkManager` fallback), `AkunApp.kt` (auto-lock lifecycle + `System.loadLibrary("akun_core")`), `WindowSecurity.kt` (`FLAG_SECURE`).
- **Objective Exit Criteria:**
  1. All 7 screens/sheets render cleanly in Light and Dark modes with all 4 data-region states (`Loading`, `Empty`, `Error`, `Full`) and all 8 control states exercised.
  2. Android-native Hallmark Anti-Slop automated checks (§ 3.4) report **0 violations** (no `#000000`/`#FFFFFF`, no `textAllCaps="true"`, no card-in-card nesting, `tnum` verified on numeric/expiry TextViews, `>= 48dp` hit targets, zero overflow at `320dp` width + `fontScale = 1.3x`).
  3. `FLAG_SECURE` is verified active on all vault windows when enabled; background auto-lock transitions cleanly to Lock screen and calls `nativeLock`.

---

### Milestone `M5` — Android Expiry Scheduling, Receivers & Privacy-Preserving Notifications

- **Goal:** Wire deterministic background expiry evaluation, `WorkManager` + `AlarmManager` scheduling, system broadcast recovery, contextual `POST_NOTIFICATIONS` onboarding, and locked-state `reminder_manifest.json` deduplication.
- **Android Dependencies:**
  - `androidx.work:work-runtime-ktx` (already declared in `M4`; extended here for periodic expiry worker scheduling)
- **Owned Modules (`android/app/src/main/`):**
  - `kotlin/id/pribadi/akun/reminder/ExpiryScheduler.kt`:
    - `WorkManager` `PeriodicWorkRequest` (24h, `ExistingPeriodicWorkPolicy.UPDATE`) + `AlarmManager.setAndAllowWhileIdle` fallback.
    - Optional API 31–35 precision upgrade: check `canScheduleExactAlarms()`, wrap `setExactAndAllowWhileIdle` in `try/catch SecurityException` falling back to `setAndAllowWhileIdle`.
    - Deterministic per-record `PendingIntent` updates/cancellations on Renew/Snooze/Dismiss/Delete.
  - `kotlin/id/pribadi/akun/reminder/ExpiryWorker.kt` & `ExpiryAlarmReceiver.kt`:
    - If unlocked: calls `nativeEvaluateExpiryQueue(handle, localDateIso, localOffsetMinutes, nowUtcMs)` + writes `reminder_manifest.json` atomically under in-process Kotlin `Mutex` + `generation` check.
    - If locked: reads `reminder_manifest.json` and invokes `AkunNative.nativeSweepReminders(vaultDir, localDateIso, localOffsetMinutes, nowUtcMs)` (zero duplicated expiry math in Kotlin), posts privacy-redacted notifications (`VISIBILITY_PRIVATE`, zero provider/account names) for `triggers_to_fire`, schedules `next_alarm_utc_ms`, and atomically writes `updated_manifest_json` (`.tmp` + `sync_all()` + `rename`) under the `Mutex` + `generation` check.
    - On next unlock: `VaultRepository` calls `nativeReconcileManifest`.
  - `kotlin/id/pribadi/akun/reminder/SystemRescheduleReceiver.kt`: Handles `BOOT_COMPLETED`, `ACTION_TIME_CHANGED`, `TIMEZONE_CHANGED`, `MY_PACKAGE_REPLACED`, and `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` inside `onReceive()` using `goAsync()` (or direct synchronous `AlarmManager` scheduling + `WorkManager.enqueueUniquePeriodicWork`), routing locked manifest evaluation through `nativeSweepReminders`.
  - `kotlin/id/pribadi/akun/reminder/NotificationPrivacy.kt`: Channels `akun_expiry_urgent` (High) & `akun_expiry_upcoming` (Default), contextual `POST_NOTIFICATIONS` prompt + non-blocking Settings/Expiry banner when denied, deep-link tap -> Lock -> Expiry Queue.
- **Objective Exit Criteria:**
  1. `TestListenableWorkerBuilder` tests verify locked-mode evaluation calls `nativeSweepReminders`, atomically updates `reminder_manifest.json` (`generation` incremented under `Mutex`), and suppresses duplicate alerts on repeated worker runs, simulated `BOOT_COMPLETED`, and `TIMEZONE_CHANGED`.
  2. Notification payload inspection in locked state confirms zero secret/provider/email text appears on lockscreen (`VISIBILITY_PRIVATE`).
  3. Unlocking after a locked notification calls `nativeReconcileManifest` and marks the tier notified in SQLite `reminder_policies`.
  4. `POST_NOTIFICATIONS` is never requested on cold launch prior to user intent; denying it renders the inline banner without crashing or blocking the in-app Expiry Queue.

---

### Milestone `M6` — Local PC–Android ADB/MCP Bridge & End-to-End Integration

- **Goal:** Implement the on-device `AkunBridgeService` + `LocalServerSocket`, pairing/revocation UX, cross-platform `akun-mcp` stdio server, and full E2E sync verification (unlocked + locked sealed inbox + conflict approval).
- **Rust Crates (`rust/akun-mcp/Cargo.toml`):**
  - `akun-core` (shared protocol types & HMAC signing helpers)
  - `serde`, `serde_json`, `hmac`, `sha2`, `rand_core`, `hex` (or minimal `base64`/`hex` helper)
  - Pure `std::io` (`stdin`/`stdout` MCP framing) + `std::net::TcpStream` (`127.0.0.1:18492` -> `adb forward` TCP tunnel). **Zero heavy async runtime** (`tokio` excluded to keep `akun-mcp` tiny and fast).
- **Android Components (`android/app/src/main/kotlin/id/pribadi/akun/bridge/` & `security/`):**
  - `AkunBridgeService.kt`: Foreground Service (`START_NOT_STICKY`, `android:foregroundServiceType="dataSync"`, `FOREGROUND_SERVICE_DATA_SYNC`, started via `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)`), ongoing notification with `Stop Bridge` action (and in-app persistent `Stop Bridge` banner when `POST_NOTIFICATIONS` is denied), 30-minute idle timer, mandatory Android 15 `override fun onTimeout(startId: Int, fgsType: Int)` + `onDestroy()` explicitly calling `localServerSocket.close()` to unblock `accept()` and `stopSelf()`.
  - `LocalRpcServer.kt`: `android.net.LocalServerSocket("akun_bridge_v1")` accept loop, HTTP/1.1 `POST /rpc` parser (`<= 1 MiB` body -> `413` / `PAYLOAD_TOO_LARGE`, 5 s read timeout), extracts `X-Akun-Client-Id`, `X-Akun-Timestamp`, `X-Akun-Nonce`, `X-Akun-Signature` plus Keystore-decrypted `bridge_peers.bin` (`KeystoreBridgeManager.kt`), `allow_secret_read_active`, `allow_secret_read_ttl_sec`, `now_utc_ms`, `local_date_iso`, and `local_offset_minutes` into `bridgeContextJson`, invokes `AkunNative.nativeHandleBridgeRpc(vaultDir, body, bridgeContextJson)`, returns JSON-RPC 2.0 response.
  - `BridgeController.kt`: Uses `KeystoreBridgeManager.kt` (`akun_bridge_peers_key`) + `nativeManageBridgePeers` for Pairing code / QR (`Pair`), `Revoke`, `List`, and `AdvanceNonceFloor` on service start (30s clock-skew grace); manages `Allow Secret Read` 5-minute countdown toggle (auto-resets on lock) and conflict badge + Conflict Approval Sheet wiring.
- **Owned Rust Files (`rust/akun-mcp/src/`):**
  - `main.rs` (CLI `--port 18492`, `--config <path>` for `client_id` + `hmac_secret`), `tools.rs` (MCP `initialize`, `tools/list`, `tools/call` for all 9 tools), `bridge_client.rs` (HTTP/1.1 `POST /rpc` over `TcpStream` with HMAC-SHA256 signing and actionable `BRIDGE_OFFLINE` diagnostics).
- **Objective Exit Criteria:**
  1. `cargo build --release -p akun-mcp` compiles cleanly on Windows/macOS/Linux host and passes unit + loopback mock-socket tests.
  2. Live E2E test over `adb forward tcp:18492 localabstract:akun_bridge_v1` completes unlocked `batch_sync` (create, noop, `link_esim` stub + later merge, conflict -> UI resolution, `Allow Secret Read` gating) and locked `batch_sync` (`sealed_queued`, zero reads, crash-safe unlock ingestion).
  3. Android 15 `onTimeout()` test/simulation cleanly calls `localServerSocket.close()` (unblocking `accept()`) and stops `AkunBridgeService` (`START_NOT_STICKY`) without `ForegroundServiceDidNotStopInTimeException`; denying `POST_NOTIFICATIONS` displays the persistent in-app `Stop Bridge` banner.
  4. Final footprint benchmark gate (§ 3.6) passes on release `arm64-v8a` APK.

---

## 3. Concrete Verification & Test Scenarios Matrix

Every verification test below has an explicit precondition, deterministic steps, and an objective pass/fail assertion for execution during `M1`–`M6`.

### 3.1 Rust Unit & Property Tests (`cargo test --workspace`)

| Test ID | Category | Preconditions | Execution Steps | Objective Pass/Fail Assertion |
| :--- | :--- | :--- | :--- | :--- |
| **UT-CRY-01** | Crypto Roundtrip & Header AAD Tamper | Fresh temp dir; `akun-core` built on host | Create vault with passphrase `P1`; serialize `:memory:` DB to `vault.akun`; unlock with `P1`; flip 1 bit in `vault.akun` byte `10` (header `flags`) and retry unlock; flip 1 bit in ciphertext body and retry unlock | Valid unlock succeeds with matching rows; both header-AAD flip and ciphertext flip return `Err(AkunError::HeaderCorruptOrTampered)` (`HEADER_CORRUPT_OR_TAMPERED`) |
| **UT-CRY-02** | Wrong Passphrase & Argon2id Timing | `vault.akun` initialized with `m=65536, t=3, p=2` | Attempt unlock with `P_wrong`; measure Argon2id derivation duration on target ARM64 device/benchmark harness | Returns `Err(AkunError::InvalidPassphrase)` (`INVALID_PASSPHRASE`) with zero leaked plaintext; derivation latency stays `<= 450 ms` on mid-range ARM64 |
| **UT-CRY-03** | Passphrase Re-Wrap Preserves DEK | Vault created with `P1`; `DEK` exported for biometric wrap (`dek_before`) | Call `change_passphrase(P1, P2)`; lock vault; unlock with `P2`; also unlock with `dek_before` via `unlock_with_dek` | `P1` fails after change; `P2` succeeds; `dek_before` succeeds (`bio_key_wrap.bin` remains valid) |
| **UT-CRY-04** | Memory Zeroization (`Zeroizing`) | `akun-core` test module with explicit byte inspection | Allocate passphrase/DEK inside `Zeroizing<[u8; 32]>`, run `zeroize()`, inspect backing buffer before drop; test `SealedFrame` ephemeral secret zeroize | All bytes in zeroized buffers equal `0x00` |
| **UT-REL-01** | `by.U` eSIM & `Ghost VPN` FK Links + Cascade | Unlocked `:memory:` DB (`PRAGMA foreign_keys = ON`) | Insert Gmail `credential` (`id=G1`); insert `by.U` `esim_records` (`linked_account_id=G1`); insert `Ghost VPN` `vpn_proxy_records` (`linked_account_id=G1`, `3 months`); query joined view; delete `G1` | Joined queries return `G1` email for both `by.U` and `Ghost VPN`; deleting `G1` cascades `credentials` row and sets `linked_account_id = NULL` on `esim_records` and `vpn_proxy_records` without FK errors |
| **UT-REL-02** | Bounded Pruning Caps | Unlocked DB seeded with 650 `audit_log` rows, 1,200 `sync_idempotency_log` rows, and 250 resolved `sync_conflicts` | Trigger vault save / maintenance pruning pass | `COUNT(audit_log) <= 500`; `COUNT(sync_idempotency_log) <= 1000`; resolved `sync_conflicts <= 200`; `pending` conflicts untouched (`100%` preserved) |
| **UT-EXP-01** | Calendar Month Clamping & Leap Years | Fixed test dates in `akun-core` | Compute `expires_at` for: `2024-01-31 + 1m` (leap year), `2025-01-31 + 1m` (non-leap), `2024-02-29 + 12m`; compute `days_remaining` for `expiry_local - today_local` across `+7`, `0`, `-3` | `2024-01-31 + 1m -> 2024-02-29`; `2025-01-31 + 1m -> 2025-02-28`; `2024-02-29 + 12m -> 2025-02-28`; `days_remaining` returns `7`, `0`, `-3` respectively |
| **UT-EXP-02** | Manifest Dedup & Reconciliation | `reminder_manifest.json` updated while locked (`tier_days=3`, `last_notified_local_date="2026-12-19"`) | Unlock vault; call `reconcile_manifest`; evaluate expiry queue on same local date | `reminder_policies.last_notified_tier_days == 3`; same-day re-evaluation emits `0` duplicate alerts for tier `3` |
| **UT-SYN-01** | Canonical Dedup, Stub Merge & Conflict Queue | Unlocked vault | 1) `link_esim` (`+628510001`, `by.U`, `user@gmail.com`) -> auto-stubs Gmail credential (`service_domain = "gmail.com"`, `password_secret = NULL`, `canonical_key = "cred\|gmail.com\|user@gmail.com"`). 2) `upsert_credential` (`gmail.com`, `user@gmail.com`, `password="Pass123!"`) without `base_revision`. 3) `upsert_credential` with `password="Other999"` without matching `base_revision`. 4) Retry step 3 with same `idempotency_key` | Step 1 creates `esim` + stub `credential`; Step 2 returns `merged` (`password_secret="Pass123!"`, total Gmail credentials == `1`); Step 3 returns `conflict_queued` leaving `"Pass123!"` intact; Step 4 returns identical `conflict_queued` result with `COUNT(sync_conflicts) == 1` |
| **UT-SYN-02** | Multi-Plan VPN Coexistence & Note Non-Uniqueness | Unlocked vault | Upsert two `Ghost VPN` plans linked to `user@gmail.com` with different `started_at_utc` (`plan A` and `plan B`, matched by `(canonical_key, started_at_utc)` when `record_id` omitted); upsert two notes titled `"Backup Codes"` with no `record_id` | Both `Ghost VPN` plans coexist (`COUNT == 2`); both notes persist without `UNIQUE` constraint errors |
| **UT-SYN-03** | Sealed Inbox Bounds, Partial Frame & Crash-Safe Replay | Locked vault (`sealed_pub` known) | Append `512` valid sealed frames (or exceed `4 MiB`); attempt frame `513` (expect `SEALED_INBOX_FULL`) and frame `> 256 KiB` (expect `PAYLOAD_TOO_LARGE`). Append a truncated trailing frame at EOF (`partial_trailing_frame`), simulate crash after `vault.akun` atomic write *before* `sealed_inbox.akun` truncate, and unlock again | Oversized frame returns `PAYLOAD_TOO_LARGE`; over-limit queue returns `SEALED_INBOX_FULL`; unlock discards truncated trailing frame with `partial_trailing_frame_discarded` warning, replays `sync_idempotency_log` post-crash, and results in exact `512` applied items with `0` duplicates |

---

### 3.2 FFI Integration & Memory Safety Tests (`M3`)

| Test ID | Category | Preconditions | Execution Steps | Objective Pass/Fail Assertion |
| :--- | :--- | :--- | :--- | :--- |
| **FFI-01** | Passphrase `ByteArray` Zeroization | Android instrumented / JVM-JNI harness | Pass mutable `byteArrayOf(...)` to `AkunNative.nativeUnlockWithPassphrase`; inspect the Kotlin `ByteArray` right after call returns (both success and failure paths) | Every byte in caller `ByteArray` is `0x00` on both `ok: true` and `ok: false` paths |
| **FFI-02** | `SecretBuffer` Binary Envelope Lifecycle | Unlocked vault with credential `C1` | Call `nativeRevealSecret(handle, C1, "password_secret")` -> assert leading tag byte `0x00` and wrap bytes directly in `SecretBuffer` (no JVM `String` allocation); verify non-empty bytes inside `use {}`; inspect backing array after `close()` | Binary envelope `[0x00][UTF-8 bytes]` decodes without allocating a `String`; backing `ByteArray` equals all `0x00` immediately upon `close()`; accessing closed `SecretBuffer` throws `IllegalStateException` |
| **FFI-03** | Panic-Free Error Envelope & Invalid Handle | Native library loaded | Call `nativeQueryRecords(0L, "{}")`, `nativeGetRecordDetail(999999L, "bad")`, `nativeRevealSecret(0L, C1, "password_secret")` (expect `[0x01][UTF-8 error JSON]`), and malformed JSON to `nativeUpsertRecord` | All calls return valid error envelopes (`{ "ok": false, "error": { "code": "...", "message": "...", "retryable": false } }` or `[0x01]` prefix for binary secret methods) with zero native aborts or JNI exceptions |
| **FFI-04** | Locked-Mode Bridge Read Denial via FFI | Vault locked (`CORE_STATE` has `None`); paired client unwrapped via `KeystoreBridgeManager` from `bridge_peers.bin` | Invoke `nativeHandleBridgeRpc(vaultDir, listRecordsRpc, validBridgeContextJson)` and `upsertCredentialRpc` | `list_records` returns `LOCKED_READ_DENIED` (`0` rows leaked); `upsert_credential` appends to `sealed_inbox.akun` under `CORE_STATE` `Mutex` and returns `sealed_queued` |

---

### 3.3 Android Instrumentation, Security & Scheduling Tests (`M4`–`M5`)

| Test ID | Category | Preconditions | Execution Steps | Objective Pass/Fail Assertion |
| :--- | :--- | :--- | :--- | :--- |
| **AND-SEC-01** | Biometric Keystore & `KeyPermanentlyInvalidatedException` Recovery | API 26–29 emulator + API 30+ emulator; `BIOMETRIC_STRONG` enrolled | Verify `BiometricManager.canAuthenticate(BIOMETRIC_STRONG) == BIOMETRIC_SUCCESS` gates `[Use biometrics]`; enroll biometric (`bio_key_wrap.bin` created); unlock via `BiometricPrompt` mock/test callback (`setNegativeButtonText` set); simulate `KeyPermanentlyInvalidatedException` on `Cipher.init` | Normal biometric unlock succeeds; StrongBox `KeyStoreException`/`StrongBoxUnavailableException` falls back to TEE; invalidated key deletes `akun_bio_key` + `bio_key_wrap.bin`, displays inline passphrase prompt without crash, and permits re-enrollment after passphrase unlock |
| **AND-SEC-02** | `FLAG_SECURE` & Background Auto-Lock | App unlocked; `FLAG_SECURE = true`; auto-lock = `30s` | Inspect `activity.window.attributes.flags`; background app (`ProcessLifecycleOwner` `ON_STOP`), advance clock `+31s`, foreground app | `WindowManager.LayoutParams.FLAG_SECURE` bit is set; foregrounding renders Lock Screen view and `VaultRepository.isUnlocked == false` |
| **AND-SEC-03** | Dual-Strategy Clipboard Privacy & Auto-Clear | API 33+ emulator; credential `C1` open; clipboard timeout `15s` | Tap Copy password -> inspect `ClipboardManager.primaryClipDescription.extras`; test two branches: (a) clipboard unchanged on foreground return / `WorkManager` clear after 15s -> cleared; (b) user copied `"external_text"` elsewhere -> `lastCopiedSha256` mismatch | `EXTRA_IS_SENSITIVE == true`; branch (a) clears clipboard (`""`/empty); branch (b) preserves `"external_text"` without overwriting user data |
| **AND-SCH-01** | `WorkManager` + `nativeSweepReminders` Privacy & Dedup | Vault locked; `reminder_manifest.json` (`generation = 1`) has 2 records (`tier_days=3`, `next_trigger_utc <= now`) | Run `ExpiryWorker` twice via `TestListenableWorkerBuilder`; verify manifest `Mutex` + `generation` increment + atomic `.tmp` + `sync_all()` + `rename` | Run 1 delegates evaluation to `nativeSweepReminders`, posts 1 grouped `VISIBILITY_PRIVATE` notification containing `"2 items"` and **zero** provider/email strings, and increments `generation` + `last_notified_local_date`; Run 2 posts `0` notifications |
| **AND-SCH-02** | `BOOT_COMPLETED`, `TIMEZONE_CHANGED`, `goAsync()` & `SCHEDULE_EXACT_ALARM` | Pending alarms in `reminder_manifest.json` | Broadcast simulated `BOOT_COMPLETED` and `TIMEZONE_CHANGED` to `SystemRescheduleReceiver` (`goAsync()`); simulate `SecurityException` on `setExactAndAllowWhileIdle`; assert `expiry_local_date` stays unchanged across timezone shift | `goAsync()` completes cleanly without ANR; receivers re-evaluate via `nativeSweepReminders`, re-register `WorkManager` + `AlarmManager.setAndAllowWhileIdle` without crash; exact-alarm `SecurityException` falls back cleanly; `expiry_local_date` never shifts by 1 day |
| **AND-SCH-03** | `POST_NOTIFICATIONS` Contextual Request & Denial UX | API 33+ fresh install | Launch app cold (Lock/Home) -> confirm permission prompt NOT fired; toggle reminders ON -> prompt appears; deny permission -> inspect Expiry Queue & Settings | Zero permission dialog on cold start; denial triggers non-blocking inline warning banner with Settings shortcut while Expiry Queue still displays urgency rows |

---

### 3.4 Android-Native Hallmark Anti-Slop Audit Protocol (`M4`)

> **Tooling Clarification:** Hallmark's web `scripts/sloplint.mjs` targets HTML/CSS/JSX and is **not** executed against Android XML/Kotlin. Instead, AKUN enforces every adapted Hallmark v2.0.0 Floor & App-Screen gate via the 4 automated native checks below:

| Gate Check ID | Hallmark Rule(s) Covered | Verification Mechanism | Objective Pass/Fail Criterion |
| :--- | :--- | :--- | :--- |
| **HMK-STATIC-01** | `7a`, `7b`, `48`, `2a`, `67`, `30a`, `19`, `63`, `38i` | Custom Gradle verification task (`verifyHallmarkTokens`) scanning `res/` & `kotlin/` + Android Lint custom rules | **0 occurrences** of `#000000`/`#FFFFFF` (or `#000`/`#fff`), **0** `android:textAllCaps="true"`, **0** hardcoded hex/font literals outside `tokens.xml`/`colors.xml`/`styles.xml`, **0** gradient drawables, **0** emoji codepoints in UI strings/drawables, **0** ` · ` middle-dot chains or em/en dashes (`—`/`–`) or Gate-19 AI-slop hype buzzwords (`seamless`, `robust`, `empower`, `unleash`, `supercharge`, `streamline`, `next-gen`, `"Oops"`) in `strings.xml` (**note:** literal `"unlock"` is excluded from the ban regex so vault Lock/Unlock UI copy passes) |
| **HMK-TYPE-02** | `64`, `F6`, `54` | Robolectric view-tree inspection across all 7 inflated screens | Every `days_remaining`, ISO date, record count, and port `TextView` asserts `fontFeatureSettings == "tnum"`; `Typeface.MONOSPACE` appears **only** on secret/ICCID/endpoint/RPC views; `letterSpacing <= 0.03f` on all headers/labels/chips |
| **HMK-LAYOUT-03** | `4`, `34`, `39a`, `39b`, `49a`, `50`, `73`, `33`, `40`, `41` | Robolectric + AccessibilityChecks (`Espresso` / `Robolectric` at `320dp` width, `fontScale = 1.3f`, and standard `360dp`) | **0** card-in-card nested bordered containers; **100%** of clickable views have `hitRect.width >= 48dp && hitRect.height >= 48dp` (via bounds or `TouchDelegate`); **0** clipped/horizontally overflowing text views at `320dp`/`1.3x` (explicitly verifying Screen 5 wrapped/2-row `Renew`/`Snooze`/`Dismiss` action strip); **0** wrapped button/bottom-nav labels; **100%** interactive icons have non-empty `contentDescription`; **>= 4.5:1** body/accent/warn contrast (including `akun_accent` and `akun_status_warn` on `akun_paper_3`) and **>= 3:1** focus-ring/icon/border contrast in both Light and Dark themes |
| **HMK-STATE-04** | `26b`, `27`, `70`, `F4`, `F14`, 4-state coverage | Robolectric state-matrix tests + Light/Dark visual snapshot diff | All 7 screens render `Loading`, `Empty`, `Error`, and `Full` states cleanly; password/input error line reserves `>= 1` line height (`no layout jump`); Dark mode renders **0dp** `elevation`/`shadow` on all containers; `ValueAnimator.setDurationScale(0f)` / animators disabled skips motion cleanly; <= 1 filled primary CTA visible per screen |

---

### 3.5 End-to-End PC–Android ADB/MCP Sync Tests (`M6`)

| Test ID | Category | Preconditions | Execution Steps | Objective Pass/Fail Assertion |
| :--- | :--- | :--- | :--- | :--- |
| **E2E-MCP-01** | Unlocked `batch_sync`, Stub Merge & Conflict Sheet | Emulator running AKUN unlocked; `Bridge Mode` ON; paired `client_id` + `hmac_secret`; `adb forward tcp:18492 localabstract:akun_bridge_v1`; `akun-mcp` started over stdio | 1) AI/MCP calls `batch_sync` with `[link_esim(by.U, +628510001, a@gmail.com), upsert_subscription(Ghost VPN, a@gmail.com, 3m)]`. 2) Call `upsert_credential(gmail.com, a@gmail.com, "Secret1")` (stub merge). 3) Call `upsert_credential(gmail.com, a@gmail.com, "Secret2")` (divergent). 4) User taps `Keep Local` in Conflict Approval Sheet. 5) Call `get_record(include_secrets=true)` with `Allow Secret Read` OFF, then ON | Step 1 returns `created` for all items; Step 2 returns `merged`; Step 3 returns `conflict_queued` and Android Bridge badge increments to `1`; Step 4 resolves conflict preserving `"Secret1"`; Step 5 returns `SECRET_READ_DISABLED` when OFF and `"Secret1"` only while ON (auto-expiring after 5m or lock) |
| **E2E-MCP-02** | Locked Sealed-Inbox Queue & Crash-Safe Unlock | Emulator running AKUN **locked**; `AkunBridgeService` ON; `adb forward` active | 1) Call `vault_status` -> check `locked: true`. 2) Call `list_records` -> expect denial. 3) Call `batch_sync` with 3 credentials + 1 `Ghost VPN` subscription. 4) Unlock vault on Android UI -> inspect Ledger & Expiry Queue | Step 1 shows `locked: true`, zero record data; Step 2 returns `LOCKED_READ_DENIED`; Step 3 returns `sealed_queued` for all 4 items; Step 4 ingests all 4 items atomically, deletes `sealed_inbox.akun` only after `vault.akun` commit, and schedules `Ghost VPN` expiry |
| **E2E-MCP-03** | Bridge Security, Revocation, Rate Limit, Payload Cap & FGS `onTimeout` | `AkunBridgeService` (`START_NOT_STICKY`) ON; `adb forward` active | 1) Send RPC with invalid HMAC 5 times -> send 6th valid request within 60s. 2) Send replayed `nonce` within 300s. 3) Revoke `client_id` in Android UI and retry RPC; also test oversized HTTP body (`> 1 MiB`) and restart bridge with `-10s` PC clock lag (`AdvanceNonceFloor`). 4) Trigger Android 15 `AkunBridgeService.onTimeout()` and test Bridge Mode with `POST_NOTIFICATIONS` denied | 1) 5 failures trigger `BRIDGE_RATE_LIMITED` backoff for 60s; 2) Replay returns `BRIDGE_NONCE_REPLAYED`; 3) Revoked client returns `BRIDGE_PEER_REVOKED`, `> 1 MiB` returns `PAYLOAD_TOO_LARGE`, and `-10s` clock lag succeeds within 30s grace; 4) `onTimeout()` calls `localServerSocket.close()` + `stopSelf()`, `akun-mcp` receives `BRIDGE_OFFLINE`, and denied `POST_NOTIFICATIONS` shows persistent in-app `Stop Bridge` banner |

---

### 3.6 Footprint & Performance Benchmark Gates (`M3` & `M6`)

All footprint gates are measured on the **release** `arm64-v8a` build (`R8` full mode, resource shrinking enabled, `opt-level = "z"`, `lto = "fat"`, `strip = "symbols"`):

| Metric | Target Threshold | Measurement Command / Method |
| :--- | :--- | :--- |
| Stripped `libakun_core.so` (`arm64-v8a`) | **<= 2.0 MB** | `stat` / `(Get-Item android/app/src/main/jniLibs/arm64-v8a/libakun_core.so).Length` |
| Release `arm64-v8a` APK size | **<= 4.0 MB** | `./gradlew :app:assembleRelease` + inspect `app-arm64-v8a-release.apk` byte size & `apkanalyzer apk summary` |
| Cold Start to Lock Screen Interactive | **<= 250 ms** (mid-range ARM64) | `adb shell am start -W -S id.pribadi.akun/.ui.MainActivity` (`TotalTime`, median of 5 cold starts) |
| Memory RSS (Locked Idle) | **<= 32 MB** | `adb shell dumpsys meminfo id.pribadi.akun` (`TOTAL RSS` after initial render + `GC`) |
| Memory RSS (Unlocked, 1,000 Records) | **<= 48 MB** | Seed 1,000 mixed records via `batch_sync`, unlock & scroll Ledger, measure `adb shell dumpsys meminfo id.pribadi.akun` (`TOTAL RSS`) |
| Host & Cross-Platform `akun-mcp` Binary | **<= 3.5 MB** | `cargo build --release -p akun-mcp` on Windows/macOS/Linux; inspect binary size + `cargo test -p akun-mcp` |

### 3.7 Current Automated Coverage

| Suite | Command | Covers |
| :--- | :--- | :--- |
| Rust core, FFI, PC client | `cargo test --workspace` in `rust/` | `UT-*`, `FFI-*`, and one regression test per defect from the 2026-12 audit (`regression_tests.rs`) |
| Android JVM (Robolectric, fake native core) | `gradlew :app:testDebugUnitTest` in `android/` | Hallmark checks, auto-lock, rotation, clipboard, editor payloads, notification privacy, one-time codes (RFC 6238 vectors), password generator, autofill field detection and picker, Indonesian texts |
| Static gates | `gradlew :app:verifyHallmarkTokens` | `HMK-STATIC-01`, forbidden dependencies |

There is no `androidTest` suite yet. Autofill inside real browsers and apps, `AND-SEC-*` biometric flows, StrongBox, OEM background limits, and the footprint gates on `arm64-v8a` hardware need a manual run on a device before a release.
