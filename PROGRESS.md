# AritraShield - Progress Log
## Done
- Initial project setup with Material 3 Expressive design
- Shizuku firewall, DNS adblocker, and connection bonding baseline wired up
- v2.7.0 (4eca45c): fixed VPN startup force-close (Go LocalAddr() nil panic, specialUse FGS, off-main-thread service)
- v2.7.0: MTU 1400, DNS cache + failover, protect(fd), QUIC toggle, fixed Per-App Bypass
- v2.7.0: passive RTT-based dynamic routing, screen-off power-save mode, in-app crash logger
- v2.8.0: added native Kotlin Dual-Network Load Balancer (`network` package, `DualVpnService`, `TunPacketForwarder`, `WeightedRoundRobinScheduler`, `DualSpeedTestRunner`, `AppRoutingScreen`, `LoadBalancerDashboardScreen`, unit tests)
- v2.9.0: battery optimization — Eco Idle screen-off Cellular release (45s grace), removed active 10s probes, suspended idle loops & notifications, pooled TUN buffers, bounded ThreadPoolExecutor, PowerMode indicator & standby toggle
- v4.0.0: Hybrid Dual-Mode TUN (Mode A Zero-Copy DNS-Only 10.0.0.53/32 & Mode B Full-Tunnel MTU 8500), strict lazy Cellular acquisition, zero polling loops in AritraShieldVpnService/DualVpnService, Power Mode selector, Boost Now, and Real CPU vs OS Radio diagnostic
- v4.1.0: ported upstream net-merge phone.go (2m cellular keep-alive, standby() offload, heard[f] passive probe skipping, exponential Suspect backoff, opt-in cooling), recheck[f] busy guard, 30s UDP timeout, adaptive idle tick() (5s/15s), removed eager startMonitor() in DNS-Only mode, fixed Smart Spillover to use standby()

- v5.0.0: merging on by default (4 modes), in-tunnel no-root firewall, hosts import, glass UI, upstream net-merge engine fixes, removed the second (Kotlin) VPN engine

## Open / Next
- Verify on device: both networks carrying traffic, per-app Wi-Fi/mobile rules, battery drain, blur look
- Status-bar speed and live-notification switches have no effect yet (notification is static since v4.0.0)
- docs/index.html and screenshots still describe the old interface
