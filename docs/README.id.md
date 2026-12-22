<div align="center">

<img src="images/banner.png" alt="AKUN: kata sandi, eSIM, VPN, dan langganan dalam satu brankas terenkripsi yang tidak pernah online" width="100%">

<br>

[🌐 English](../README.md) &nbsp;•&nbsp; **🇮🇩 Bahasa Indonesia**

[![Release](https://img.shields.io/github/v/release/AuraXaviera/AKUN?include_prereleases&style=for-the-badge&logo=github&label=Release&color=38BDF8&labelColor=0F172A)](https://github.com/AuraXaviera/AKUN/releases)
[![Downloads](https://img.shields.io/github/downloads/AuraXaviera/AKUN/total?style=for-the-badge&logo=github&label=Downloads&color=34D399&labelColor=0F172A)](https://github.com/AuraXaviera/AKUN/releases)
[![Android](https://img.shields.io/badge/Android-8.0%2B-A3E635?style=for-the-badge&logo=android&logoColor=white&labelColor=0F172A)](#download)
[![Kotlin](https://img.shields.io/badge/App-Kotlin-818CF8?style=for-the-badge&logo=kotlin&logoColor=white&labelColor=0F172A)](#susunan-proyek)
[![Rust](https://img.shields.io/badge/Core-Rust-F5B841?style=for-the-badge&logo=rust&logoColor=white&labelColor=0F172A)](#susunan-proyek)
[![License](https://img.shields.io/github/license/AuraXaviera/AKUN?style=for-the-badge&label=License&color=F43F5E&labelColor=0F172A)](../LICENSE)

**Brankas terenkripsi untuk Android yang bekerja tanpa internet**<br>
Kata sandi, eSIM, paket VPN, langganan, dan catatan, lengkap dengan pengingat sebelum masa berlakunya habis.

[Unduh](#download) &nbsp;•&nbsp; [Tampilan](#tampilan) &nbsp;•&nbsp; [Fitur](#fitur) &nbsp;•&nbsp; [Keamanan](#keamanan) &nbsp;•&nbsp; [Susunan proyek](#susunan-proyek)

</div>

---

<a id="download"></a>

## Unduh

| Perangkat | File | Unduh |
| :--- | :--- | :--- |
| 📱 **HP Android** | `arm64-v8a`, 2,8 MB | [**Unduh APK**](https://github.com/AuraXaviera/AKUN/releases/download/v0.1.0/AKUN-0.1.0-arm64-v8a.apk) |
| 🖥️ **Emulator** | `x86_64`, 3,1 MB | [Unduh APK](https://github.com/AuraXaviera/AKUN/releases/download/v0.1.0/AKUN-0.1.0-x86_64.apk) |

Buka file di HP, izinkan pemasangan saat Android memintanya, lalu buat kata sandi utama minimal 10 karakter.

> [!WARNING]
> **Kata sandi utama yang terlupa tidak bisa dipulihkan.** Ekspor cadangan dari Settings dan simpan di tempat aman.

> [!NOTE]
> Versi 0.1.0 masih rilis awal. Buka kunci sidik jari dan pengingat latar belakang masih perlu diuji di HP sungguhan, jadi simpan salinan lain untuk data penting. Tampilan aplikasinya masih berbahasa Inggris.

---

## Tampilan

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="images/showcase-dark.png">
  <img src="images/showcase-light.png" alt="Empat layar AKUN: daftar brankas, akun dengan eSIM dan VPN yang terhubung, masa berlaku yang akan habis, dan sambungan ke PC" width="100%">
</picture>

<p align="center"><sub>Tampilan asli aplikasi, digambar dengan data contoh.</sub></p>

---

## Fitur

- **Semua dalam satu daftar.** Cari dan saring akun, eSIM, paket VPN, langganan, dan catatan.
- **Data saling terhubung.** Buka satu akun email dan lihat eSIM atau VPN mana yang memakainya.
- **Pengingat yang menjaga privasi.** Tetap bekerja saat brankas terkunci, tanpa menyebut layanan mana yang akan habis.
- **Tema terang dan gelap.** Mengikuti pengaturan HP.
- **Impor dari PC.** Masukkan hasil ekspor browser dan Bitwarden lewat USB.

---

## Keamanan

| Perlindungan | Cara kerjanya |
| :--- | :--- |
| **Tanpa akses internet** | Aplikasi tidak meminta izin internet Android |
| **Kata sandi utama** | Diperkuat dengan Argon2id memakai memori 64 MiB |
| **File brankas** | Dienkripsi dengan XChaCha20-Poly1305 |
| **Data yang terbuka** | Database hasil dekripsi hanya ada di memori |
| **Layar** | Tangkapan layar diblokir kecuali Anda izinkan |
| **Saat aplikasi ditinggalkan** | Terkunci setelah 2 menit di latar belakang secara bawaan |
| **Kata sandi yang disalin** | Dihapus dari papan klip setelah 30 detik secara bawaan |

---

## Susunan proyek

| Bagian | Bahasa | Tugas |
| :--- | :--- | :--- |
| `android/` | Kotlin | Tampilan, pengingat, sidik jari, sambungan USB |
| `rust/akun-core` | Rust | Enkripsi, penyimpanan, masa berlaku, penggabungan data |
| `rust/akun-ffi` | Rust | Menghubungkan aplikasi dengan inti |
| `rust/akun-mcp` | Rust | Alat untuk PC |

Cara membuat APK dan memakai alat PC ada di [README bahasa Inggris](../README.md#pc-tool). Rancangan lengkapnya ada di [dokumen teknis](README.md).

---

<div align="center">

Menemukan masalah? [Laporkan di sini](https://github.com/AuraXaviera/AKUN/issues). &nbsp;•&nbsp; Dirilis dengan [Lisensi MIT](../LICENSE).

</div>
