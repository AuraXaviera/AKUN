# AKUN — Personal Encrypted Vault & Subscription Tracker

**Status:** Active Architecture & Implementation Specification (Dual UI Governance: Hallmark v2.0.0 + `dickwu/apple-design-skill` Apple HIG)  
**Target Platform:** Android (`minSdk = 26`, `targetSdk = 35`) + Cross-Platform PC Bridge (`Windows` / `macOS` / `Linux`)  
**Implementation Track:** Milestones `M0`–`M6` ([05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md](05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md))

---

## 1. Project Overview

**AKUN** is a strictly offline-first, zero-cloud, ultra-lightweight personal encrypted vault and subscription tracker designed to store personal notes, credentials, linked eSIM records (e.g., `by.U` phone numbers linked to their Gmail accounts), and linked proxy/VPN plans (e.g., `Ghost VPN` linked to an account and expiration cycle).

AKUN separates its architecture into three focused components:
1. **Pure Rust Core (`akun-core` + thin `akun-ffi`):** Owns `Argon2id` + `XChaCha20-Poly1305` + `X25519` cryptography, `:memory:` `rusqlite` persistence, relational integrity (`PRAGMA foreign_keys = ON`), deterministic calendar-day expiry math, canonical deduplication, conflict queueing, and JSON-RPC 2.0 dispatch.
2. **Minimalist Native Android UI (`id.pribadi.akun`):** Built with lightweight Android Views + `ViewBinding` + `RecyclerView` + `SpringAnimation` (**zero** `com.google.android.material`, **zero** Jetpack Compose, **zero** JNA/UniFFI), following an authentic iOS-inspired grouped ledger aesthetic governed jointly by **Hallmark v2.0.0** anti-slop Floor and **Apple Design Skill (`dickwu/apple-design-skill`)** Apple HIG 5-lens review (17sp body legibility, Dynamic Type stacked fallback, inset grouped lists with disclosure chevrons, single-sheet grabber modality, filled tab icons, and tactile haptics).
3. **Local PC / AI Sync Bridge (`AkunBridgeService` + `akun-mcp`):** An explicit, user-toggled USB/ADB `localabstract` socket (`akun_bridge_v1`) paired with a cross-platform Rust MCP `stdio` server (`akun-mcp`) allowing local AI tools and PC scripts to auto-save credentials, eSIMs, VPNs, and notes—supporting both unlocked metadata/merge operations and locked-state `X25519` sealed-box queuing without cloud infrastructure.

---

## 2. Status, Build & Use

The Rust core, the PC client, and the Android app are implemented. Documents `01`–`06` remain the specification. Current test coverage and its gaps are listed in [05](05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md) section 3.7.

```powershell
# Run from the repository root.
# 1. Native libraries (needs the Android NDK and the two Rust Android targets)
./scripts/build-rust-android.ps1
# 2. App
cd android; ./gradlew :app:assembleRelease
# 3. PC client
cd ../rust; cargo build -p akun-mcp --release
```

**Release signing.** Create `android/keystore.properties` (ignored by git) with `storeFile` (relative to `android/`), `storePassword`, `keyAlias`, and `keyPassword`. Without it the APK is signed with the debug key, which is fine for testing only. Android does not update an app across signing keys: export a backup, uninstall, install the new build, then restore.

**Backup and restore.** `Settings > Export encrypted backup` writes `vault.akun`. To restore, choose `Restore from backup` on the first-run screen and enter the passphrase the backup was made with. Pairings and biometrics must be set up again.

**Passphrase.** New passphrases need at least 10 characters. There is no recovery if it is forgotten.

**Autofill.** `AkunAutofillService` only recognises login fields and offers one "Fill from AKUN" entry; it never reads the vault. `AutofillPickerActivity` unlocks the vault and returns the one login the user picks.

- A website counts as known only when the request comes from a listed browser (`SiteMatcher.BROWSERS`) on an HTTPS page. A saved domain matches itself and its subdomains. Android 8 does not report HTTPS, so nothing is matched there.
- Any other app could claim to show any website. Its login is never matched, and the user must confirm the choice. AKUN has no internet access, so it cannot check Digital Asset Links.
- Browsers are recognised by package name, not by signing certificate.
- Saving new logins from other apps is not supported. Chrome needs "Autofill using another service" turned on in its own settings.

