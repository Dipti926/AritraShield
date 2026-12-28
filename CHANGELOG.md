# Changelog

All notable changes to **AritraShield** are documented in this file.

## [v2.2.0] — 2026-12-28

### Fixed
- **Pure Dual-Lane pass-through VPN (AdBlock removed):** Removed local DNS interception, fake `10.111.222.2` DNS server, port 853 rejection, and `AAAA` suppression so apps, websites, and **strict Private DNS** (e.g. NextDNS) connect normally with zero interference while traffic is bonded across Wi-Fi and Mobile Data.
- **Real public DNS & separate tunnel gateway:** Switched `VpnService.Builder` to real public DNS (`1.1.1.1`, `8.8.8.8`), `/30` TUN subnet (`10.111.222.1/30`), separate `hev-socks5-tunnel` gateway (`198.18.0.1`), and explicit IPv4 loopback binding (`127.0.0.1`) in `LocalSocksServer`.
- **Direct IP literal connections:** Numeric IPv4/IPv6 destinations from `hev-socks5-tunnel` now use `InetAddress.getByAddress()` directly to eliminate unnecessary Java DNS lookups.
- **Dual-Lane bonding & failover:** Outbound TCP and UDP flows are protected via `VpnService.protect()` and bound directly to Wi-Fi or Mobile Data (`Network.bindSocket()`), with automatic retry on the healthy lane on failure. *(Note: `duolaneapp/duolane-app` is closed-source; only its public README/UX design was referenced.)*

### Added
- **3-State Per-App Firewall (NetCordon-style):** Every app in the Firewall tab now has an expressive 3-option pill selector inspired by `sachinmandawi/NetCordon`:
  - **Allow** — Full Wi-Fi & Mobile Data access (foreground and background).
  - **Soft Allow** — Foreground only; restricts background networking, wakelocks, and standby bucket via Shizuku (`cmd netpolicy`, `cmd appops`, `am set-standby-bucket`).
  - **Block** — Full network isolation (`cmd connectivity set-chain3-enabled true`, `set-package-networking-enabled false`, background/wakelock restrictions, and `iptables`/`ip6tables` DROP when UID 0).
- Added **Soft Allow** filter chip and Room DB migration (`version = 2`) with JSON export/import support for `firewallMode`.
- Renamed the 4th navigation tab to **Settings** while AdBlock is paused.

### Signing
- Signed with the persistent **AritraShield** keystore (`SHA-256: AD:93:6F:F6:DC:D8:09:28:CF:5B:38:DF:F7:DC:DE:61:D8:24:7D:E2:7F:19:9D:26:68:77:BD:5F:C6:2D:8F:1D`) — installs directly over `v2.1.1` (both debug and release) with data preserved.

## [v2.1.1] — 2026-12-28

### Fixed
- **Persistent signing keystore across all builds:** Previous GitHub Actions builds (`v1.0.0`, `v2.0.0`, `v2.1.0`) fell back to each runner's ephemeral `~/.android/debug.keystore`, so every new release had a different signature and could not install over the previous version.
- Both **debug** and **release** APKs are now signed with a single persistent keystore stored securely in GitHub Actions Secrets (`ARITRASHIELD_KEYSTORE_BASE64`, `ARITRASHIELD_KEYSTORE_PASSWORD`, `ARITRASHIELD_KEY_ALIAS`, `ARITRASHIELD_KEY_PASSWORD`) and verified with `apksigner verify --print-certs` on every CI run.
- **Certificate SHA-256:** `AD:93:6F:F6:DC:D8:09:28:CF:5B:38:DF:F7:DC:DE:61:D8:24:7D:E2:7F:19:9D:26:68:77:BD:5F:C6:2D:8F:1D` (valid until May 15, 2054).

