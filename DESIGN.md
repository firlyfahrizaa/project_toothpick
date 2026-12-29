---
name: Toothpick
description: Native Android media and file downloader powered by Rust and Material 3 Expressive.
---

<!-- SEED: established with the user before implementation; re-run /impeccable document once there's code to capture the actual tokens and components. -->

# Design System: Toothpick

## Overview

**Creative North Star: "The Precision Pocket Instrument"**

Toothpick adalah aplikasi utilitas Android native dalam mode **Operate**: pengguna datang untuk mengeksekusi tugas cepat (menangkap tautan, memilih format, memantau kecepatan unduhan, mengambil file di Library) lalu kembali ke aktivitasnya. Karena itu, keakraban pola Material Design 3, kejelasan hierarki data, dan kecepatan respons jauh lebih penting daripada ornamentasi.

Antarmuka memanfaatkan **Material 3 Expressive** yang hangat, taktil, dan modern dengan **Dynamic Color (Material You)** pada Android 12+, disertai skema warna statis cadangan yang tetap tegas di Android 8–11. Mode Gelap dan Mode Terang dirancang setara sebagai skema kelas satu, memanfaatkan pelapisan permukaan tonal (*tonal surface hierarchy*) untuk memisahkan ruang kerja tanpa kebisingan garis pembatas berlebih.

**Key Characteristics:**
- Native Android murni dengan kepatuhan penuh pada gestur sistem (Predictive Back, edge-to-edge window insets).
- Kepadatan informasi presisi untuk data unduhan (kecepatan real-time, progres segmen, ukuran file, status antrean) memakai angka tabular agar tidak bergeser saat diperbarui.
- Interaksi bebas hambatan dari luar aplikasi melalui Quick Share Bottom Sheet yang ringkas dan dapat dieksekusi dalam 1 tap.
- Transisi cepat dan fungsional (150–250 ms) yang hanya menyampaikan perubahan status, bukan animasi dekoratif.

## Colors

Palet menggunakan peran warna semantik Material 3 agar otomatis beradaptasi antara Dynamic Color, Mode Terang, Mode Gelap, dan varian kontras tinggi.

### Primary
- **Dynamic Primary / Fallback Accent** (`[to be resolved during implementation]`): Digunakan khusus untuk aksi utama (tombol unduh utama, indikator progres aktif, tab terpilih, FAB).

### Secondary
- **Tonal Container Accent** (`[to be resolved during implementation]`): Digunakan untuk chip filter terpilih, tombol aksi sekunder (*filled tonal*), dan badge jumlah media pada WebView Sniffer.

### Tertiary
- **Status & Semantic Accents** (`[to be resolved during implementation]`): Warna semantik jelas untuk status antrean — aktif/berjalan, jeda (*paused*), selesai (*success*), peringatan (*rate-limit/no-seed notice*), dan gagal (*error*).

### Neutral
- **Layered Tonal Surfaces** (`surface`, `surfaceContainerLowest` hingga `surfaceContainerHighest`, `onSurface`, `onSurfaceVariant`, `outlineVariant` — `[to be resolved during implementation]`): Membentuk kedalaman antar layar utama, kartu antrean, bottom sheet, dan panel pengaturan baik pada Mode Terang maupun Mode Gelap.

### Named Rules
**The Restrained Accent Rule.** Warna aksen primer hanya muncul pada aksi utama, status aktif, dan indikator progres — tidak pernah sebagai hiasan latar belakang statis.
**The Semantic Role Rule.** Setiap warna UI wajib merujuk ke token peran `MaterialTheme.colorScheme`; dilarang menanam nilai hex mentah langsung pada composable layar.

## Typography

**Display & UI Font:** Roboto / System Sans (`[to be resolved during implementation]` — opsi font ekspresif ringan untuk headline/angka kecepatan dapat dievaluasi saat implementasi tema Material 3).
**Mono / Numeric Data:** Tabular numerals (`fontFeatureSettings = "tnum"`) untuk kecepatan unduhan (`MB/s`), persentase progres, ukuran file, dan ETA agar nilai yang berubah tiap detik tidak bergetar secara horizontal.

**Character:** Satu keluarga sans yang jernih, mudah dipindai pada kepadatan data tinggi, dan selalu menggunakan satuan `sp` agar mengikuti skala font sistem Android.

