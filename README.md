<div align="center">

<img src="docs/assets/toothpick-icon.png" alt="Toothpick Icon" width="128" height="128" />

# Toothpick

**Native Android Media, Social & Torrent Downloader**

*Rust Core · Jetpack Compose Material 3 Expressive · Hybrid yt-dlp + FFmpeg · Local Media Processing*

[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--35)-3DDC84?logo=android&logoColor=white)](android/)
[![Rust](https://img.shields.io/badge/Rust-Core%20%2B%20UniFFI%200.28-000000?logo=rust&logoColor=white)](core/)
[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)](android/)
[![BitTorrent](https://img.shields.io/badge/BitTorrent-Strict%20No--Seed-1E88E5)](#features)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

</div>

---

## Overview

**Toothpick** is an Android downloader with a native **Rust** core (`toothpick-core`) and a **Jetpack Compose (Material 3 Expressive)** UI. Downloads, transcoding and BitTorrent transfers run on the phone. Some anonymous link checks use third-party services; see [Privacy & Security](#privacy--security).

## Features

- **Multi-Segment Rust Download Engine** — 8–16 parallel HTTP/HTTPS segments with work-stealing, automatic `Content-Range` guard (seamless single-stream fallback when CDNs ignore byte ranges), SQLite WAL persistent queue, pause/resume, and real-time speed/progress telemetry.
- **Native Fast Extractors + Hybrid yt-dlp Engine** — Instant native Rust extraction (~250–400ms) for public and authenticated social posts, backed by bundled `yt-dlp` + QuickJS + FFmpeg for 1,000+ sites, high-speed concurrent fragments (`-N 8`), and MP3 transcoding (320 / 192 / 128 kbps).
- **Accurate Media Classification & HD Default** — Automatically defaults to the highest available HD resolution while preserving lower-resolution options (including 60fps vs 30fps tiers). Distinguishes photo carousels (with optional background audio), video posts (with **With Audio** / **No Audio (Muted)** toggle), and audio-only downloads.
- **TikTok Live Photo → Video + Sound** — Extracts authentic per-slide `live_images` motion clips and renders them on-device via FFmpeg with a **3s–60s duration slider**, **Pause (1s)** vs **Loop** playback styles, and raw photo carousel mode.
- **YouTube Community Posts & Videos** — Downloads YouTube videos/Shorts (up to 4K + 3 MP3 bitrates) and Community Posts (`/post/` & `/community?lb=`) with original HD FIFE (`=s0`) image resolution and attached video detection.
- **Multi-Account Encrypted Cookies** — Built-in WebView login with automatic credential detection & auto-save, Android Keystore **AES-256-GCM** encryption at rest, platform-prefixed username labels (`IG : user`, `FB : user`, `X : user`, etc.), **Auto** multi-account fallback, and manual account selection for private accounts and private groups.
- **All-Platform In-App Preview** — Smooth Media3 **ExoPlayer** video preview and cached high-resolution image preview before downloading.
- **Strict No-Seed BitTorrent** — Magnet & `.torrent` support via `librqbit` with selective file picking and upload/seeding strictly disabled.
- **Clean Material 3 Expressive UI** — Portrait-locked layout, Dynamic Color, adaptive + Material You monochrome launcher icon, Library multi-select delete with storage cleanup toggle, and swipe-to-dismiss Undo Snackbar.

## Supported Platforms

| Platform | Video (HD + Qualities) | Photo / Carousel | Audio Only | Private Account / Group | Special Support |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **YouTube** | ✅ | ✅ (Posts) | ✅ (3 MP3 tiers) | ✅ | InnerTube fast probe, Community Posts, Muted video |
| **TikTok** | ✅ (No-WM) | ✅ | ✅ (Sound) | ✅ | Live Photo → Video + Sound (`Pause 1s` / `Loop` + slider) |
| **Instagram** | ✅ (Reels/Video) | ✅ (Carousel + Audio) | ✅ | ✅ | Authenticated `/api/v1/media/{id}/info/` for private accounts |
| **Facebook** | ✅ (HD/SD) | ✅ | — | ✅ | Private profiles & private group posts/carousels |
| **Threads** | ✅ | ✅ (Original HD) | ✅ | ✅ | High-res original media & private followed accounts |
| **X / Twitter** | ✅ (Bitrate tiers) | ✅ (`:orig`) | — | ✅ | Protected accounts via authenticated GraphQL fallback |
| **Reddit** | ✅ | ✅ (Gallery) | ✅ | ✅ | No-login public JSON + authenticated private subreddits |
| **Direct / Web / Magnet** | ✅ | ✅ | ✅ | — | Multi-segment HTTP(S) & strict No-Seed BitTorrent |

## Architecture

```mermaid
flowchart LR
    UI["Jetpack Compose UI\n(Material 3 Expressive + ExoPlayer)"]
    Repo["DownloadRepository\n(Multi-Account Auto-Fallback & Queue)"]
    Auth["CookieJarManager\n(Keystore AES-256-GCM)"]
    Rust["toothpick-core (Rust + UniFFI)\nExtractors · Multi-Segment HTTP · SQLite WAL · librqbit"]
    Hybrid["YtdlpEngine (Kotlin)\nyoutubedl-android · QuickJS · FFmpeg"]

    UI --> Repo
    Repo --> Auth
    Repo --> Rust
    Repo --> Hybrid
```

## Project Structure

```text
project_toothpick/
├── core/                         # Rust core library (toothpick-core, UniFFI 0.28)
│   └── src/
│       ├── downloader.rs         # Multi-segment HTTP/HTTPS downloader + Content-Range guard
│       ├── store.rs              # SQLite WAL persistent download queue
│       ├── torrent.rs            # Strict No-Seed BitTorrent engine (librqbit)
│       └── extractors/           # Native extractors (youtube, tiktok, meta, twitter, reddit)
├── android/                      # Native Android app (Kotlin + Jetpack Compose)
│   └── app/src/main/
│       ├── java/com/toothpick/downloader/
│       │   ├── auth/             # Multi-account AES-256-GCM CookieJarManager
│       │   ├── data/             # DownloadRepository & MediaStore exporter
│       │   ├── hybrid/           # YtdlpEngine & on-device FFmpeg Live Photo renderer
│       │   ├── service/          # Foreground download service & notifications
│       │   └── ui/               # Grab, Queue, Library, Settings, MediaPreview, WebViewLogin
│       └── res/                  # Adaptive + Material You monochrome launcher icons
├── scripts/
│   └── build_rust.ps1            # Builds arm64-v8a & x86_64 .so + generates UniFFI Kotlin bindings
└── docs/
    └── PRD.md                    # Product Requirements Document
```

## Building from Source

### Prerequisites

- **Rust** toolchain with Android targets (`aarch64-linux-android`, `x86_64-linux-android`) and `cargo-ndk`
- **Android SDK** (API 35) & **Android NDK** (`28.x`)
- **JDK 17+**

### 1. Run Rust Unit Tests

```powershell
cargo test --locked --manifest-path core/Cargo.toml --lib
```

### 2. Build Rust Native Libraries & UniFFI Bindings

```powershell
# Windows
.\scripts\build_rust.ps1
```

```bash
# Linux / macOS / Cloud
./scripts/build_rust.sh
# Or generate UniFFI Kotlin bindings without Android NDK:
./scripts/build_rust.sh --bindings-only
```

### 3. Run Android unit tests without packaging an APK

After generating the Kotlin bindings, run the following from `android/`:

```powershell
.\gradlew.bat :app:testReleaseUnitTest
```

On Linux/macOS use `./gradlew :app:testReleaseUnitTest`. Add `--offline` only when dependencies are already cached. JVM unit tests do not exercise the Android native library, MediaStore, WebView, or real device processes. Regenerate the Android native libraries after Rust changes before testing on a device.

### 4. Build Android Debug APK

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

The APK is output to `android/app/build/outputs/apk/debug/app-debug.apk`.

### Release Build (`arm64-v8a`)

```powershell
.\scripts\build_rust.ps1 -Release -Targets arm64-v8a
cd android
.\gradlew.bat :app:assembleRelease -Ptoothpick.abis=arm64-v8a
```

## Privacy & Security

- **Anonymous link checks:** TikWM can receive a TikTok URL without its query or fragment. If first-party extraction fails, FxTwitter/VxTwitter can receive an X status ID and rxddit can receive a Reddit post path. These services can see the requesting IP address. Do not submit confidential links as anonymous lookups.
- **Engine updates:** Opening the app or its share sheet initializes yt-dlp and FFmpeg in the background. Toothpick checks the official yt-dlp GitHub release on cold start and on return to the foreground, skipping repeat checks for one minute after success. The check sends no media URL or account cookies. Updates are verified against the release asset's size and SHA-256 digest and installed between jobs. Offline, the bundled or previously installed engine remains available. To change channels, select Stable (default) or Nightly in Settings and tap **Update yt-dlp now**. FFmpeg and QuickJS ship with the APK.
- **Account-based link checks:** The native extractor skips those helpers for all attempts, including anonymous retries within the same account flow. Platform endpoints, CDNs and yt-dlp may still make network requests.
- **Session storage:** Saved cookie jars are encrypted with Android Keystore AES-256-GCM. yt-dlp needs a temporary plaintext file in private cache; the app removes it after use and cleans up leftovers at startup. The native queue keeps sensitive request headers in memory only. Source URLs (including signed query parameters) can still appear in the native queue.

## Recovery and file removal

- Native transfers that require session headers need a fresh link check after process death. New torrent jobs retain the selected file indices; older records cannot recover a selection that was never stored.
- yt-dlp and FFmpeg jobs support cancellation, not pause/resume. Their history is separate from the native queue. Interrupted jobs are marked failed after a restart, not automatically restarted.
- Removing a library entry without deleting files leaves the media intact. Public copies are tracked by exact export URI, not by title. Copies exported before this change have no recorded URI and must be removed manually from Downloads.

## License

This project is licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE) for details.

---

<div align="center">
Made with ❤️ by <a href="https://github.com/firlyfahrizaa">firlyfahriza</a> · Built with Rust & Jetpack Compose
</div>
