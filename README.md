<p align="center">
  <img src="docs/assets/hero-banner.jpg" alt="Forged Alliance ARM64 Vulkan Port" width="100%" />
</p>

<p align="center">
  <b>English</b> ·
  <a href="README.ru.md">Русский</a> ·
  <a href="https://tsifrokayf.github.io/ForgedAlliance-Android/">Project Website</a> ·
  <a href="https://github.com/Tsifrokayf/ForgedAlliance-Android/releases/latest">Download ForgedAlliance-arm64.apk</a> ·
  <a href="https://pay.cloudtips.ru/p/d783fec6">Support the Port</a>
</p>

<p align="center">
  <a href="https://github.com/Tsifrokayf/ForgedAlliance-Android/releases/latest"><img src="https://img.shields.io/github/v/release/Tsifrokayf/ForgedAlliance-Android?style=flat-square&color=38bdf8&label=Release" alt="Latest Release" /></a>
  <a href="https://github.com/Tsifrokayf/ForgedAlliance-Android/releases"><img src="https://img.shields.io/github/downloads/Tsifrokayf/ForgedAlliance-Android/total?style=flat-square&color=22c55e&label=Downloads" alt="Downloads" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0-f59e0b?style=flat-square" alt="AGPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Arch-ARM64%20Vulkan-0ea5e9?style=flat-square" alt="ARM64 Vulkan" />
  <img src="https://img.shields.io/badge/Languages-EN%20%2F%20RU-64748b?style=flat-square" alt="EN / RU" />
</p>

# ForgedAlliance-Android (Unofficial Modified Community Build)

