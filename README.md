<div align="center">

<img src="docs/assets/banner.jpg" alt="AritraShield Banner — No-Root Android Firewall, Dual-Lane Speed Booster & DNS AdBlocker" width="100%" />

<br />

# 🛡️ AritraShield

**Next-generation no-root Android Firewall, Dual-Lane Speed Booster & Hybrid DNS AdBlocker.**

*Built with Kotlin 2.0, Jetpack Compose, Material 3 Expressive, Room, Shizuku, and a native Go `gVisor` + `tun2socks` bonding engine.*

<p>
  <a href="https://github.com/Dipti926/AritraShield/actions/workflows/release.yml"><img src="https://github.com/Dipti926/AritraShield/actions/workflows/release.yml/badge.svg" alt="Build & Release APK" /></a>
  <a href="https://github.com/Dipti926/AritraShield/releases/latest"><img src="https://img.shields.io/github/v/release/Dipti926/AritraShield?color=0ea5e9&label=Release&style=flat-square" alt="Latest Release" /></a>
  <a href="https://github.com/Dipti926/AritraShield/releases"><img src="https://img.shields.io/github/downloads/Dipti926/AritraShield/total?color=10b981&label=Downloads&style=flat-square" alt="Total Downloads" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%E2%80%9315%20(API%2026--35)-10b981?style=flat-square&logo=android&logoColor=white" alt="Android 8.0-15" />
  <img src="https://img.shields.io/badge/UI-Material%203%20Expressive-6366f1?style=flat-square" alt="Material 3 Expressive" />
  <img src="https://img.shields.io/badge/Engine-Go%20%2B%20gVisor-00ADD8?style=flat-square&logo=go&logoColor=white" alt="Go gVisor" />
  <a href="https://github.com/Dipti926"><img src="https://img.shields.io/badge/Owner-Dipti926-38bdf8?style=flat-square&logo=github&logoColor=white" alt="Owner Dipti926" /></a>
</p>

