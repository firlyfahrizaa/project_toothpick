# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Stack

Native Android: Kotlin + Jetpack Compose (Material 3 Expressive) untuk lapisan UI & sistem Android, dipadukan dengan core engine Rust (`cargo-ndk` + `UniFFI`) untuk unduhan multi-thread, manajemen antrean, extractor native, dan BitTorrent no-seed. Min SDK API 26 (Android 8.0), Target API 35/36, ABI utama `arm64-v8a` (+ `x86_64` untuk emulator).

## Users

Pengguna Android (harian hingga power user) yang sering menyimpan video, audio, foto, carousel, atau file langsung dari banyak platform sosial media (TikTok, YouTube, Reddit, X, Instagram, Facebook, Threads) dan tautan web umum tanpa ingin bergantung pada situs downloader penuh iklan atau aplikasi terpisah.

## Product Purpose

Toothpick adalah aplikasi Android media & file downloader Full On-Device yang ringan dan sangat cepat. Aplikasi ini memungkinkan pengguna mengunduh media sosial, file direct URL, stream web, maupun torrent/magnet (mode download-only tanpa seeding) dari satu antarmuka native yang langsung terhubung ke Android Share Sheet.

## Positioning

Toothpick memakai Rust untuk jaringan dan antrean, Jetpack Compose untuk antarmuka, serta `yt-dlp` dan FFmpeg untuk pengolahan media. Kedua modul media dibundel dan diinisialisasi saat diperlukan. Ukuran APK dasar < 20 MB merupakan target desain, bukan ukuran rilis yang sudah terverifikasi.

## Operating Context

- Dipicu paling sering dari luar aplikasi lewat Android Share Menu (`Intent.ACTION_SEND`) saat pengguna sedang menjelajah TikTok, YouTube, Instagram, X, Reddit, Facebook, atau Threads.
- Dipakai langsung di dalam aplikasi untuk menempel URL/batch/magnet, memantau antrean latar belakang (Foreground Service + notifikasi), menjalankan In-App WebView Media Sniffer, mengelola sesi login opsional, dan menelusuri tab Library.
- File hasil unduhan disimpan ke folder publik MediaStore (terpisah rapi per tipe/platform) atau folder kustom SAF dan dibuka memakai galeri/player bawaan HP.
- Didistribusikan di luar Google Play Store (GitHub Releases, F-Droid, sideload) dengan mekanisme auto-update APK dan pembaruan plugin `yt-dlp`/FFmpeg dari dalam aplikasi.

## Capabilities and Constraints

- **Pemrosesan lokal:** File diproses di perangkat. Pemeriksaan tautan anonim tertentu dapat menghubungi layanan pihak ketiga; lihat [rincian privasi](README.md#privacy--security).
- **Hybrid Extractor:** Extractor native Rust untuk TikTok, Reddit, X, Instagram, Threads, Facebook (video, audio, foto, carousel) + plugin on-demand `yt-dlp` & `FFmpeg` untuk YouTube dan 1000+ situs kompleks.
- **Generic Grabber & Sniffer:** Multi-thread direct downloader + HTML parser + In-App WebView Media Sniffer (`.m3u8`, `.mpd`, file dinamis).
- **BitTorrent / Magnet (No-Seed):** Mode download-only tanpa seeding P2P ke perangkat lain; memutus sesi swarm otomatis saat 100%.
- **Autentikasi Opsional:** WebView login lokal dengan Cookie Jar terenkripsi Android Keystore + import `cookies.txt`.
- **Batasan:** Tidak membangun media player/editor internal dan tidak mem-bypass DRM.

## Brand Commitments

- Nama proyek: **Toothpick** (`project_toothpick`).
- Arah visual yang dikonfirmasi: Material 3 Expressive native Android dengan Dynamic Color (Material You) serta dukungan Dark/Light mode otomatis mengikuti sistem.

## Evidence on Hand

- Spesifikasi lengkap proyek tercatat di `docs/PRD.md`.
- Belum ada kode implementasi, aset ikon final, maupun tangkapan layar perangkat.

## Product Principles

1. **Kecepatan terasa di setiap titik:** Cold start cepat, Share Sheet instan, dan mesin unduhan Rust memaksimalkan bandwidth secara adaptif.
2. **Alat menghilang ke dalam tugas:** Antarmuka mode Operate yang akrab, terprediksi, dan bebas dekorasi yang menghambat.
3. **Inisialisasi sesuai kebutuhan:** Modul media tidak dijalankan saat aplikasi dibuka. Login bersifat opsional.
4. **Privasi akun:** Cookie akun disimpan terenkripsi. Pemeriksaan dengan akun tidak memakai layanan ekstraksi pihak ketiga yang digunakan untuk tautan anonim.

## Accessibility & Inclusion

- Mematuhi standar aksesibilitas Android Material 3: target sentuh minimum 48×48 dp dengan jarak >= 8 dp, skala tipografi `sp` mengikuti pengaturan ukuran font sistem, kontras warna terjaga di mode Terang & Gelap, serta menghormati pengaturan sistem *Remove animations*.