> **AGPL-3.0 / LEGAL.md Notice:** This is an **unofficial, modified community Android build** (`ForgedAlliance-Android`, modified from [Draiget/scfa-re](https://github.com/Draiget/scfa-re) on 2026-12-28..29 by Tsifrokayf). It is **not** an official `scfa-re` release — official releases are published at [Draiget/scfa-re/releases](https://github.com/Draiget/scfa-re/releases). This APK contains **only the open-source engine binaries** (~93 MB) with zero bundled Forged Alliance or FAF game assets.

A native C++23 ARM64 Vulkan Android build for **Supreme Commander: Forged Alliance**, built on the open-source reconstructed engine [Draiget/scfa-re](https://github.com/Draiget/scfa-re) with automatic [Forged Alliance Forever (FAF)](https://www.faforever.com/) downloads.

This build adds direct in-app Steam downloads, automatic in-app FAF data downloads directly from FAF servers, a real 2-scene AI bot benchmark with dynamic Auto-60 FPS scaling, an in-game hardware FPS/temperature overlay inside Griff's touch menu, full English and Russian localization, and one-tap in-app GitHub self-updates.

---

## Screenshots

<p align="center">
  <img src="docs/assets/showcase-gameplay.jpg" alt="Real Xiaomi Pad 5 Gameplay, Glass Launcher, Griff Keys Menu, and Setup Hub" width="100%" />
</p>

---

## Key Features & Additions

- **Native ARM64 Vulkan Engine (No Emulation / No Wine / No Box64):** Reconstructed C++20 engine running natively on ARM64 GPUs (Adreno, Mali, Xclipse) with Adreno rendering fixes and mobile memory optimizations.
- **Direct In-App Steam Downloader (SteamPipe):** Sign in via Steam QR code or credentials (with Steam Guard / 2FA) right inside the app to download your owned Forged Alliance depot (`AppID 9420`) over multi-stream CDN with pause, resume, background notification, and automatic SHA-1 chunk verification.
- **4 Ways to Supply Game Assets:**
  1. **Download via Steam** directly on the device (no PC required).
  2. **PC Wi-Fi Transfer** via QR code or PIN (also syncs custom maps and UI mods).
  3. **Local Folder or Archive Import** (`ZIP`, `7Z`, `RAR`) directly from device storage.
  4. **Automatic FAF Data Downloader:** Downloads official FAF patch archives directly from FAF servers on first launch, with one-tap updates anytime (no copyrighted game data bundled in the APK).
- **Live 2-Scene AI Bot Benchmark & Dynamic Auto-60 FPS:** Runs two real GPU-bound Seton's Clutch bot battles (~92 T1/T2 units, then ~230 T3 units + navy + 4 Experimentals), computes average FPS and 1% lows, and configures graphics preset + render scale + dynamic FPS governor to keep gameplay smooth.
- **Griff Touch HUD & Live Hardware Telemetry:** Includes mobile command rail, quick keys menu, and toggleable `FPS & Temp` (`FPS`, frame time ms, battery/SoC °C, battery %) alongside `Auto 60 FPS` right inside Griff's `Keys -> Camera & Game` menu.
- **Full English & Russian Localization:** Every screen (Setup Hub, Steam Downloader, Background Service Notifications, In-App Updater, Glass Launcher, and In-Game UI) switches cleanly between English and Russian. Switching `RU / EN` in Setup automatically updates the in-game language as well.
- **In-App GitHub Self-Updater:** Both the in-game Launcher notification bell and the Setup screen check `Tsifrokayf/ForgedAlliance-Android` releases, download `ForgedAlliance-arm64.apk` directly inside the app with a progress dialog, and launch the system installer.

---

## AI Bot Benchmark & Auto-60 FPS

<p align="center">
  <img src="docs/assets/showcase-benchmark.jpg" alt="2-Scene AI Bot Benchmark and Xiaomi Pad 5 Auto-60 FPS Results" width="100%" />
</p>

Measured on **Xiaomi Pad 5 (`nabu`, Snapdragon 860 / Adreno 640, 2560x1600)**:

| Benchmark Scenario | Default Medium | After Auto-60 FPS | Improvement |
| --- | ---: | ---: | ---: |
| **Scene 1: Normal Battle** (~92 T1/T2 tanks, shields, air) | 28.9 FPS | **39.7 FPS** | **+37%** |
| **Scene 1: 1% Low** | 14.3 FPS | **24.4 FPS** | **+71%** |
| **Scene 2: Heavy Battle** (~230 T3 + Navy + 4 Experimentals) | 22.5 FPS | **32.4 FPS** | **+44%** |
| **Scene 2: 1% Low** | 9.6 FPS | **13.8 FPS** | **+44%** |
| **Skirmish Gameplay Start** | 48.0 FPS | **60.0 FPS** (16.7 ms) | **Locked 60** |

You can launch the benchmark from the top bar waveform icon in the Glass Launcher, or toggle **Auto 60 FPS** and **FPS & Temp** live during any match via Griff's `Keys -> Camera & Game`.

---

## Installation

1. Download **`ForgedAlliance-arm64.apk`** from the [Latest Release](https://github.com/Tsifrokayf/ForgedAlliance-Android/releases/latest) (or from the [Project Website](https://tsifrokayf.github.io/ForgedAlliance-Android/)).
2. Install the APK on any **ARM64** device with **Vulkan 1.1+** and at least **4 GB** of free storage.
3. Open **Forged Alliance**. On the Setup screen, pick your language (`EN` / `RU`) in the top-right corner.
4. Supply the base game assets from your legal copy of **Supreme Commander: Forged Alliance** using any option:
   - **Download via Steam:** Sign in with QR or password, and the app downloads and verifies the base assets directly.
   - **PC Wi-Fi Transfer:** Pair with your desktop scfa-re build via QR code or PIN.
   - **Local Import:** Point to a folder or a `.zip` / `.7z` / `.rar` archive containing your FA installation.
5. Tap **Download FAF Files** to fetch official FAF patch data from FAF servers, then tap **Play**.

> **Note:** No copyrighted original Forged Alliance or FAF game assets are distributed in this repository or APK. The APK contains engine code only (~93 MB); you must own a legitimate copy of *Supreme Commander: Forged Alliance*.

---

## Updating

- **Automatic In-App Update:** When a new release is published here, both the Launcher update bell and the Setup screen offer a direct in-app download of `ForgedAlliance-arm64.apk` with progress tracking and system install prompt.
- **FAF Game Updates:** Tap **Update FAF Files** on the Setup screen to fetch the newest `FAForever/fa` patch.
- **Upstream Engine Sync:** Engine improvements from [Draiget/scfa-re](https://github.com/Draiget/scfa-re) are tracked and merged cleanly via [`sync_upstream.sh`](sync_upstream.sh) and GitHub Actions.

---

## Building from Source

Requires CMake, Ninja, Android NDK (r27+), Android SDK (API 35), and JDK 17+:

```bash
git clone https://github.com/Tsifrokayf/ForgedAlliance-Android.git
cd ForgedAlliance-Android

# Configure & build native ARM64 libraries
cmake --preset release-android-arm64
cmake --build build/release-android-arm64 --target scfa_client scfa_import -j$(nproc)
cp -R data/scfa/* build/release-android-arm64/scfa/

# Build release APK
cd android
./gradlew assembleRelease -PscfaBuildDir=build/release-android-arm64 -PscfaVersion=2026.12.100
```

---

## Credits & License

- **Reconstructed Engine Base:** [Draiget/scfa-re](https://github.com/Draiget/scfa-re) and contributors
- **FAF Community & Lua Game Code:** [Forged Alliance Forever (FAForever/fa)](https://github.com/FAForever/fa)
- **ARM64 Port, SteamPipe Downloader, Benchmark & UI Enhancements:** [Tsifrokayf](https://github.com/Tsifrokayf)
- **Support Development:** [Donate via CloudTips](https://pay.cloudtips.ru/p/d783fec6)

This project is licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)**, matching `scfa-re`. See [LICENSE](LICENSE) for full terms. *Supreme Commander: Forged Alliance* is a trademark of its respective rights holders; this project is an independent open-source engine port and is not affiliated with or endorsed by Square Enix or Gas Powered Games.
