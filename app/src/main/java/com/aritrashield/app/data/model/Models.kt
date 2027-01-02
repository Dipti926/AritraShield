package com.aritrashield.app.data.model

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
    AMOLED("AMOLED Black")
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

// The names of the first, second and last entry are what earlier versions saved.
enum class PowerProfile(val label: String, val shortLabel: String, val description: String) {
    SMART_SPILLOVER(
        label = "Smart Merge",
        shortLabel = "Smart",
        description = "Uses both networks. Light traffic stays on Wi-Fi; mobile data joins in for downloads and heavy use."
    ),
    MAX_SPEED(
        label = "Max Speed",
        shortLabel = "Max",
        description = "Both networks carry traffic all the time, also with the screen off. Uses the most battery and mobile data."
    ),
    FAILOVER(
        label = "Stable",
        shortLabel = "Stable",
        description = "Stays on Wi-Fi and moves new connections to mobile data when Wi-Fi stops working. Lowest mobile data use."
    ),
    ULTRA_ECO(
        label = "Battery Saver",
        shortLabel = "Saver",
        description = "No merging. Only DNS goes through the app, for ad blocking. Firewall rules that need the tunnel still turn it on."
    )
}

enum class TunMode(val label: String, val shortLabel: String) {
    DNS_ONLY("DNS only", "DNS-Only"),
    FULL_TUNNEL("Full tunnel", "Full-Tunnel")
}

data class DualLaneStats(
    val powerProfile: PowerProfile = PowerProfile.SMART_SPILLOVER,
    val tunMode: TunMode = TunMode.DNS_ONLY,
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