**One-time codes.** `Totp` implements RFC 6238 in Kotlin (SHA-1, SHA-256, SHA-512; 6 to 8 digits) for Base32 keys and `otpauth://totp/` addresses. The code depends on the phone's clock.

**Languages.** English is in `res/values`, Indonesian in `res/values-in`. The Rust core reports errors in English, and `core/UserMessages.kt` words the ones a user can act on.

**Checks and releases.** GitHub Actions (`.github/workflows/ci.yml`) runs the Rust tests, Android tests, and lint, and keeps `akun-mcp.exe` as a build artifact. APKs are signed on the owner's PC only: run `scripts/verify-all.ps1`, then `scripts/package-release.ps1`, and attach the files in `dist/<version>/` to the release.

**PC client.** Pair with `akun-mcp pair "<uri>"`. `akun-mcp sync-csv <file>` imports browser and Bitwarden exports. Update the app and `akun-mcp` together, because bridge traffic is encrypted since envelope v2.

---

## 3. Glossary

| Term | Definition |
| :--- | :--- |
| **DEK (Data Encryption Key)** | Randomly generated 256-bit symmetric key (`OsRng`) used by `XChaCha20-Poly1305` to encrypt the serialized `:memory:` SQLite vault payload (`vault.akun`). Re-wrapping the *same* `DEK` during passphrase changes preserves existing biometric wrapping. |
| **KEK (Key Encryption Key)** | 256-bit key derived from the user's Master Passphrase/PIN via `Argon2id` (`m = 65536 KiB`, `t = 3`, `p = 2`, 32-byte salt) used solely to wrap and unwrap the `DEK` inside the `vault.akun` binary header. |
| **Sealed Inbox (`sealed_inbox.akun`)** | Bounded (`<= 256 KiB`/frame, `<= 512` frames or `4 MiB` total) append-only queue of `X25519` + `HKDF-SHA256` + `XChaCha20-Poly1305` frames encrypted to `sealed_pub` when PC/AI sync writes arrive while the Android vault is **locked**. Ingested crash-safely on the next user unlock. |
| **Canonical Key (`canonical_key`)** | Deterministic normalized lookup identifier (e.g., `cred\|<domain_or_service>\|<email>`, `esim\|<e164>`, `vpn\|<provider>\|<linked_or_title>`) used by `akun-core` for machine deduplication. Partial unique SQLite indexing is enforced strictly on active `credential` and `esim` rows, allowing multiple `vpn_proxy`/`subscription` plans and free-form `note` records to coexist cleanly. |
| **Hallmark Floor / App-Screen** | Adapted ruleset from Hallmark v2.0.0 (`SKILL.md`, `flow.md`, `craft.md`, `gates.md`, `dark-mode.md`, `interaction-and-states.md`) applied to native Android app screens—enforcing OKLCH-derived neutral/accent tokens (no `#000`/`#FFF`), `tnum` numerals, 1 containment layer, `>= 48dp` hit targets, 8 control states, 4 data-region states, and Android-native static/UI anti-slop checks. |
| **Bridge Mode (`AkunBridgeService`)** | User-activated Android `dataSync` Foreground Service hosting `LocalServerSocket("akun_bridge_v1")` for local USB/ADB `adb forward` connections. Enforces HMAC-SHA256 + replay-nonce + rate limiting, a 30-minute idle timer, Android 15 `onTimeout()` cleanup, and an `Allow Secret Read` toggle (default OFF). |
| **Reminder Manifest (`reminder_manifest.json`)** | Non-secret app-private JSON schedule & alert-deduplication file storing `generation`, `record_id`, `next_trigger_utc`, `tier_days`, `expiry_local_date`, `last_notified_tier_days`, and `last_notified_local_date`. Enables `WorkManager`/`AlarmManager` alerts while locked via `nativeSweepReminders` without exposing provider names/secrets or duplicating alerts across reboots/timezone shifts, reconciled on unlock via `nativeReconcileManifest`. |
| **`SecretBuffer`** | Short-lived Kotlin `AutoCloseable` wrapper around revealed secret bytes (`[0x00][bytes]` binary envelope from `nativeRevealSecret` / `nativeExportDekForBio`), avoiding JVM `String` heap allocation and explicitly zeroing contents (`Arrays.fill(..., 0)`) on `close()`, screen exit, or auto-lock. |
| **Safe Non-Destructive Merge** | Deterministic sync rule that populates only `NULL`/empty local fields (such as filling `password_secret` on an auto-stubbed Gmail credential created by `link_esim`) while queueing any conflicting non-empty field change into `sync_conflicts` rather than silently overwriting user data. |

