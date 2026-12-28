package com.aritrashield.app.network

import kotlin.math.roundToInt

/**
 * Thread-safe flow scheduler implementing:
 * 1. Smooth Weighted Round-Robin (NGINX-style SWRR) for [RoutingMode.WEIGHTED].
 * 2. Latency + throughput adaptive weighting for [RoutingMode.AUTO_ADAPTIVE].
 * 3. Strict primary-with-instant-failover for [RoutingMode.FAILOVER].
 * 4. Per-app pinning overrides ([AppRoutingPolicy.WIFI_ONLY], [AppRoutingPolicy.CELLULAR_ONLY]).
 */
class WeightedRoundRobinScheduler(
    initialMode: RoutingMode = RoutingMode.WEIGHTED,
    initialWifiWeightPercent: Int = 70
) {
    private val lock = Any()

    @Volatile
    private var mode: RoutingMode = initialMode

    @Volatile
    private var manualWifiWeight: Int = initialWifiWeightPercent.coerceIn(0, 100)

    @Volatile
    private var adaptiveWifiWeight: Int = initialWifiWeightPercent.coerceIn(0, 100)

    // Smooth weighted round-robin accumulators
    private var currentWifiScore: Int = 0
    private var currentCellularScore: Int = 0

    fun setMode(newMode: RoutingMode) {
        synchronized(lock) {
            mode = newMode
            currentWifiScore = 0
            currentCellularScore = 0
        }
    }

    fun getMode(): RoutingMode = mode

    fun setManualWifiWeight(percent: Int) {
        synchronized(lock) {
            manualWifiWeight = percent.coerceIn(0, 100)
            currentWifiScore = 0
            currentCellularScore = 0
        }
    }

    fun getManualWifiWeight(): Int = manualWifiWeight

    fun getEffectiveWifiWeightPercent(
        wifiAvailable: Boolean,
        cellularAvailable: Boolean
    ): Int = synchronized(lock) {
        when {
            wifiAvailable && !cellularAvailable -> 100
            !wifiAvailable && cellularAvailable -> 0
            !wifiAvailable && !cellularAvailable -> 0
            mode == RoutingMode.FAILOVER -> 100
            mode == RoutingMode.AUTO_ADAPTIVE -> adaptiveWifiWeight
            else -> manualWifiWeight
        }
    }

    /**
     * Dynamically updates the adaptive Wi-Fi split ratio based on measured RTT (ms) and
     * throughput (bytes/sec) from both bound interfaces. Called every 10 seconds in
     * [RoutingMode.AUTO_ADAPTIVE].
     */
    fun updateAdaptiveMetrics(
        wifiAvailable: Boolean,
        wifiLatencyMs: Int,
        wifiThroughputBps: Long,
        cellularAvailable: Boolean,
        cellularLatencyMs: Int,
        cellularThroughputBps: Long
    ): Int = synchronized(lock) {
        if (wifiAvailable && !cellularAvailable) {
            adaptiveWifiWeight = 100
            return 100
        }
        if (!wifiAvailable && cellularAvailable) {
            adaptiveWifiWeight = 0
            return 0
        }
        if (!wifiAvailable && !cellularAvailable) {
            return adaptiveWifiWeight
        }

        val wifiScore = computeLinkScore(wifiLatencyMs, wifiThroughputBps)
        val cellScore = computeLinkScore(cellularLatencyMs, cellularThroughputBps)
        val total = wifiScore + cellScore
        val computed = if (total <= 0.0) {
            50
        } else {
            ((wifiScore / total) * 100.0).roundToInt().coerceIn(10, 90)
        }
        adaptiveWifiWeight = computed
        currentWifiScore = 0
        currentCellularScore = 0
        return computed
    }

    /**
     * Selects the target [LinkType] for a new outbound TCP/UDP flow.
     *
     * Returns `null` when no usable network is available (or when a pinned link is offline
     * and policy forbids falling back? Here we fall back to the available link unless both
     * are unavailable, OR strictly return null only if strict pinning is desired; per requirement
     * "pinned strictly to Wi-Fi-only or Cellular-only", return null if pinned link is unavailable).
     */
    fun selectLink(
        wifiAvailable: Boolean,
        cellularAvailable: Boolean,
        appPolicy: AppRoutingPolicy = AppRoutingPolicy.COMBINED
    ): LinkType? {
        return when (appPolicy) {
            AppRoutingPolicy.WIFI_ONLY -> if (wifiAvailable) LinkType.WIFI else null
            AppRoutingPolicy.CELLULAR_ONLY -> if (cellularAvailable) LinkType.CELLULAR else null
            AppRoutingPolicy.BYPASS -> null
            AppRoutingPolicy.COMBINED -> selectCombinedLink(wifiAvailable, cellularAvailable)
        }
    }

    private fun selectCombinedLink(
        wifiAvailable: Boolean,
        cellularAvailable: Boolean
    ): LinkType? = synchronized(lock) {
        if (!wifiAvailable && !cellularAvailable) return null
        if (wifiAvailable && !cellularAvailable) return LinkType.WIFI
        if (!wifiAvailable && cellularAvailable) return LinkType.CELLULAR

        return when (mode) {
            RoutingMode.FAILOVER -> LinkType.WIFI
            RoutingMode.AUTO_ADAPTIVE -> pickSmoothWeighted(adaptiveWifiWeight)
            RoutingMode.WEIGHTED -> pickSmoothWeighted(manualWifiWeight)
        }
    }

    private fun pickSmoothWeighted(wifiWeightPercent: Int): LinkType {
        val wWifi = wifiWeightPercent.coerceIn(0, 100)
        val wCell = 100 - wWifi
        if (wWifi == 100) return LinkType.WIFI
        if (wCell == 100) return LinkType.CELLULAR

        currentWifiScore += wWifi
        currentCellularScore += wCell

        return if (currentWifiScore >= currentCellularScore) {
            currentWifiScore -= 100
            LinkType.WIFI
        } else {
            currentCellularScore -= 100
            LinkType.CELLULAR
        }
    }

    /**
     * Combines latency (lower is better) and throughput (higher is better) into a positive
     * composite score used to derive adaptive weights.
     */
    private fun computeLinkScore(latencyMs: Int, throughputBps: Long): Double {
        val effectiveRtt = if (latencyMs > 0) latencyMs.toDouble() else 120.0
        val latencyFactor = (1000.0 / (effectiveRtt + 20.0)).coerceIn(0.5, 50.0)
        val throughputMbps = (throughputBps.coerceAtLeast(0L) * 8.0) / 1_000_000.0
        // Baseline floor keeps idle interfaces eligible for probing/traffic.
        val throughputFactor = throughputMbps.coerceAtLeast(1.0)
        // Weighted geometric-like balance favoring both low RTT and higher bandwidth.
        return (latencyFactor * 0.45) + (throughputFactor * 0.55)
    }
}