### Important Upgrade Note
- Because earlier ephemeral CI keys cannot be recovered, **uninstall the previous version once** (export your Firewall rules JSON first if you want to restore them) and install `v2.1.1`. Starting with `v2.1.1`, **all future debug and release updates will install directly over the existing app** with data preserved.

## [v2.1.0] — 2026-12-28

### Fixed
- **Websites not loading & severe slowdown:** Replaced the old DNS-only TUN loop (which serialized queries with 2.5 s blocking timeouts and inserted into Room on every packet) with a full-tunnel IPv4 VPN backed by the native `hev-socks5-tunnel` engine (lwIP userspace TCP/IP + UDP) and an in-process async SOCKS5 server.
- **Real per-connection Wi-Fi + Mobile Data bonding:** Outbound TCP and UDP sockets are now protected via `VpnService.protect()` and bound directly to Wi-Fi or Mobile Data using `Network.bindSocket()`. Added automatic retry on the healthy lane if a connection fails (with a 20 s health penalty on the failing lane).
- **Private DNS "couldn't connect" error:** Added fast connection-refused handling for DoT probes to the virtual DNS server (`10.111.222.2:853`) so Android's opportunistic Private DNS falls back cleanly without showing a no-internet warning.
- **VPN network validation & metered status:** Added `setUnderlyingNetworks()` updates whenever Wi-Fi/Mobile Data lanes change, `setMetered(false)` (Android 10+), and `NET_CAPABILITY_NOT_VPN` on both `NetworkRequest` builders.
- **Accurate per-lane speed & data usage:** Replaced `TrafficStats` (which double-counted traffic through the TUN interface) with exact per-lane proxy byte counters (`AtomicLong`).
- **CLAT / IPv6-only mobile carrier compatibility:** `AAAA` queries now receive an immediate empty `NOERROR` response so apps stay on IPv4 inside the tunnel, preventing IPv6/DNS leaks and keeping both Wi-Fi and Mobile Data lanes bonded even on IPv6-only/464XLAT cellular networks.

### Added
- **Async DNS engine with caching & batched logging:** Added a 1024-entry, 30 s LRU DNS response cache, 1.5 s upstream timeouts (`1.1.1.1` / `8.8.8.8`) with fallback lane retry, non-blocking `Channel` log batching (~1 s flush), and automatic trimming to 2000 rows.
- **Persisted DNS Whitelist / Blacklist:** User overrides in the AdBlocker tab are now persisted in DataStore and restored on startup.
- **Multi-stream Speed Lab:** Speed test now probes available lanes in parallel (2 streams per lane) to measure real aggregate throughput.
- **Native Tunnel Engine (`hev-socks5-tunnel`):** Vendored `hev-socks5-tunnel` (MIT) with NDK r29 build support for `arm64-v8a`, `armeabi-v7a`, and `x86_64` (16 KB page-size ready).

### Changed
- **Duolane-inspired balancing modes** (note: `duolaneapp/duolane-app` is closed-source; only its public README behavior and UX were referenced):
  - **Smart Balance (Priority):** Weighted toward Wi-Fi (~3× more connections by default), scaled by link bandwidth.
  - **Speed Boost (Max Speed):** Assigns each new connection to the least-busy lane, alternating on ties.
  - **Failover (Backup):** Stays on Wi-Fi while healthy/validated and switches to Mobile Data on drop.

### Known Limitations
- A single TCP connection (one file download or one speed-test stream) uses one lane at a time; multi-connection workloads (browsing, streaming segments, parallel downloads) benefit from both lanes.
- Using **strict** Private DNS hostname mode in Android Settings works through the tunnel but bypasses AritraShield's local DNS AdBlocker.

## [v2.0.0] — 2026-12-28
- Initial unified `VpnService`, `DualLaneNetworkManager`, and `DnsFilterEngine` wiring.

## [v1.0.0] — 2026-12-28
- Project setup, Material 3 Expressive 4-tab UI, Room DB, DataStore, and working Shizuku per-app firewall.