---

## 4. System Architecture Summary

```text
+----------------------------------+        USB / adb forward tcp:18492         +---------------------------------------------+
| PC / AI Host (Win/macOS/Linux)   | <========================================> | Android App (id.pribadi.akun, minSdk 26/35) |
|  - AI Client / MCP Host          |        localabstract:akun_bridge_v1        |  - Views + ViewBinding (zero Material 3)    |
|  - akun-mcp (Rust stdio binary)  |                                            |  - AkunBridgeService (dataSync FGS)         |
|  - TcpStream + HMAC-SHA256       |                                            |  - WorkManager + AlarmManager + Receivers   |
+----------------------------------+                                            |  - KeystoreBioManager & KeystoreBridgeMgr   |
                                                                                +----------------------+----------------------+
                                                                                                       | 21 logical JNI entrypoints
                                                                                                       | (22 native JNI functions)
                                                                                                       v (ByteArray + JSON/bin tags)
                                                                                +---------------------------------------------+
                                                                                | Rust Core (akun-ffi -> libakun_core.so)     |
                                                                                |  - akun-core: model, crypto, :memory: SQLite|
                                                                                |    (rusqlite bundled+serialize, FK=ON),     |
                                                                                |    expiry math, canonical dedup, RPC router |
                                                                                +----------------------+----------------------+
                                                                                                       | App-private files
                                                                                                       v (allowBackup=false)
                                                                                [vault.akun | sealed_inbox.akun |
                                                                                 bio_key_wrap.bin | bridge_peers.bin |
                                                                                 reminder_manifest.json]
```

**Core Non-Negotiable Boundaries:**
- **Zero Cloud & Zero `INTERNET` Permission:** All persistence and PC/AI sync operate strictly locally. LAN Wi-Fi / mTLS / Noise-PSK transport is explicitly deferred past v1 (`M0`–`M6`).
- **In-Memory Plaintext Only While Unlocked:** SQLite operates exclusively in `:memory:` via `sqlite3_deserialize` / `sqlite3_serialize` with `PRAGMA foreign_keys = ON;` and zero unencrypted `.db`/WAL files on flash.
- **Minimal Footprint Targets (`arm64-v8a` Release):** Stripped `libakun_core.so <= 2.0 MB`, release APK `<= 4.0 MB`, cold start `<= 250 ms`, locked RSS `<= 32 MB`, unlocked RSS (1,000 records) `<= 48 MB`.

---

## 5. Document Index

