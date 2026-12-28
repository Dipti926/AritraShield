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
    FAILOVER("Failover", "Backup mode — stays on Wi-Fi while healthy, instant switch to Mobile Data on drop")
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
    val bindingBoostPercent: Int = 0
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
    val rttMs: Int = 0
)

data class DualLaneStats(
    val enabled: Boolean = false,
    val mode: DualLaneMode = DualLaneMode.SMART_BALANCE,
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
    val dualActiveSeconds: Long = 0L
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
