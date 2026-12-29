package com.aritrashield.app.data.model

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
    AMOLED("AMOLED Black")
}

enum class DualLaneMode(val label: String, val description: String) {
    SMART_BALANCE("Smart Balance", "Instant speed & latency-weighted — routes most traffic through the fastest link"),
    SPEED_BOOST("Speed Boost", "Even split — spreads parallel connections evenly across Wi-Fi & Mobile Data"),
    FAILOVER("Failover", "Fast Failover — lowest-latency DNS/control, pins bulk traffic to Wi-Fi with instant switch on drop")
}

enum class EngineState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR
}

enum class ShizukuStatus(val label: String) {
    NOT_INSTALLED("Not Installed"),
    NOT_RUNNING("Service Not Running"),
    PERMISSION_REQUIRED("Permission Needed"),
    READY("Connected & Ready")
}

data class SpeedMetrics(
    val combinedMbps: Double = 0.0,
    val wifiMbps: Double = 0.0,
    val cellularMbps: Double = 0.0,
    val uploadMbps: Double = 0.0,
    val latencyMs: Int = 0,
    val bindingBoostMbps: Double = 0.0,
    val bindingBoostPercent: Int = 0,
    val combinedDownBps: Double = 0.0,
    val combinedUpBps: Double = 0.0,
    val wifiDownBps: Double = 0.0,
    val wifiUpBps: Double = 0.0,
    val cellularDownBps: Double = 0.0,
    val cellularUpBps: Double = 0.0
)

data class NetworkInterfaceStats(
    val name: String,
    val isConnected: Boolean,
    val linkSpeedMbps: Int,
    val localIp: String,
    val signalStrengthPercent: Int,
    val dataUsedMb: Double,
    val activeConnections: Int,
    val liveMbps: Double = 0.0,
    val weightPercent: Int = 0,
    val probeStatus: String = "idle",
    val rttMs: Int = 0,
    val downBps: Double = 0.0,
    val upBps: Double = 0.0,
    val failedCount: Int = 0
)

data class DiagLogItem(
    val id: Long,
    val level: String,
    val tag: String,
    val message: String,
    val timestamp: Long
)

enum class PowerProfile(val label: String, val description: String) {
    ULTRA_ECO(
        label = "Ultra-Eco",
        description = "Zero-Copy DNS-Only TUN on healthy link; shifts to Full-Tunnel (MTU 8500) only when Wi-Fi lags/drops or Boost is tapped"
    ),
    SMART_SPILLOVER(
        label = "Smart Spillover",
        description = "Full-Tunnel (MTU 8500), Wi-Fi-first with lazy Cellular wakeup only under heavy parallel streams"
    ),
    MAX_SPEED(
        label = "Max Speed",
        description = "Full-Tunnel (MTU 8500) with both Wi-Fi + Cellular actively bound"
    )
}

enum class TunMode(val label: String, val shortLabel: String) {
    DNS_ONLY("Mode A · Zero-Copy DNS-Only (0% Proxy CPU)", "DNS-Only"),
    FULL_TUNNEL("Mode B · Full-Tunnel Bonding (MTU 8500)", "Full-Tunnel")
}

data class DualLaneStats(
    val enabled: Boolean = false,
    val mode: DualLaneMode = DualLaneMode.SMART_BALANCE,
    val powerProfile: PowerProfile = PowerProfile.ULTRA_ECO,
    val tunMode: TunMode = TunMode.DNS_ONLY,
    val boostNowActive: Boolean = false,
    val cellularRadioRequested: Boolean = false,
    val appCpuSeconds: Double = 0.0,
    val wifi: NetworkInterfaceStats = NetworkInterfaceStats(
        name = "Wi-Fi",
        isConnected = false,
        linkSpeedMbps = 0,
        localIp = "—",
        signalStrengthPercent = 0,
        dataUsedMb = 0.0,
        activeConnections = 0
    ),
    val cellular: NetworkInterfaceStats = NetworkInterfaceStats(
        name = "Mobile Data",
        isConnected = false,
        linkSpeedMbps = 0,
        localIp = "—",
        signalStrengthPercent = 0,
        dataUsedMb = 0.0,
        activeConnections = 0
    ),
    val isSpeedTestRunning: Boolean = false,
    val lastTestResultMbps: Double? = null,
    val bindingBoostMbps: Double = 0.0,
    val bindingBoostPercent: Int = 0,
    val peakCombinedMbps: Double = 0.0,
    val peakBoostMbps: Double = 0.0,
    val dualActiveSeconds: Long = 0L,
    val dnsCacheHits: Long = 0L,
    val dnsFailovers: Long = 0L,
    val dnsTimeouts: Long = 0L
)

enum class AppFirewallMode(val label: String, val shortLabel: String) {
    ALLOW("Allow", "Allow"),
    SOFT_ALLOW("Soft Allow", "Soft"),
    BLOCK("Block", "Block")
}

data class FirewallAppInfo(
    val packageName: String,
    val uid: Int,
    val appName: String,
    val isSystemApp: Boolean,
    val wifiAllowed: Boolean = true,
    val mobileAllowed: Boolean = true,
    val backgroundBlocked: Boolean = false,
    val firewallMode: AppFirewallMode = AppFirewallMode.ALLOW
) {
    val isFullyBlocked: Boolean get() = firewallMode == AppFirewallMode.BLOCK || (!wifiAllowed && !mobileAllowed)
    val isSoftAllowed: Boolean get() = firewallMode == AppFirewallMode.SOFT_ALLOW
    val isAnyBlocked: Boolean get() = firewallMode != AppFirewallMode.ALLOW || !wifiAllowed || !mobileAllowed
}

data class AdBlockStats(
    val enabled: Boolean = true,
    val blockedToday: Long = 0,
    val allowedToday: Long = 0,
    val activeDomainsCount: Long = 0,
    val blockedLast24h: Long = 0,
    val allowedLast24h: Long = 0,
    val sessionStartMs: Long = 0L
)

fun formatBytesPerSec(bps: Double): String {
    val safe = bps.coerceAtLeast(0.0)
    return when {
        safe >= 1_048_576.0 -> String.format(java.util.Locale.US, "%.2f MB/s", safe / 1_048_576.0)
        safe >= 1024.0 -> String.format(java.util.Locale.US, "%.1f KB/s", safe / 1024.0)
        safe > 0.0 -> String.format(java.util.Locale.US, "%.0f B/s", safe)
        else -> "0 KB/s"
    }
}

fun formatBitsRateFromBps(bps: Double): String {
    val mbps = (bps.coerceAtLeast(0.0) * 8.0) / 1_000_000.0
    return when {
        mbps >= 10.0 -> String.format(java.util.Locale.US, "%.1f Mbps", mbps)
        mbps >= 0.1 -> String.format(java.util.Locale.US, "%.2f Mbps", mbps)
        bps >= 1024.0 -> String.format(java.util.Locale.US, "%.0f KB/s", bps / 1024.0)
        bps > 0.0 -> String.format(java.util.Locale.US, "%.0f B/s", bps)
        else -> "0.0 Mbps"
    }
}