**[🌐 Landing Page](https://dipti926.github.io/AritraShield/)** · **[⬇️ Download the latest release](https://github.com/Dipti926/AritraShield/releases/latest)** · **[📋 Changelog](CHANGELOG.md)** · **[✉️ Report Bug / Contact](https://github.com/Dipti926/AritraShield/issues)**

</div>

---

## 📱 Screenshots

<div align="center">
  <table>
    <tr>
      <td align="center" width="50%">
        <img src="docs/assets/screenshot-booster.jpg" alt="AritraShield Speed Booster UI" width="260" /><br />
        <sub><b>Speed Booster Tab</b> — Live Wi-Fi + Cellular Dual-Lane UI</sub>
      </td>
      <td align="center" width="50%">
        <img src="docs/assets/screenshot-speedtest.jpg" alt="Fast.com 410 Mbps Download Benchmark" width="260" /><br />
        <sub><b>Real Benchmark</b> — 410 Mbps down / 120 Mbps up (IPv6 redacted)</sub>
      </td>
    </tr>
  </table>
</div>

---

## ✨ Key Features

AritraShield brings three flagship networking & privacy tools together on Android **without requiring root access**:

### ⚡ Network Merge
- Uses **Wi-Fi and mobile data together** through a native Go engine (`golib/`, ported from [net-merge](https://github.com/net-merge/net-merge)). Each connection goes out over one network, so downloads and pages with many connections get faster; a single connection does not.
- **Smart Merge** (default), **Max Speed**, **Stable** (failover) and **Battery Saver**.

### 🛡️ No-root Firewall
- Per app: **Block**, **Wi-Fi only**, **mobile data only**, enforced inside the VPN on Android 10+.
- With **Shizuku**: system-level blocking (Android 13+) and **Soft Allow** (foreground only).
- Search, filters, bulk actions, JSON export and import.

### 🚫 Ad blocking
- DNS filtering inside the app, with **hosts files** and filter lists from an `https://` URL or a file on the phone.
- Optional system-wide Private DNS through Shizuku, query log and per-domain allow or block.

### 🎨 Glass interface & Signed Updates
- **Glass** cards and frosted tab bar, **Dynamic Color**, `24dp`–`28dp` rounded cards, spring pill toggles, edge-to-edge layout, and **AMOLED Black** mode.
- **Persistent Signing Keystore:** Both debug and release APKs from `v2.1.1+` share the exact same certificate (`SHA-256: ad936ff6dcd80928cf5b38dff7dcde61d8247de27f199d266877bd5fc62d8f1d`), so new releases always install directly over your current app.

---

## 🏗️ Download & Install

Get the APK from the [latest release](https://github.com/Dipti926/AritraShield/releases/latest). The `release` build is the one to install.

> Speed tests that open many connections (**Fast.com**, **Ookla Multi**) show the merged speed. Single-connection tests cannot; use **Stable** mode if one fails.

---

## 🧩 Architecture

```text
AritraShield/
├── app/
│   ├── libs/netmerge.aar                  # Compiled Go gVisor + tun2socks + dnsblock engine
│   └── src/main/java/com/aritrashield/app/
│       ├── data/                          # Room DB (v2), DataStore prefs, models, Repository
│       ├── engine/                        # AritraShieldVpnService, DualLaneNetworkManager, DnsFilterEngine
│       ├── firewall/                      # ShizukuFirewallManager (3-state + Private DNS), Coil icons
│       └── ui/                            # Glass 4-tab UI (Home, Merge, Firewall, AdBlock)
├── golib/
│   ├── internal/dnsblock/                 # Lock-free atomic UDP:53 adblock filter + tests
│   ├── internal/engine/                   # RTT-aware aggressiveSpeed scheduler & balancer
│   ├── internal/tun/                      # gVisor TUN stack integration
│   └── netmerge/                          # gomobile JNI bridge
├── docs/                                  # GitHub Pages landing page & visual assets
└── scripts/build-go.sh                    # Builds netmerge.aar via gomobile bind
```

---

## 🛠️ Building from Source

### Prerequisites
- **JDK 17+**, **Android SDK 35** (`minSdk = 26`, `targetSdk = 35`)
- **Android NDK `29.0.14206865`** + **Go `1.27+`**
- **Gradle 8.10.2** (via `./gradlew`)

```bash
git clone https://github.com/Dipti926/AritraShield.git
cd AritraShield

# 1. Build the native Go bonding + DNS filter AAR
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/29.0.14206865"
./scripts/build-go.sh

# 2. Build Debug & Release APKs
./gradlew assembleDebug assembleRelease
```

---

## 🗺️ Roadmap

- [x] **`v1.0.0`** — Gradle setup, GitHub Actions CI/CD, M3 Expressive 4-tab UI, Room DB, DataStore & Shizuku firewall.
- [x] **`v2.0.0`–`v2.1.1`** — Unified `VpnService` + persistent signing keystore for both debug & release builds.
- [x] **`v2.2.0`** — 3-state NetCordon-style Shizuku firewall (**Allow** / **Soft Allow** / **Block**).
- [x] **`v2.3.0`** — MIT [`net-merge`](https://github.com/net-merge/android) Go bonding engine (`gVisor` + `tun2socks` + `android_setsocknetwork()`).
- [x] **`v2.4.0`** — Instant speed + RTT-aware traffic allocation, live latency readout, native Go UDP:53 DNS AdBlocker & Shizuku System Private DNS.
- [x] **`v2.5.0`** — AdBlock Performance (24h blocked count, block rate %, session timer), Status Bar speed indicator, live notification settings, real-time Network Binding Gain card, and idle-aware battery optimizations.
- [x] **`v2.6.0`** — Core stability overhaul: fixed DNS reader timeout bug, TTL-respecting DNS cache + 1.5s dual-network failover, MTU `1400`, explicit `VpnService.protect(fd)` + `android_setsocknetwork()`, 60s UDP/QUIC + Block QUIC toggle, failure-strike & RTT>250ms penalties, Per-App VPN Bypass, Diagnostics Log, and live `KB/s`/`MB/s` readouts.
- [x] **`v2.7.0`** — Immediate Start VPN crash fix (`LocalAddr()` Go nil-deref panic, Android 14+ `specialUse` FGS, off-main-thread `Dispatchers.IO` service), fixed Per-App VPN Bypass, passive-first TCP RTT monitoring + screen-off power-save mode, and in-app `AppCrashLogger` stack trace viewer with Copy/Clear.

---

## 👤 Project Owner & Contact

<div align="center">

<a href="https://github.com/Dipti926">
  <img src="https://avatars.githubusercontent.com/u/251107619?v=4" width="84" style="border-radius: 50%;" alt="Dipti926" />
</a>

### **[Dipti926](https://github.com/Dipti926)**
*Creator & Maintainer of AritraShield*

[![GitHub Profile](https://img.shields.io/badge/GitHub-Dipti926-181717?style=for-the-badge&logo=github)](https://github.com/Dipti926)
[![Open an Issue](https://img.shields.io/badge/Contact-Open%20an%20Issue-0ea5e9?style=for-the-badge&logo=githubactions&logoColor=white)](https://github.com/Dipti926/AritraShield/issues/new)

</div>

---

## 🤝 Acknowledgements

- [net-merge/android](https://github.com/net-merge/android) (MIT) — Go `gVisor` + `tun2socks` dual-lane bonding foundation (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).
- [Shizuku](https://github.com/RikkaApps/Shizuku) by RikkaApps — non-root privileged API access.
- Inspired by [NetCordon](https://github.com/sachinmandawi/NetCordon) for the 3-state per-app firewall UX and the public [duolaneapp.com](https://duolaneapp.com/) feature concept (Duolane itself is closed-source).

<div align="center">
  <br />
  <sub>⭐ If AritraShield helps you get faster, cleaner internet on Android, consider giving it a star!</sub>
</div>
