package com.aritrashield.app.network

import java.util.Locale

/**
 * Physical network interface managed by the Dual-Network Load Balancer.
 */
enum class LinkType(val displayName: String) {
    WIFI("Wi-Fi"),
    CELLULAR("Mobile Data")
}

/**
 * Real-time operational state of a network interface.
 */
enum class LinkStatus(val label: String) {
    ACTIVE("Active"),
    STANDBY("Standby"),
    UNAVAILABLE("Unavailable")
}

/**
 * Flow-level load-balancing strategy.
 */
enum class RoutingMode(val label: String, val chipLabel: String, val description: String) {
    WEIGHTED(
        label = "Weighted",
        chipLabel = "Weighted",
        description = "Distributes new TCP/UDP flows by your Wi-Fi / Mobile Data ratio using smooth weighted round-robin."
    ),
    AUTO_ADAPTIVE(
        label = "Auto-Adaptive",
        chipLabel = "Auto-Balance",
        description = "Measures latency and throughput every 10s and shifts traffic toward the faster, lower-latency link."
    ),
    FAILOVER(
        label = "Failover / Backup",
        chipLabel = "Failover Only",
        description = "Sends 100% of traffic over Wi-Fi and switches new flows to Mobile Data within <200ms on drop."
    )
}

/**
 * Per-app split tunneling and interface pinning policy.
 */
enum class AppRoutingPolicy(val label: String) {
    COMBINED("Combined"),
    WIFI_ONLY("Wi-Fi Only"),
    CELLULAR_ONLY("Cellular Only"),
    BYPASS("Bypass")
}

/**
 * Live telemetry snapshot for a single physical link.
 */
data class LinkTelemetry(
    val type: LinkType,
    val status: LinkStatus = LinkStatus.UNAVAILABLE,
    val isValidated: Boolean = false,
    val downloadBps: Long = 0L,
    val uploadBps: Long = 0L,
    val totalDownloadBytes: Long = 0L,
    val totalUploadBytes: Long = 0L,
    val latencyMs: Int = -1,
    val activeFlows: Int = 0,
    val assignedWeightPercent: Int = 50,
    val signalStrengthDbm: Int? = null
) {
    val totalBytes: Long get() = totalDownloadBytes + totalUploadBytes
    val downloadMbps: Double get() = (downloadBps * 8.0) / 1_000_000.0
    val uploadMbps: Double get() = (uploadBps * 8.0) / 1_000_000.0
}

/**
 * UI warning emitted when cellular network acquisition times out while Wi-Fi is active
 * (common on OEM skins that put the cellular radio to sleep when Wi-Fi connects).
 */
data class CellularSleepWarning(
    val isVisible: Boolean = false,
    val elapsedTimeoutMs: Long = 0L,
    val message: String = "Mobile data radio timed out while Wi-Fi is connected. Enable \"Mobile data always active\" in Developer Options for simultaneous dual-network bonding."
)

/**
 * Active radio power profile for everyday browsing & streaming.
 */
enum class BoostProfile(val label: String, val description: String) {
    ECO_BOOST(
        label = "Eco Boost",
        description = "Wi-Fi first; spills over to Cellular only under heavy load (≥4 streams) or Wi-Fi lag (>150 ms)."
    ),
    MAX_SPEED(
        label = "Max Speed",
        description = "Always-on simultaneous Wi-Fi + Cellular splitting for peak throughput."
    )
}

/**
 * Current radio & battery power mode of the dual-network engine.
 */
enum class PowerMode(val label: String) {
    ACTIVE_DUAL_LINK("Active Dual-Link"),
    ECO_IDLE("Eco Idle")
}

/**
 * Aggregate state exposed by [DualNetworkManager] and [DualVpnService].
 */
