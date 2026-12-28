<div align="center">

# 🛡️ AritraShield

**Next-generation no-root Android Firewall, Dual-Lane Speed Booster & DNS AdBlocker.**

Built with **Kotlin 2.0**, **Jetpack Compose**, **Material 3 Expressive**, **Room**, and **Shizuku**.

[![Build & Release APK](https://github.com/Dipti926/AritraShield/actions/workflows/release.yml/badge.svg)](https://github.com/Dipti926/AritraShield/actions/workflows/release.yml)
[![Latest Release](https://img.shields.io/github/v/release/Dipti926/AritraShield?color=0ea5e9&label=Release)](https://github.com/Dipti926/AritraShield/releases)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--35)-10b981)](https://github.com/Dipti926/AritraShield)
[![Material 3 Expressive](https://img.shields.io/badge/UI-Material%203%20Expressive-6366f1)](https://m3.material.io/)

[Landing Page](https://dipti926.github.io/AritraShield/) · [Download v2.4.0](https://github.com/Dipti926/AritraShield/releases) · [Changelog](CHANGELOG.md) · [Report Bug](https://github.com/Dipti926/AritraShield/issues)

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
- **Android NDK `29.0.14206865`** + **Go `1.27+`** (builds `golib/` into `app/libs/netmerge.aar` via `scripts/build-go.sh`)
- **Gradle 8.10.2** (via included `./gradlew`)

### Build Commands
```bash
git clone https://github.com/Dipti926/AritraShield.git
cd AritraShield

# 1. Build Go bonding engine AAR (runs gomobile bind)
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/29.0.14206865"
./scripts/build-go.sh

# 2. Debug & Release APKs
./gradlew assembleDebug assembleRelease
```

APKs are output to `app/build/outputs/apk/`.

---

## 🗺️ Roadmap

- [x] **Stage 1 (`v1.0.0`):** Gradle setup, GitHub Actions CI/CD, Material 3 Expressive 4-tab UI, Room DB, DataStore, and working Shizuku per-app firewall.
- [x] **Stage 2 (`v2.0.0`):** Initial `VpnService`, `DualLaneNetworkManager`, and `DnsFilterEngine` wiring.
- [x] **Stage 3 (`v2.1.x`–`v2.2.0`):** Persistent signing keystore, pure pass-through mode, and NetCordon-style 3-state per-app firewall (**Allow** / **Soft Allow** / **Block**).
- [x] **Stage 4 (`v2.3.0`):** Replaced TUN/SOCKS5 bridge with the battle-tested MIT [`net-merge`](https://github.com/net-merge/android) Go bonding engine (`gVisor` + `tun2socks` + `android_setsocknetwork()`), automatic live speed-based weightage, per-family internet probes, QUIC flow balancing, 4 MB TCP `SO_SNDBUF` tuning, and instant IPv6→IPv4 fallback for CLAT/464XLAT cellular networks.

### Notes on Speed Bonding
- Works best on multi-connection workloads (browsing, video streaming segments, cloud uploads, torrents, ADM/1DM, and **Ookla Speedtest in Multi mode**).
- A single TCP connection stays on one lane at a time (splitting one connection across two links requires a remote aggregation server).
- Because there is no remote proxy or fake DNS server, strict Private DNS (e.g., NextDNS) works seamlessly.

---

## 🤝 Acknowledgements

- [net-merge/android](https://github.com/net-merge/android) (MIT) for the Go `gVisor` + `tun2socks` dual-lane bonding engine (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).
- [Shizuku](https://github.com/RikkaApps/Shizuku) by RikkaApps for non-root privileged API access.
- Inspired by [NetCordon](https://github.com/sachinmandawi/NetCordon) for the 3-state per-app firewall UX and the public [duolaneapp.com](https://duolaneapp.com/) feature design (Duolane itself is closed-source).
