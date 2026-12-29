# AritraShield - Progress Log
## Done
- Initial project setup with Material 3 Expressive design
- Shizuku firewall, DNS adblocker, and connection bonding baseline wired up
- v2.7.0 (4eca45c): fixed VPN startup force-close (Go LocalAddr() nil panic, specialUse FGS, off-main-thread service)
- v2.7.0: MTU 1400, DNS cache + failover, protect(fd), QUIC toggle, fixed Per-App Bypass
- v2.7.0: passive RTT-based dynamic routing, screen-off power-save mode, in-app crash logger
- v2.8.0: added native Kotlin Dual-Network Load Balancer (`network` package, `DualVpnService`, `TunPacketForwarder`, `WeightedRoundRobinScheduler`, `DualSpeedTestRunner`, `AppRoutingScreen`, `LoadBalancerDashboardScreen`, unit tests)
- v2.9.0: battery optimization — Eco Idle screen-off Cellular release (45s grace), removed active 10s probes, suspended idle loops & notifications, pooled TUN buffers, bounded ThreadPoolExecutor, PowerMode indicator & standby toggle

## Open / Next
- Verify on device: VPN start, websites & YouTube loading, battery drain (report issues via Booster -> Engine Diagnostics trace)
- Tune dynamic Wi-Fi/mobile routing further if real-world tests show stutter