### Hierarchy
- **Headline / Title** (`headlineSmall`, `titleLarge`, `titleMedium` — `[to be resolved during implementation]`): Judul layar di Top App Bar, judul media pada Quick Bottom Sheet, dan nama file pada kartu unduhan.
- **Body** (`bodyLarge`, `bodyMedium` — `[to be resolved during implementation]`): URL, deskripsi status, pesan error yang dapat ditindaklanjuti, dan konten pengaturan.
- **Label** (`labelLarge`, `labelMedium`, `labelSmall` — `[to be resolved during implementation]`): Label tombol, chip resolusi/format (`1080p`, `MP3`, `MP4`), metadata ukuran/kecepatan, dan label navigasi.

### Named Rules
**The Tabular Telemetry Rule.** Seluruh metrik live (kecepatan, progres, ukuran, jumlah segmen, jumlah peer) wajib memakai `tnum` dan tidak pernah menggunakan font display.

## Layout

- **Edge-to-Edge Penuh:** Seluruh layar menggambar di belakang status bar dan navigation bar dengan penerapan `WindowInsets` (status bar, navigation bar, cutout, IME keyboard) sehingga input dan tombol bawah tidak pernah tertutup.
- **Navigasi Adaptif:** Menggunakan Material 3 **Navigation Bar** (4 tujuan: *Grab*, *Queue*, *Library*, *Settings*) pada layar kompak (ponsel), dan beralih ke **Navigation Rail** pada layar lebar/tablet/landscape.
- **Quick Share Bottom Sheet:** ModalBottomSheet Material 3 dengan tinggi adaptif — menampilkan ringkasan media (thumbnail, judul, sumber), preset 1-tap, dan ekspansi progresif untuk memilih resolusi, audio-only, subtitle, atau item carousel tanpa berpindah layar.
- **Ritme Spasial:** Grid dasar 4 dp / 8 dp (`[to be resolved during implementation]`), target sentuh minimum 48×48 dp dengan jarak antar target >= 8 dp.

## Elevation & Depth

Toothpick menggunakan **pelapisan permukaan tonal (*tonal elevation*)** sebagai bahasa kedalaman utama — kartu antrean, bar input, dan sheet dibedakan melalui tingkat container (`surfaceContainerLow` -> `surfaceContainer` -> `surfaceContainerHigh`), bukan drop shadow berat. Bayangan halus standar Material 3 hanya muncul pada permukaan mengambang fungsional seperti FAB dan Modal Bottom Sheet.

### Named Rules
**The Tonal Layering Rule.** Permukaan statis rata dan dipisahkan lewat kontras tonal, bukan border tebal atau bayangan dekoratif.

## Shapes

Mengikuti skala bentuk Material 3 Expressive yang ramah sentuhan namun tetap rapi:
- Kartu antrean, kartu Library, dan wadah input menggunakan sudut membulat menengah-besar (`[to be resolved during implementation]`, kisaran 16–24 dp).
- Chip format/filter, badge status, dan tombol aksi menggunakan bentuk pill atau sudut membulat konsisten (`[to be resolved during implementation]`).
- Bottom sheet menggunakan sudut atas membulat besar (28 dp standar Material 3) dengan drag handle yang jelas.

## Do's and Don'ts

### Do:
- **Do** hormati *Predictive Back gesture* dan tombol Back sistem di setiap layar, bottom sheet, dan WebView Sniffer.
- **Do** sediakan status lengkap di setiap komponen interaktif (default, pressed, disabled, loading skeleton, error dengan aksi retry, dan empty state yang memandu aksi pertama).
- **Do** gunakan *Snackbar* dengan aksi (misal *Undo*, *Open*, *Retry*) untuk umpan balik sementara, bukan Toast untuk aksi penting.
- **Do** uji seluruh layar pada Mode Gelap, Dynamic Color, dan `font_scale = 1.3` melalui emulator/perangkat Android asli.
- **Do** hormati pengaturan *Remove animations* Android dengan transisi crossfade/instan.

### Don't:
- **Don't** meniru pola iOS (Cupertino switch/dialog, bottom bar ponsel dipaksa mentah di tablet, atau tombol back yang mengabaikan gestur sistem).
- **Don't** memasang animasi pembuka berantai (*orchestrated page-load*) atau spinner besar di tengah layar saat memuat daftar (gunakan skeleton/progressive state).
- **Don't** menumpuk lebih dari satu FAB pada satu layar atau menaruh dialog modal untuk alur yang bisa diselesaikan secara inline/bottom sheet.
- **Don't** meng-hardcode warna hex atau ukuran `px` tetap pada layar Compose.
