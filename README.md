<div align="center">

<img src="docs/images/banner.png" alt="AKUN: passwords, eSIMs, VPNs and subscriptions in one encrypted vault that never goes online" width="100%">

<br>

**🌐 English** &nbsp;•&nbsp; [🇮🇩 Bahasa Indonesia](docs/README.id.md)

[![Release](https://img.shields.io/github/v/release/AuraXaviera/AKUN?include_prereleases&style=for-the-badge&logo=github&label=Release&color=38BDF8&labelColor=0F172A)](https://github.com/AuraXaviera/AKUN/releases)
[![Downloads](https://img.shields.io/github/downloads/AuraXaviera/AKUN/total?style=for-the-badge&logo=github&label=Downloads&color=34D399&labelColor=0F172A)](https://github.com/AuraXaviera/AKUN/releases)
[![Android](https://img.shields.io/badge/Android-8.0%2B-A3E635?style=for-the-badge&logo=android&logoColor=white&labelColor=0F172A)](#download)
[![Kotlin](https://img.shields.io/badge/App-Kotlin-818CF8?style=for-the-badge&logo=kotlin&logoColor=white&labelColor=0F172A)](#how-it-is-built)
[![Rust](https://img.shields.io/badge/Core-Rust-F5B841?style=for-the-badge&logo=rust&logoColor=white&labelColor=0F172A)](#how-it-is-built)
[![License](https://img.shields.io/github/license/AuraXaviera/AKUN?style=for-the-badge&label=License&color=F43F5E&labelColor=0F172A)](LICENSE)

**An encrypted vault for Android that works without the internet**<br>
Passwords, eSIMs, VPN plans, subscriptions and notes, with reminders before anything runs out.

[Download](#download) &nbsp;•&nbsp; [Screens](#screens) &nbsp;•&nbsp; [Features](#features) &nbsp;•&nbsp; [Security](#security) &nbsp;•&nbsp; [PC tool](#pc-tool) &nbsp;•&nbsp; [Build](#build)

</div>

---

## Download

| Device | File | Download |
| :--- | :--- | :--- |
| 📱 **Android phone** | `arm64-v8a`, 2.8 MB | [**Download APK**](https://github.com/AuraXaviera/AKUN/releases/download/v0.2.0/AKUN-0.2.0-arm64-v8a.apk) |
| 🖥️ **Emulator** | `x86_64`, 3.1 MB | [Download APK](https://github.com/AuraXaviera/AKUN/releases/download/v0.2.0/AKUN-0.2.0-x86_64.apk) |
| 💻 **Windows PC** | Optional [PC tool](#pc-tool), 0.2 MB | [Download ZIP](https://github.com/AuraXaviera/AKUN/releases/download/v0.2.0/akun-mcp-0.2.0-windows-x64.zip) |

Open the file on your phone, allow the install when Android asks, then choose a passphrase of at least 10 characters.

> [!WARNING]
> **A forgotten passphrase cannot be recovered.** Export a backup from Settings and keep it somewhere safe.

> [!NOTE]
> Version 0.2.0 is an early release. Fingerprint unlock, background reminders and autofill still need testing on real phones, so keep a second copy of anything important.

---

## Screens

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/showcase-dark.png">
  <img src="docs/images/showcase-light.png" alt="Four AKUN screens: the vault list, a login with its linked eSIM and VPN, upcoming renewals, and the PC bridge" width="100%">
</picture>

<p align="center"><sub>The app's own screens, drawn with sample data.</sub></p>

---

## Features

- **One list for everything.** Search and filter logins, eSIMs, VPN plans, subscriptions and notes.
- **Strong passwords.** Generate a random password while you add a login.
- **One-time codes.** Save a two-factor key and AKUN shows the 6-digit code, without the internet.
- **Autofill.** Fill logins in browsers and other apps, after you pick the record.
- **Linked records.** Open an email account and see which eSIM or VPN depends on it.
- **Reminders that respect your privacy.** They keep working while the vault is locked, and do not reveal which service is about to expire.
- **Light and dark themes, English and Indonesian.** The app follows your phone.
- **Import from your PC.** Bring in browser and Bitwarden exports over USB.

---

## Security

| Protection | How it works |
| :--- | :--- |
| **No internet access** | The app does not request Android's internet permission |
| **Passphrase** | Stretched with Argon2id, using 64 MiB of memory |
| **Vault file** | Encrypted with XChaCha20-Poly1305 |
| **Open data** | The decrypted database exists only in memory |
| **Screen** | Screenshots are blocked unless you allow them |
| **Leaving the app** | Locks after 2 minutes in the background by default |
| **Autofill** | Off until you turn it on. Only known browsers on HTTPS pages get matches; for anything else you confirm the login first |
| **Copied passwords** | Cleared from the clipboard after 30 seconds by default |

---

## PC tool

An optional command-line tool talks to the phone over USB. It can import passwords, and lets local AI tools save records through MCP. The connection is off until you turn it on, and reading secrets needs separate permission.

<details>
<summary><strong>Set it up</strong></summary>

<br>

Download the ZIP for Windows from the [releases page](https://github.com/AuraXaviera/AKUN/releases) and unpack it, or build it with `cargo build -p akun-mcp --release` inside `rust/`. The program is not code-signed, so Windows may warn about it. Turn on USB debugging, connect the phone, turn on the bridge in AKUN, then run:

```powershell
adb forward tcp:18492 localabstract:akun_bridge_v1
```

| Command | What it does |
| :--- | :--- |
| `akun-mcp pair "<uri>"` | Pairs with the phone, using the address the app shows |
| `akun-mcp status` | Checks the connection |
| `akun-mcp sync-csv <file>` | Imports a browser or Bitwarden password export |
| `akun-mcp` | Starts the MCP server for local AI tools |

A password export is a plain text file. Delete it once the import is done.

</details>

---

## How it is built

| Part | Written in | Job |
| :--- | :--- | :--- |
| `android/` | Kotlin | Screens, reminders, fingerprint unlock, USB bridge |
| `rust/akun-core` | Rust | Encryption, storage, expiry dates, merging |
| `rust/akun-ffi` | Rust | Connects the app to the core |
| `rust/akun-mcp` | Rust | The PC tool |

The full design is in the [technical documents](docs/README.md).

---

## Build

<details>
<summary><strong>Build the app yourself</strong></summary>

<br>

You need Windows with PowerShell, Rust with the `aarch64-linux-android` and `x86_64-linux-android` targets, the Android SDK and NDK, and a JDK. Run these from the repository root:

```powershell
./scripts/build-rust-android.ps1
cd android; ./gradlew :app:assembleRelease
```

Without your own signing key, the APK is signed with the debug key, which is only suitable for testing. The [technical overview](docs/README.md#2-status-build--use) explains how to add one.

Run the Rust tests with `cargo test --workspace` inside `rust/`.

</details>

---

<div align="center">

Found a bug? [Open an issue](https://github.com/AuraXaviera/AKUN/issues). &nbsp;•&nbsp; Released under the [MIT License](LICENSE).

</div>
