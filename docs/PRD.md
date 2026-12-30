# Product Requirements Document (PRD): Toothpick

> **Status:** Dokumen ini berisi target produk, bukan hasil pengujian. Implementasi saat ini membundel yt-dlp dan FFmpeg. Pemeriksaan anonim tertentu memakai layanan ekstraksi pihak ketiga. Lihat [README](../README.md#privacy--security) untuk perilaku aktual, batasan pemulihan, dan penyimpanan sesi.


- **Nama Proyek:** Toothpick (`project_toothpick`)
- **Platform:** Android Native (Min SDK API 26 / Android 8.0, Target API 35/36)
- **Arsitektur:** Full On-Device — Rust Core (`cargo-ndk` + `UniFFI`) + Kotlin & Jetpack Compose
- **Distribusi:** Non-Play Store (GitHub Releases, F-Droid, Sideload APK)
- **Status:** Draft Awal (Menunggu Review & Persetujuan sebelum Implementasi Fase 1)

---

## 1. Problem Statement

### 1.1 Situasi Saat Ini
Pengguna Android yang ingin mengunduh media (video, audio, foto, carousel, atau file langsung) dari berbagai platform sosial media dan situs web saat ini terpaksa berpindah-pindah antara banyak aplikasi atau situs web downloader pihak ketiga.

### 1.2 User Pain Points
- **Fragmentasi alat:** Satu aplikasi biasanya hanya bagus untuk video (misalnya berbasis `yt-dlp`), tetapi lemah untuk foto/carousel (Instagram, Threads, X) atau tidak berfungsi sebagai download manager file umum (PDF, ZIP, APK, direct link).
- **Ukuran aplikasi bengkak & boros sumber daya:** Banyak aplikasi downloader berbasis wrapper berat atau menanam seluruh binary Python/FFmpeg sekaligus, menyebabkan ukuran APK besar dan konsumsi RAM/baterai tinggi.
- **Iklan agresif & risiko privasi:** Situs web downloader dan aplikasi gratis sering penuh iklan pop-up, pelacak, serta memproses tautan pengguna lewat server pihak ketiga.
- **Tautan terkunci login & halaman web dinamis:** Banyak konten Instagram, Facebook, X, dan Threads memblokir akses tanpa sesi login, sementara situs web biasa sering menyembunyikan tautan media di balik JavaScript atau stream `.m3u8`/`.mpd`.
- **Alur berbagi yang lambat:** Pengguna harus menyalin tautan, menutup aplikasi sumber, membuka downloader, menempel tautan, lalu menunggu parsing sebelum bisa mengunduh.

### 1.3 Dampak Produk
Menghadirkan satu aplikasi Android native yang ringan, cepat, bebas server pihak ketiga, dan mampu menangani media sosial maupun tautan file apapun dalam satu alur kerja yang mulus lewat Android Share Sheet.

---

## 2. Proposed Solution

### 2.1 Overview Pendekatan
Toothpick dibangun sebagai aplikasi Android **Full On-Device** dengan arsitektur dua lapis:
1. **Rust Core Engine:** Menangani mesin unduhan multi-thread (segmented HTTP/HTTPS dengan pause/resume/retry), manajemen antrean persisten, parser HTML/JSON, serta extractor native cepat untuk platform sosial media (video, audio, foto, carousel) dan direct file grabber.
2. **Kotlin + Jetpack Compose UI & Android System Layer:** Menyediakan antarmuka Material 3 Expressive yang responsif, Quick Bottom Sheet via Android Share Intent, Foreground Service untuk unduhan latar belakang, integrasi MediaStore/SAF, WebView Login (Cookie Jar lokal terenkripsi), WebView Media Sniffer, serta modul plugin on-demand (`yt-dlp` + `FFmpeg`) untuk YouTube dan 1000+ situs berproteksi JS kompleks.

### 2.2 User Stories
- **US-1 (Quick Share):** Sebagai pengguna, saya ingin membagikan tautan dari TikTok/YouTube/IG/X/Reddit/FB/Threads langsung ke Toothpick agar muncul Quick Bottom Sheet di atas aplikasi yang sedang saya buka untuk mengunduh dengan 1 tap atau memilih kualitas/format.
- **US-2 (Multi-Format & Carousel):** Sebagai pengguna, saya ingin memilih unduh video, audio-only, subtitle, atau memilih sebagian/semua item foto & video dari post carousel/playlist.
- **US-3 (Generic File Grabber & Torrent/Magnet):** Sebagai pengguna, saya ingin menempel tautan langsung apa pun (MP4, MP3, PDF, ZIP, APK, gambar), tautan Magnet/file `.torrent` (mode download-only tanpa seeding), atau membuka halaman web di In-App Browser Sniffer untuk menangkap dan mengunduh file/stream (`.m3u8`/`.mpd`) dengan kecepatan maksimal.
- **US-4 (Konten Ber-Login):** Sebagai pengguna, saya ingin bisa login secara opsional lewat WebView bawaan atau mengimpor `cookies.txt` agar tautan yang membutuhkan akun (IG, FB, X, YouTube age-restricted) tetap dapat diunduh tanpa mengirim kredensial ke server mana pun.
- **US-5 (Antrean & Latar Belakang):** Sebagai pengguna, saya ingin mengunduh banyak file sekaligus di latar belakang dengan notifikasi progres, jeda/lanjutkan (pause/resume), dan retry otomatis saat koneksi terputus.
- **US-6 (Organisasi & Library):** Sebagai pengguna, saya ingin file otomatis tersimpan rapi di folder publik (berdasarkan tipe atau platform) dan bisa melihat riwayat unduhan lengkap dengan thumbnail lalu membukanya lewat player/galeri bawaan HP.
- **US-7 (APK Ringan & Update Extractor):** Sebagai pengguna, saya ingin ukuran APK awal tetap kecil dan bisa mengunduh atau memperbarui modul `yt-dlp`/FFmpeg serta versi aplikasi langsung dari dalam aplikasi.

### 2.3 Success Metrics (Kuantitatif)
- **Ukuran APK awal (base `arm64-v8a`):** < 20 MB (sebelum plugin opsional `yt-dlp`/FFmpeg diunduh).
- **Kecepatan waktu buka (Cold Start):** < 800 ms pada perangkat Android kelas menengah.
- **Kecepatan trigger Share Sheet:** Quick Bottom Sheet muncul < 300 ms setelah dipilih dari Android Share Menu.
- **Kecepatan unduhan (Blazing Fast):** Memanfaatkan >= 85% kapasitas bandwidth jaringan yang tersedia pada server yang mendukung `Accept-Ranges` melalui adaptive multi-segment download (8–16 koneksi paralel + work-stealing) dan I/O buffer teroptimasi di Rust.
- **Keandalan unduhan direct file:** 100% mendukung pause/resume pada server yang mendukung HTTP `Accept-Ranges` dan auto-retry hingga 3 kali pada gangguan jaringan sementara.
- **Konsumsi memori saat idle/antrean ringan:** < 100 MB RAM.
- **Tingkat keberhasilan ekstraksi:** >= 95% untuk tautan publik pada 7 platform utama (YouTube, TikTok, Reddit, X, Instagram, Facebook, Threads) dalam kondisi extractor terbaru.

---

## 3. Ruang Lingkup (Scope)

### 3.1 In-Scope (Bertahap dalam 4 Fase)
- **Fase 1 — Pondasi & Direct File Downloader:** Setup monorepo Android (Kotlin/Compose) + Rust (`cargo-ndk` + `UniFFI`), mesin unduh multi-thread HTTP/HTTPS (pause, resume, retry, limit koneksi), database antrean lokal, Foreground Service + notifikasi progres, penyimpanan MediaStore + SAF, tab Library dasar.
- **Fase 2 — Share Sheet & Native Rust Extractors:** Quick Bottom Sheet via `ACTION_SEND`, Paste URL & Batch URL, pemilihan format/kualitas/preset default, extractor native Rust untuk TikTok (termasuk tanpa watermark), Reddit, X, Instagram, Threads, dan Facebook (video, audio, foto, carousel).
- **Fase 3 — Hybrid Plugin (`yt-dlp` + `FFmpeg` On-Demand):** Mekanisme unduh & update plugin `yt-dlp` + `FFmpeg` di dalam aplikasi, dukungan penuh YouTube (video, audio-only MP3/M4A/Opus, playlist, subtitle, metadata/thumbnail, muxing video+audio) dan fallback 1000+ situs.
- **Fase 4 — Auth, Sniffer, BitTorrent (No-Seed) & Auto-Updater:** WebView Login bawaan dengan Cookie Jar lokal terenkripsi per platform, import/export `cookies.txt`, In-App WebView Media Sniffer (deteksi `.m3u8`, `.mpd`, video/audio/dokumen dinamis), dukungan unduh BitTorrent/Magnet link mode download-only tanpa seeding P2P, dan in-app Auto-Updater via GitHub Releases.

### 3.2 Out-of-Scope (Tidak Dibangun)
- Backend/cloud server proxy untuk ekstraksi atau penyimpanan media.
- Built-in media player penuh (ExoPlayer/Media3) atau editor video/foto di dalam aplikasi (file dibuka lewat player/galeri bawaan perangkat).
- Seeding / upload P2P BitTorrent ke perangkat lain (aplikasi hanya mengunduh, tidak menjadi seeder).
- Publikasi ke Google Play Store (karena kebijakan pelarangan YouTube downloader & binary self-update).
- Fitur bypass DRM (Widevine/FairPlay) atau konten berbayar terenkripsi DRM.

---

## 4. Requirements

### 4.1 Functional Requirements & Acceptance Criteria

| ID | Fitur | Deskripsi | Acceptance Criteria |
|----|-------|-----------|---------------------|
| FR-1 | Blazing-Fast Multi-Thread Downloader | Mengunduh file apa pun dari URL langsung menggunakan koneksi paralel adaptif (segmented download + work-stealing) di Rust. | Mendeteksi nama file & MIME (`Content-Disposition`/URL); memecah file otomatis ke 8–16 segmen paralel (jika server mendukung `Accept-Ranges`); mendukung pause, resume, cancel, retry; progres & kecepatan real-time tampil di UI dan notifikasi. |
| FR-2 | Queue & Background Service | Menjalankan banyak unduhan secara bersamaan di latar belakang melalui Android Foreground Service. | Unduhan tetap berjalan saat aplikasi ditutup/layar mati; jumlah unduhan paralel dapat dikonfigurasi (default 3); status antrean bertahan setelah app restart. |
| FR-3 | Share Sheet Quick Bottom Sheet | Menangkap `Intent.ACTION_SEND` (text/plain) dari aplikasi lain dan menampilkan bottom sheet overlay. | User bisa memilih 1-tap download (preset default) atau buka opsi kualitas/format/carousel tanpa meninggalkan aplikasi sumber. |
| FR-4 | Native Social Media Extractors | Extractor Rust untuk TikTok, Reddit, X, Instagram, Threads, dan Facebook. | Mengambil metadata (judul, thumbnail, daftar stream/foto/carousel) dan mengunduh video, audio, atau foto dengan benar untuk konten publik. |
| FR-5 | Hybrid On-Demand `yt-dlp` & `FFmpeg` | Mengunduh modul `yt-dlp` & `FFmpeg` saat pertama kali dibutuhkan (misal untuk YouTube) dan mendukung pembaruan satu klik. | Pengguna dapat mengunduh video YouTube (1080p/4K muxed), audio-only, subtitle, dan playlist; modul dapat diperbarui tanpa update APK. |
| FR-6 | Cookie Jar & WebView Login | Login opsional per platform di dalam WebView lokal dan dukungan import `cookies.txt`. | Cookie disimpan terenkripsi lokal (Android Keystore); dapat dipakai oleh Rust extractor & `yt-dlp`; user dapat menghapus sesi kapan saja. |
| FR-7 | In-App WebView Media Sniffer | Browser ringan yang memantau request jaringan dan DOM untuk menangkap tautan media/stream/file. | Menampilkan badge jumlah media/file terdeteksi (`.mp4`, `.m3u8`, `.mpd`, `.pdf`, gambar, dll.) dan memungkinkan 1-tap kirim ke antrean unduhan. |
| FR-8 | MediaStore, SAF & Library | Menyimpan file ke folder publik rapi (per jenis/platform) atau folder kustom SAF, serta menampilkan riwayat di tab Library. | File langsung terindeks di Galeri/Files Android; tab Library menampilkan thumbnail, ukuran, sumber, status, aksi buka (`ACTION_VIEW`), share, dan hapus. |
| FR-9 | BitTorrent / Magnet Downloader (No-Seed) | Mengunduh file dari tautan `magnet:?` atau file `.torrent` menggunakan engine Rust (`librqbit`) secara selektif (pilih file di dalam torrent) tanpa melakukan seeding ke peer lain. | Mendukung pemilihan file dalam torrent, DHT/tracker, pause/resume; mematikan seeding penuh (`disable_upload` / batas upload 0 & otomatis memutuskan seluruh koneksi peer segera setelah 100% selesai). |

### 4.2 Technical Requirements
- **Core Engine (Rust):**
  - Bahasa Rust (stable), runtime async `tokio`, HTTP client `reqwest` (dengan `rustls` untuk menghindari ketergantungan OpenSSL sistem).
  - **Optimasi Kecepatan Unduhan (Blazing Fast):**
    - Adaptive segmented HTTP/HTTPS downloader (default 8–16 segmen paralel dengan *dynamic work-stealing* saat satu segmen selesai lebih dulu agar tidak ada ekor koneksi lambat).
    - HTTP/2 multiplexing & opsi HTTP/3 (QUIC), persistent TCP connection pool, keep-alive, dan DNS caching lokal (`hickory-resolver`).
    - Pre-alokasi ukuran file di disk (`fallocate`/`set_len`) + write buffer asinkron besar (256 KB–1 MB per worker) untuk meminimalkan syscall dan fragmentasi I/O.
    - Pengunduhan segmen HLS (`.m3u8`) dan DASH (`.mpd`) secara paralel langsung di Rust.
  - **BitTorrent Engine (Fase 4):** Engine native Rust (kandidat utama: `librqbit`) dengan konfigurasi *download-only* (tanpa seeding/upload ke peer lain, langsung menutup sesi swarm begitu selesai 100%).
  - Bridge ke Kotlin menggunakan **UniFFI** (menghasilkan binding Kotlin idiomatik dengan dukungan Coroutines/callback).
  - Kompilasi native library (`.so`) via `cargo-ndk` untuk target `arm64-v8a` (produksi) dan `x86_64` (emulator).
  - Penyimpanan state antrean & riwayat di SQLite (`rusqlite` / `sqlx` atau Room di sisi Android — keputusan final ditetapkan di dokumen arsitektur Fase 1, prioritas satu sumber kebenaran di Rust agar state antrean atomik).
- **Android Layer (Kotlin + Jetpack Compose):**
  - Min SDK: **API 26 (Android 8.0)**, Target SDK: **API 35/36**.
  - UI: Jetpack Compose + Material 3 Expressive + Navigation Compose + Coil (thumbnail).
  - Background: Foreground Service (`dataSync` service type untuk Android 14+) + Notification Channels.
  - Storage: MediaStore API (API 29+) dengan kompatibilitas legacy terkelola untuk API 26–28, ditambah Storage Access Framework (SAF) untuk folder kustom.
  - Keamanan: Enkripsi cookie lokal menggunakan Android Keystore (`EncryptedSharedPreferences` / Tink / enkripsi AEAD di Rust dengan kunci dari Keystore). Tidak ada telemetri atau pengiriman data pengguna ke server eksternal.
- **Disiplin Rekayasa:**
  - Menerapkan prinsip `ponytail` (kode seminimal mungkin, tanpa abstraksi spekulatif, verifikasi runnable check pada logika non-trivial).
  - Pengujian unit/integrasi Rust (`cargo test`) untuk parser URL, downloader range/resume, dan extractor; pengujian Android/UI untuk alur utama.

### 4.3 Design Requirements
- **Sistem Desain:** Material 3 Expressive dengan **Dynamic Color (Material You)** serta dukungan Dark/Light mode otomatis mengikuti sistem.
- **Prinsip UX:** Ringan, cepat, bebas clutter, hierarki visual jelas, aksesibilitas dasar terjaga (kontras, touch target >= 48dp, label deskriptif).
- **Navigasi Utama (ringkas):**
  1. **Home / Grab:** Input paste URL, tombol cepat Batch/Sniffer, ringkasan unduhan aktif.
  2. **Queue / Downloads:** Daftar unduhan aktif, pause/resume/retry, kecepatan & progres.
  3. **Library:** Riwayat file terunduh dengan filter tipe (Semua, Video, Audio, Foto, File) & pencarian.
  4. **Settings:** Folder simpan, preset kualitas, manajemen plugin (`yt-dlp`/FFmpeg), Cookie Jar/Login, Auto-Update.
- **Dokumen Desain:** Detail token, tipografi, komponen, empty states, dan motion akan disusun menggunakan skill `impeccable` (`DESIGN.md`) sebelum implementasi layar UI.

---

## 5. Rencana Implementasi

### 5.1 Dependensi & Prasyarat Toolchain
- Rust toolchain (`rustup`, `cargo`), target `aarch64-linux-android` dan `x86_64-linux-android`, serta `cargo-ndk`.
- JDK 17+, Android SDK (API 26–35/36), Android NDK (r26/r27+).
- UniFFI CLI / Gradle task untuk generasi otomatis binding Kotlin.

### 5.2 Struktur Repositori Awal (Rencana)
```text
project_toothpick/
├── docs/
│   ├── PRD.md
│   └── DESIGN.md               # Disusun dengan skill impeccable
├── core/                       # Rust workspace (downloader, queue, extractors, uniffi)
│   ├── Cargo.toml
│   └── src/
└── android/                    # Proyek Android Gradle (Kotlin + Jetpack Compose)
    ├── app/
    └── gradle/
```

### 5.3 Estimasi Milestone Bertahap
- **Fase 1 (Pondasi & Direct Downloader):** Setup repo, pipeline build Rust-UniFFI-Android, multi-thread HTTP downloader, Queue/Foreground Service, MediaStore/SAF, UI dasar Home/Queue/Library.
- **Fase 2 (Share Sheet & Native Extractors):** Quick Bottom Sheet (`ACTION_SEND`), preset kualitas, native Rust extractors (TikTok, Reddit, X, Instagram, Threads, Facebook — video, audio, foto, carousel).
- **Fase 3 (Hybrid `yt-dlp` & `FFmpeg`):** Plugin manager on-demand, integrasi YouTube & 1000+ situs, muxing audio/video, audio-only, subtitle, metadata.
- **Fase 4 (Auth, Sniffer, BitTorrent No-Seed & Auto-Updater):** WebView Login + encrypted Cookie Jar, `cookies.txt` import, In-App WebView Media Sniffer (`.m3u8`/`.mpd`/media), BitTorrent/Magnet downloader mode download-only tanpa seeding, dan in-app Auto-Updater via GitHub Releases.

---

## 6. Risiko & Mitigasi

| Risiko | Dampak | Mitigasi |
|--------|--------|----------|
| Perubahan proteksi/obfuscation YouTube & medsos mematahkan extractor | Tinggi | Gunakan arsitektur Hybrid: `yt-dlp` on-demand dapat diperbarui independen di HP tanpa menunggu rilis APK; extractor Rust dirancang modular per platform agar cepat ditambal. |
| Pembatasan background process & Foreground Service di Android 14/15+ (OEM battery killer) | Tinggi | Gunakan Foreground Service tipe `dataSync` resmi, notifikasi persisten, state antrean persisten di SQLite agar unduhan bisa dilanjutkan otomatis jika proses dimatikan OS. |
| Ukuran APK membengkak karena native libs & FFmpeg/Python | Sedang | Pisahkan `yt-dlp` + `FFmpeg` sebagai plugin on-demand; build split APK per ABI (`arm64-v8a`); gunakan `opt-level = "z"`, LTO, dan strip simbol pada build release Rust. |
| Rate-limit atau akun pengguna terkena flag saat memakai cookies | Sedang | Jadikan fitur login/cookies 100% opsional dengan peringatan jelas; batasi concurrency per domain dan hormati header retry/rate-limit. |
| Kerentanan keamanan pada WebView Sniffer & penyimpanan cookies | Tinggi | Nonaktifkan akses file lokal (`setAllowFileAccess(false)`) pada WebView, isolasi sesi cookies, enkripsi Cookie Jar dengan Android Keystore, dan sediakan tombol hapus sesi 1-tap. |
| Kompleksitas FFI Rust ↔ Kotlin (kebocoran memori / crash ABI) | Sedang | Gunakan UniFFI (hindari JNI manual raw pointer), jaga batas FFI tetap kasar dan bersih (command + event stream), serta uji dengan `cargo test` dan Android instrumentation test. |
| Kecepatan unduh BitTorrent turun akibat mekanisme *tit-for-tat* karena tanpa seeding/upload | Sedang | Gunakan optimasi koneksi ke banyak peer/tracker & DHT sekaligus serta pemilihan piece prioritas; informasikan secara transparan di UI bahwa mode *No-Seed* dapat mengurangi prioritas pada swarm kecil/private tracker. |
| Server HTTP memblokir terlalu banyak koneksi paralel (HTTP 429/503) | Sedang | Terapkan *adaptive concurrency backoff*: mulai dengan segmen paralel optimal dan turunkan otomatis jumlah koneksi per domain bila server mengembalikan `429`/`503` atau tidak mendukung `Accept-Ranges`. |