| Document | Scope | Summary of Contents |
| :--- | :--- | :--- |
| [README.md](README.md) | Index & Governance | Project overview, status and build instructions, glossary, architecture summary, document index, R1–R5 traceability matrix |
| [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md) | R1 — Core/UI Boundary & Footprint | Rust workspace (`akun-core`, `akun-ffi`, `akun-mcp`), Android module layout, coarse-grained `jni` vs `UniFFI` rationale, Views vs Compose rationale, `rusqlite` `["bundled", "serialize"]` + amalgamation-safe `LIBSQLITE3_FLAGS` & forbidden `SQLITE_OMIT_*` exclusions, 21 logical entrypoints / 22 native JNI functions (`CORE_STATE: Mutex<CoreState>`), `SecretBuffer` binary envelope, footprint budget, `allowBackup="false"` manifest hardening |
| [02_UI_DESIGN_HALLMARK.md](02_UI_DESIGN_HALLMARK.md) | R1 — Minimalist iOS-Style Android UI | Hallmark v2.0.0 Floor & App-Screen adaptation, locked OKLCH-derived Light/Dark surface ladder (`paper`/`paper_2`/`paper_3`, zero `#000`/`#FFF`, zero dark-mode drop shadows), typography (`tnum`, untracked sentence case), 8 control states, 4 data-region states, `36–40dp` controls with `>= 48dp` hit targets, custom `UndoBarView` (zero Material `Snackbar`, zero `ConstraintLayout`), all 7 screen flows, Android-native Anti-Slop Gates |
| [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md) | R2 & R3 — Storage, Crypto & Expiry | Complete ER schema (`records`, `credentials` nullable secret, `esim_records`, `vpn_proxy_records`, `subscriptions`, `reminder_policies`, `sync_conflicts`, `sync_idempotency_log`, `audit_log` + pruning caps), `vault.akun` 184-byte binary header + AAD, `Argon2id` + `XChaCha20-Poly1305` + `X25519` `sealed_inbox.akun` + crash-safe unlock order, API 26–29/30+ Keystore + StrongBox fallback + `KeyPermanentlyInvalidatedException` recovery, dual-strategy clipboard/auto-lock/`FLAG_SECURE`, calendar-day expiry math, `WorkManager`/`AlarmManager`/`POST_NOTIFICATIONS`/Boot/Timezone receivers & `reminder_manifest.json` dedup |
| [04_PC_AI_SYNC_BRIDGE.md](04_PC_AI_SYNC_BRIDGE.md) | R4 — PC–Android & AI Bridge | `AkunBridgeService` (`dataSync` FGS + Android 15 `onTimeout`), Kotlin `LocalServerSocket("akun_bridge_v1")` -> `nativeHandleBridgeRpc`, `adb forward`, cross-platform `akun-mcp` stdio server, Keystore-protected `bridge_peers.bin` + HMAC-SHA256 + nonce cache + rate limiting, Unlocked (`Allow Secret Read` toggle) vs Locked (`LOCKED_READ_DENIED` + `SEALED_QUEUED`) state matrix, deterministic `canonical_key` dedup + Safe Non-Destructive Merge + conflict queue, all 9 MCP tool schemas |
| [05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md](05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md) | R5 — Milestones & Verification Plan | Milestones `M0`–`M6` (exact crates, dependencies, owned files, exit criteria), Rust unit/property tests, FFI zeroize/boundary tests, Android UI/biometric/clipboard/`WorkManager`/Boot instrumentation tests, Android-native Hallmark anti-slop audit protocol, E2E ADB/MCP sync tests, footprint & performance benchmark gates |

---

## 6. R1–R5 Requirements & Rubric Traceability Matrix

Every requirement (`R1`–`R5`) from `ORIGINAL_REQUEST.md` and every independent acceptance rubric gate (`D1`–`D2`, `R1.1`–`R5.2`) from `SPEC.md` § 3 maps to explicit specifications across documents `01`–`05`:

