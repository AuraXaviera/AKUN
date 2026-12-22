<p align="center"><img src="docs/images/banner.svg" alt="AKUN: an offline, encrypted vault for Android" width="100%"></p>

# AKUN

AKUN keeps passwords, eSIM and VPN records, notes and subscriptions in one place, and reminds you before something expires.

**[Download the APK](https://github.com/AuraXaviera/AKUN/releases)** · [Build it yourself](#build) · [Design documents](docs/README.md) · [Bahasa Indonesia](#bahasa-indonesia)

## What it does

- **Stays offline.** The app does not request Android's internet permission, so it has no way to upload your data.
- **Encrypts everything.** Your passphrase is stretched with Argon2id, and the vault is sealed with XChaCha20-Poly1305. The decrypted database only ever exists in memory.
- **Links related records.** An eSIM can point to the account it belongs to, and a VPN plan to the login that pays for it.
- **Warns you in time.** Reminders keep working while the vault is locked, without showing which service is about to expire.
- **Talks to your PC over USB.** An optional command-line tool imports browser and Bitwarden exports, and lets local AI tools save records through MCP. You turn the connection on yourself, and reading secrets is off by default.

## Install

You need Android 8.0 or later.

1. Open [Releases](https://github.com/AuraXaviera/AKUN/releases) and download the APK. Most phones need the `arm64-v8a` file.
2. Open it on the phone. Android will ask you to allow installs from your browser or file manager.
3. Choose a passphrase of at least 10 characters.

Version 0.1.0 is an early release of a personal project. Fingerprint unlock and background reminders still need testing on real phones, as listed in the [verification plan](docs/05_IMPLEMENTATION_AND_VERIFICATION_PLAN.md).

**There is no way to recover a forgotten passphrase.** Export a backup from Settings and keep it somewhere safe.

## Build

You need Windows with PowerShell, Rust with the `aarch64-linux-android` and `x86_64-linux-android` targets, the Android SDK and NDK, and a JDK. Run these from the repository root:

```powershell
./scripts/build-rust-android.ps1
```

```powershell
cd android; ./gradlew :app:assembleRelease
```

Without your own signing key, the APK is signed with the debug key, which is only suitable for testing. The [technical overview](docs/README.md#2-status-build--use) explains how to add one.

To run the Rust tests:

```powershell
cd rust; cargo test --workspace
```

## PC tool

Build it with `cargo build -p akun-mcp --release` inside `rust/`. Then:

1. Turn on USB debugging on the phone and connect it.
2. Turn on the USB bridge in the app.
3. Forward the connection with `adb`:

```powershell
adb forward tcp:18492 localabstract:akun_bridge_v1
```

After that you can use:

| Command | What it does |
| :--- | :--- |
| `akun-mcp pair "<uri>"` | Pairs with the phone, using the address the app shows |
| `akun-mcp status` | Checks the connection |
| `akun-mcp sync-csv <file>` | Imports a browser or Bitwarden password export |
| `akun-mcp` | Starts the MCP server for local AI tools |

A password export is a plain text file. Delete it once the import is done.

## How it is built

| Part | Written in | Job |
| :--- | :--- | :--- |
| `android/` | Kotlin | Screens, reminders, fingerprint unlock, USB bridge |
| `rust/akun-core` | Rust | Encryption, storage, expiry dates, merging |
| `rust/akun-ffi` | Rust | Connects the app to the core |
| `rust/akun-mcp` | Rust | The PC tool |

The design documents are in [docs](docs/README.md).

## License

[MIT](LICENSE)

## Bahasa Indonesia

AKUN adalah brankas terenkripsi untuk Android yang bekerja sepenuhnya offline. Aplikasi ini menyimpan kata sandi, data eSIM dan VPN, catatan, serta langganan, lalu mengingatkan Anda sebelum masa berlakunya habis.

Aplikasinya tidak meminta izin internet. APK-nya bisa diunduh di [halaman rilis](https://github.com/AuraXaviera/AKUN/releases). Kebanyakan HP memakai file `arm64-v8a`. Kata sandi utama yang terlupa tidak bisa dipulihkan, jadi simpan cadangan di tempat yang aman.
