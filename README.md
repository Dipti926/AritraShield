<div align="center">

# 🛡️ AritraShield

**Next-generation no-root Android Firewall, Dual-Lane Speed Booster & DNS AdBlocker.**

Built with **Kotlin 2.0**, **Jetpack Compose**, **Material 3 Expressive**, **Room**, and **Shizuku**.

[![Build & Release APK](https://github.com/Dipti926/AritraShield/actions/workflows/release.yml/badge.svg)](https://github.com/Dipti926/AritraShield/actions/workflows/release.yml)
[![Latest Release](https://img.shields.io/github/v/release/Dipti926/AritraShield?color=0ea5e9&label=Release)](https://github.com/Dipti926/AritraShield/releases)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--35)-10b981)](https://github.com/Dipti926/AritraShield)
[![Material 3 Expressive](https://img.shields.io/badge/UI-Material%203%20Expressive-6366f1)](https://m3.material.io/)

[Landing Page](https://dipti926.github.io/AritraShield/) · [Download v2.1.0](https://github.com/Dipti926/AritraShield/releases) · [Changelog](CHANGELOG.md) · [Report Bug](https://github.com/Dipti926/AritraShield/issues)

</div>

---

## ✨ Highlights (Stage 1 — `v1.0.0`)

AritraShield delivers a unified privacy & connectivity hub on Android **without requiring root access**:

- **🔥 Per-App Shizuku Firewall** *(NetCordon-inspired)*
  - Real-time app list with async icons powered by **Coil**.
  - Independent **Wi-Fi** and **Mobile Data** allow/block pill toggles with spring physics.
  - Filter chips (*All*, *User*, *System*, *Blocked*, *Allowed*), live search, and bulk actions (*Block All Background*, *Reset Rules*, *Export/Import JSON*).
  - Enforces UID restrictions asynchronously off the main thread via **Shizuku** (`cmd netpolicy`, `cmd connectivity`, and `iptables` fallback when running as root UID 0).
  - Persistent rule storage backed by **Room** and synced reactively with `StateFlow`.

- **🚀 Speed Booster UI** *(Duolane-inspired)*
  - **Dual-Lane Aggregation (Wi-Fi + Cellular)** master toggle.
  - Segmented routing modes: **Smart Balance**, **Speed Boost**, and **Failover**.
  - Live interface cards showing link speed, local IP, signal strength bar, active streams, and data usage.
  - Built-in speed benchmark trigger.

- **🚫 AdBlocker & Settings**
  - Master DNS Ad & Tracker Blocker toggle with blocked/allowed counters.
  - Live DNS query log viewer color-coded **green/red** with one-tap **Whitelist / Blacklist** toggle.
  - Blocklist manager preloaded with **StevenBlack Unified**, **AdGuard DNS Filter**, **EasyList Mobile**, plus custom URL support.
  - Theme switcher (**System / Light / Dark / AMOLED Black**), **Dynamic Color**, battery optimization shortcut, and live **Shizuku diagnostics**.

- **🧩 Stage 2 Ready Architecture**
  - Clean [`NetworkEngineRepository`](app/src/main/java/com/aritrashield/app/data/repository/NetworkEngineRepository.kt) interface exposing `StateFlow` streams for VPN status, live speeds, DNS logs, and Dual-Lane stats so Stage 2 can drop in the unified `VpnService` engine seamlessly.

---

## 🏗️ Architecture

```
com.aritrashield.app
├── AritraShieldApp.kt                 # DI wiring & Coil AppIconFetcher
├── MainActivity.kt                    # Edge-to-edge host & Shizuku lifecycle
├── data/
│   ├── local/                         # Room DB (AppRule, DnsLog, Blocklist)
│   ├── prefs/                         # DataStore Preferences
│   ├── model/                         # Domain models & UI state enums
│   └── repository/                    # NetworkEngineRepository + Stage 1 placeholder
├── firewall/
│   ├── ShizukuFirewallManager.kt      # Shizuku binder, async shell runner & JSON I/O
│   ├── InstalledAppsRepository.kt     # PackageManager query merged with Room rules
│   └── AppIconFetcher.kt              # Custom Coil Fetcher for app icons
└── ui/
    ├── theme/                         # Material 3 Expressive colors, shapes, typography
    ├── components/                    # Spring pill toggles, banners, status pills
    ├── navigation/                    # 4-tab Bottom Navigation Bar & NavHost
    ├── dashboard/                     # Hero Start/Stop & dual-speed overview
    ├── firewall/                      # Searchable NetCordon-style app firewall
    ├── booster/                       # Duolane-style Dual-Lane Speed Booster
    └── adblock/                       # DNS logs, blocklists, theme & diagnostics
```

---

## 🛠️ Building from Source

### Prerequisites
- **JDK 17** or newer
- **Android SDK 35** (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`)
- **Android NDK `29.0.14206865`** (builds vendored `hev-socks5-tunnel`)
- **Gradle 8.10.2** (via included `./gradlew`)

### Build Commands
```bash
git clone https://github.com/Dipti926/AritraShield.git
cd AritraShield

# Debug APK
./gradlew assembleDebug

# Release APK
./gradlew assembleRelease
```

APKs are output to `app/build/outputs/apk/`.

---

## 🗺️ Roadmap

- [x] **Stage 1 (`v1.0.0`):** Gradle setup, GitHub Actions CI/CD, Material 3 Expressive 4-tab UI, Room DB, DataStore, and working Shizuku per-app firewall.
- [x] **Stage 2 (`v2.0.0`):** Unified `VpnService`, `DualLaneNetworkManager`, and `DnsFilterEngine` wiring.
- [x] **Stage 3 (`v2.1.0`):** Full-tunnel native `hev-socks5-tunnel` + async local SOCKS5 dual-lane proxy, real per-connection Wi-Fi + Mobile Data bonding, Private DNS compatibility fix, IPv4/CLAT `AAAA` suppression, DNS response cache, batched Room logging, persisted overrides, and accurate per-lane speed counters.

### Notes on Private DNS & Speed
- Opportunistic Private DNS ("Automatic") falls back cleanly when AritraShield is active. **Strict** Private DNS hostname mode works through the tunnel but bypasses AritraShield's local DNS AdBlocker.
- Single TCP connections stay on one lane; multi-connection workloads (browsing, streaming segments, parallel downloads) benefit from both lanes.

---

## 🤝 Acknowledgements

- [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) (MIT) by heiher for the native userspace lwIP TUN-to-SOCKS5 tunnel.
- [Shizuku](https://github.com/RikkaApps/Shizuku) by RikkaApps for non-root privileged API access.
- Inspired by [NetCordon](https://github.com/sachinmandawi/NetCordon) for per-app firewall UX and the public [duolane-app](https://github.com/duolaneapp/duolane-app) README/UX concepts (Duolane itself is closed-source).