| Rubric / Req ID | Requirement / Acceptance Criterion Summary | Primary Specification Location(s) | Verification & Test Coverage ([05](05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md)) |
| :--- | :--- | :--- | :--- |
| **D1** | Planning-only deliverable (completed; superseded by the implementation) | [README.md](README.md) § 2 | Historical requirement |
| **D2** | All 6 planned Markdown docs align cleanly with `SPEC.md` § 1.1 cross-file contracts; zero v1 LAN/mTLS bloat | [README.md](README.md) § 4–5; [01](01_ARCHITECTURE_AND_FOOTPRINT.md) § 1.2, § 5; [03](03_STORAGE_AND_EXPIRY.md) § 1.2; [04](04_PC_AI_SYNC_BRIDGE.md) § 1; [05](05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md) § 1 | Cross-file contract review across `01`–`05` |
| **R1.1** | Rust/Android boundary (`akun-core`, `akun-ffi`, `akun-mcp`), `jni` vs `UniFFI` rationale, 21 logical entrypoints / 22 native JNI functions (`CORE_STATE` mutex), secret zeroization (`SecretBuffer`), `rusqlite` `["bundled", "serialize"]` + amalgamation-safe `LIBSQLITE3_FLAGS`, structured error mapping | [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md) § 1–4; [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md) § 1.1 | Milestones `M0`, `M1`, `M3`; Tests `FFI-01`–`FFI-04`, `UT-CRY-04` |
| **R1.2** | Footprint targets (`.so <= 2.0 MB`, `arm64-v8a` APK `<= 4.0 MB`, cold start `<= 250 ms`, RSS `<= 32/48 MB`), Cargo/R8 release profile, Views+ViewBinding vs Compose trade-off | [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md) § 3.2, § 6.1–6.3 | Milestones `M0`, `M3`, `M4`, `M6`; Footprint Benchmark Gates § 3.6 |
| **R1.3** | Minimalist iOS-style Android UI applying Hallmark v2.0.0: OKLCH Light/Dark tokens (no `#000`/`#FFF`), `tnum` & sentence-case type, 1-layer surfaces, 8 control & 4 data states, `36–40dp` controls / `>= 48dp` hit targets, 7 screens/sheets, Android-native Anti-Slop Gates | [02_UI_DESIGN_HALLMARK.md](02_UI_DESIGN_HALLMARK.md) § 1–6 (`§ 2` Tokens, `§ 3` Typography, `§ 4` Surfaces/States/Copy, `§ 5` 7 Screens, `§ 6` Android Anti-Slop Gates) | Milestone `M4`; Android-Native Hallmark Audit `HMK-STATIC-01`, `HMK-TYPE-02`, `HMK-LAYOUT-03`, `HMK-STATE-04` |
| **R2.1** | Relational ER schema: notes, credentials (nullable `password_secret` for stubs), eSIM (`by.U` -> Gmail), VPN/Proxy (`Ghost VPN` -> account + duration/expiry), subscriptions, `reminder_policies`, `sync_conflicts`, `sync_idempotency_log`, `audit_log` + pruning caps, partial unique `canonical_key` index | [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md) § 2.1–2.4 (`ER Diagram`, `SQLite DDL`, `Pruning Policy`, `Linked-Record Queries`) | Milestones `M1`, `M2`; Tests `UT-REL-01`, `UT-REL-02`, `UT-SYN-01`, `UT-SYN-02` |
| **R2.2** | `vault.akun` 184-byte header + AAD, `Argon2id` (`64 MiB, t=3, p=2`), `XChaCha20-Poly1305`, `PRAGMA foreign_keys = ON`, API 26–29 vs 30+ Keystore `bio_key_wrap.bin` + StrongBox fallback + invalidation recovery, passphrase DEK re-wrap, `X25519` bounded `sealed_inbox.akun` + crash-safe unlock order, clipboard dual-strategy, auto-lock, `FLAG_SECURE`, `allowBackup="false"` | [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md) § 1.2–1.3, § 3.1–3.4; [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md) § 4.3, § 6.3 | Milestones `M1`, `M3`, `M4`; Tests `UT-CRY-01`–`UT-CRY-04`, `UT-SYN-03`, `AND-SEC-01`–`AND-SEC-03` |
| **R3.1** | UTC epoch storage, local calendar-day `days_remaining`, month-clamping duration math, `Active`/`Approaching`/`ExpiringToday`/`Expired` + `Renew`/`Snooze`/`Dismiss` transitions | [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md) § 4.1–4.2; [02_UI_DESIGN_HALLMARK.md](02_UI_DESIGN_HALLMARK.md) § 5 Screen 5 | Milestones `M2`, `M4`; Test `UT-EXP-01` |
| **R3.2** | Configurable lead-time tiers (`[30,7,3,1,0]`), contextual `POST_NOTIFICATIONS`, `WorkManager` + `AlarmManager.setAndAllowWhileIdle` + `SCHEDULE_EXACT_ALARM` fallback, `BOOT_COMPLETED`/`TIME_SET`/`TIMEZONE_CHANGED`/`MY_PACKAGE_REPLACED` (`goAsync()`), locked `reminder_manifest.json` evaluation via `nativeSweepReminders` + `nativeReconcileManifest`, lockscreen `VISIBILITY_PRIVATE` notifications | [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md) § 4.3–4.4; [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md) § 4.1 (`#15–17, #21`) | Milestones `M2`, `M5`; Tests `UT-EXP-02`, `AND-SCH-01`–`AND-SCH-03` |
| **R4.1** | Local USB/ADB transport: `AkunBridgeService` (`START_NOT_STICKY`, `dataSync` FGS + Android 15 `onTimeout()` + `localServerSocket.close()`), Kotlin `LocalServerSocket("akun_bridge_v1")` -> `nativeHandleBridgeRpc`, `adb forward`, cross-platform `akun-mcp` stdio server, zero cloud, no LAN mTLS/Noise-PSK in v1 | [04_PC_AI_SYNC_BRIDGE.md](04_PC_AI_SYNC_BRIDGE.md) § 1–2 (`§ 1.1` Transport, `§ 2.1` FGS, `§ 2.2` `LocalServerSocket`); [01_ARCHITECTURE_AND_FOOTPRINT.md](01_ARCHITECTURE_AND_FOOTPRINT.md) § 5 | Milestone `M6`; Tests `E2E-MCP-01`–`E2E-MCP-03` |
| **R4.2** | Keystore-protected `bridge_peers.bin` (`KeystoreBridgeManager`), mandatory HMAC-SHA256 + 300s timestamp (`AdvanceNonceFloor` 30s skew grace) + 1,024-entry replay nonce cache (`BRIDGE_NONCE_REPLAYED`) + revocation (`BRIDGE_PEER_REVOKED`) + rate limit (`BRIDGE_RATE_LIMITED`), Unlocked (`Allow Secret Read` toggle) vs Locked (`LOCKED_READ_DENIED` + bounded `sealed_inbox.akun`) | [04_PC_AI_SYNC_BRIDGE.md](04_PC_AI_SYNC_BRIDGE.md) § 3 (`§ 3.1` Threat Model & `bridge_peers.bin`, `§ 3.2` State Matrix); [03_STORAGE_AND_EXPIRY.md](03_STORAGE_AND_EXPIRY.md) § 3.2 | Milestones `M1`, `M2`, `M6`; Tests `FFI-04`, `E2E-MCP-01`–`E2E-MCP-03` |
| **R4.3** | Auto-save workflow, deterministic `canonical_key` dedup, Safe Non-Destructive Merge (including `link_esim` credential stub completion) vs `sync_conflicts` queue, `sync_idempotency_log` replay safety, complete 9-tool MCP / JSON-RPC 2.0 schemas | [04_PC_AI_SYNC_BRIDGE.md](04_PC_AI_SYNC_BRIDGE.md) § 4–5 (`§ 4` Dedup & Conflict Engine, `§ 5` MCP Tool Schemas); [02_UI_DESIGN_HALLMARK.md](02_UI_DESIGN_HALLMARK.md) § 5 Screen 6 | Milestones `M2`, `M6`; Tests `UT-SYN-01`–`UT-SYN-03`, `E2E-MCP-01`–`E2E-MCP-02` |
| **R5.1** | Phased milestones `M0`–`M6` listing exact Rust crates, Android dependencies, owned modules/files, and objective exit criteria | [05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md](05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md) § 1–2 (`M0`–`M6`) | Executed sequentially across `M0` -> `M6` |
| **R5.2** | Executable test matrix: Rust unit/property, FFI memory/zeroize, Android security/biometric/clipboard/WorkManager/Boot, Android-native Hallmark anti-slop audit, E2E ADB/MCP sync, and footprint benchmarks | [05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md](05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md) § 3.1–3.6 | `UT-*`, `FFI-*`, `AND-*`, `HMK-*`, `E2E-MCP-*`, Footprint Gates |
