package com.aritrashield.app.data.model

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
    AMOLED("AMOLED Black")
}

enum class DualLaneMode(val label: String, val description: String) {
    SMART_BALANCE("Smart Balance", "Priority mode — Wi-Fi carries ~3× more connections, weighted by speed"),
    SPEED_BOOST("Speed Boost", "Max speed — sends each new connection to the least-busy lane"),
    FAILOVER("Failover", "Backup mode — stays on Wi-Fi, switches to Mobile Data on drop")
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
    val latencyMs: Int = 0
)

data class NetworkInterfaceStats(
    val name: String,
    val isConnected: Boolean,
    val linkSpeedMbps: Int,
    val localIp: String,
    val signalStrengthPercent: Int,
    val dataUsedMb: Double,
    val activeConnections: Int
)

data class DualLaneStats(
    val enabled: Boolean = false,
    val mode: DualLaneMode = DualLaneMode.SMART_BALANCE,
    val wifi: NetworkInterfaceStats = NetworkInterfaceStats(
        name = "Wi-Fi",
        isConnected = true,
        linkSpeedMbps = 433,
        localIp = "192.168.1.42",
        signalStrengthPercent = 88,
        dataUsedMb = 1420.5,
        activeConnections = 18
    ),
    val cellular: NetworkInterfaceStats = NetworkInterfaceStats(
        name = "Mobile Data (5G)",
        isConnected = true,
        linkSpeedMbps = 185,
        localIp = "10.148.22.9",
        signalStrengthPercent = 74,
        dataUsedMb = 612.8,
        activeConnections = 7
    ),
    val isSpeedTestRunning: Boolean = false,
    val lastTestResultMbps: Double? = null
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
    val activeDomainsCount: Long = 0
)