data class DualNetworkState(
    val isRunning: Boolean = false,
    val isStarting: Boolean = false,
    val sessionStartTimeMs: Long = 0L,
    val routingMode: RoutingMode = RoutingMode.WEIGHTED,
    val boostProfile: BoostProfile = BoostProfile.ECO_BOOST,
    val isSpilloverActive: Boolean = false,
    val powerMode: PowerMode = PowerMode.ACTIVE_DUAL_LINK,
    val keepCellularStandbyScreenOff: Boolean = false,
    val manualWifiWeightPercent: Int = 70,
    val effectiveWifiWeightPercent: Int = 70,
    val wifi: LinkTelemetry = LinkTelemetry(type = LinkType.WIFI, assignedWeightPercent = 70),
    val cellular: LinkTelemetry = LinkTelemetry(type = LinkType.CELLULAR, assignedWeightPercent = 30),
    val cellularSleepWarning: CellularSleepWarning = CellularSleepWarning(),
    val lastError: String? = null
) {
    val combinedDownloadBps: Long get() = wifi.downloadBps + cellular.downloadBps
    val combinedUploadBps: Long get() = wifi.uploadBps + cellular.uploadBps
    val combinedDownloadMbps: Double get() = (combinedDownloadBps * 8.0) / 1_000_000.0
    val combinedUploadMbps: Double get() = (combinedUploadBps * 8.0) / 1_000_000.0
    val effectiveCellularWeightPercent: Int get() = (100 - effectiveWifiWeightPercent).coerceIn(0, 100)
}

/**
 * Progress and result model for the built-in Dual vs. Single speed test.
 */
enum class SpeedTestPhase(val label: String) {
    IDLE("Ready"),
    TESTING_WIFI("Testing Wi-Fi alone…"),
    TESTING_CELLULAR("Testing Cellular alone…"),
    TESTING_COMBINED("Testing Combined Dual-Link…"),
    COMPLETED("Completed"),
    ERROR("Failed")
}

data class SpeedTestResult(
    val phase: SpeedTestPhase = SpeedTestPhase.IDLE,
    val progress: Float = 0f,
    val wifiOnlyMbps: Double = 0.0,
    val cellularOnlyMbps: Double = 0.0,
    val combinedMbps: Double = 0.0,
    val errorMessage: String? = null,
    val timestampMs: Long = 0L
) {
    val isRunning: Boolean
        get() = phase == SpeedTestPhase.TESTING_WIFI ||
            phase == SpeedTestPhase.TESTING_CELLULAR ||
            phase == SpeedTestPhase.TESTING_COMBINED

    val gainPercent: Int
        get() {
            val bestSingle = maxOf(wifiOnlyMbps, cellularOnlyMbps)
            if (bestSingle <= 0.1 || combinedMbps <= bestSingle) return 0
            return (((combinedMbps - bestSingle) / bestSingle) * 100.0).toInt().coerceAtLeast(0)
        }
}

/**
 * Installed user application entry for the App Routing screen.
 */
data class InstalledAppRoutingItem(
    val packageName: String,
    val appName: String,
    val uid: Int,
    val isSystemApp: Boolean,
    val policy: AppRoutingPolicy = AppRoutingPolicy.COMBINED
)

/**
 * Formatting helpers for telemetry display.
 */
object TelemetryFormat {
    fun formatSpeed(bps: Long): String {
        val safe = bps.coerceAtLeast(0L).toDouble()
        val mbps = (safe * 8.0) / 1_000_000.0
        return when {
            mbps >= 10.0 -> String.format(Locale.US, "%.1f Mbps", mbps)
            mbps >= 0.1 -> String.format(Locale.US, "%.2f Mbps", mbps)
            safe >= 1024.0 -> String.format(Locale.US, "%.1f KB/s", safe / 1024.0)
            safe > 0.0 -> String.format(Locale.US, "%.0f B/s", safe)
            else -> "0.0 Mbps"
        }
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L).toDouble()
        return when {
            safe >= 1_073_741_824.0 -> String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)
            safe >= 1_048_576.0 -> String.format(Locale.US, "%.1f MB", safe / 1_048_576.0)
            safe >= 1024.0 -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "${bytes.coerceAtLeast(0L)} B"
        }
    }

    fun formatDuration(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs.coerceAtLeast(0L)) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    fun formatLatency(latencyMs: Int): String = if (latencyMs >= 0) "$latencyMs ms" else "—"
}
