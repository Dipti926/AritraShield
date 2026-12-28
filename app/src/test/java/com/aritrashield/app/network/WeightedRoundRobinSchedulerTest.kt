package com.aritrashield.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeightedRoundRobinSchedulerTest {

    @Test
    fun `weighted mode distributes 70-30 accurately over 100 flows`() {
        val scheduler = WeightedRoundRobinScheduler(
            initialMode = RoutingMode.WEIGHTED,
            initialWifiWeightPercent = 70
        )
        var wifiCount = 0
        var cellCount = 0
        repeat(100) {
            when (scheduler.selectLink(wifiAvailable = true, cellularAvailable = true)) {
                LinkType.WIFI -> wifiCount++
                LinkType.CELLULAR -> cellCount++
                null -> error("Expected a valid link")
            }
        }
        assertEquals(70, wifiCount)
        assertEquals(30, cellCount)
    }

    @Test
    fun `failover mode routes 100 percent to Wi-Fi and switches instantly on Wi-Fi loss`() {
        val scheduler = WeightedRoundRobinScheduler(initialMode = RoutingMode.FAILOVER)

        repeat(20) {
            assertEquals(LinkType.WIFI, scheduler.selectLink(wifiAvailable = true, cellularAvailable = true))
        }
        // Instant switch when Wi-Fi disconnects or loses validation
        assertEquals(LinkType.CELLULAR, scheduler.selectLink(wifiAvailable = false, cellularAvailable = true))
        assertEquals(0, scheduler.getEffectiveWifiWeightPercent(wifiAvailable = false, cellularAvailable = true))
    }

    @Test
    fun `auto-adaptive shifts weight toward faster lower-latency link`() {
        val scheduler = WeightedRoundRobinScheduler(initialMode = RoutingMode.AUTO_ADAPTIVE)
        val wifiWeightWhenWifiFaster = scheduler.updateAdaptiveMetrics(
            wifiAvailable = true,
            wifiLatencyMs = 15,
            wifiThroughputBps = 20_000_000L, // 160 Mbps
            cellularAvailable = true,
            cellularLatencyMs = 80,
            cellularThroughputBps = 2_000_000L // 16 Mbps
        )
        assertTrue("Expected Wi-Fi weight > 65%, got $wifiWeightWhenWifiFaster", wifiWeightWhenWifiFaster > 65)

        val wifiWeightWhenCellFaster = scheduler.updateAdaptiveMetrics(
            wifiAvailable = true,
            wifiLatencyMs = 110,
            wifiThroughputBps = 1_000_000L,
            cellularAvailable = true,
            cellularLatencyMs = 20,
            cellularThroughputBps = 18_000_000L
        )
        assertTrue("Expected Wi-Fi weight < 35%, got $wifiWeightWhenCellFaster", wifiWeightWhenCellFaster < 35)
    }

    @Test
    fun `per-app pinning strictly enforces Wi-Fi Only and Cellular Only`() {
        val scheduler = WeightedRoundRobinScheduler(initialMode = RoutingMode.WEIGHTED, initialWifiWeightPercent = 50)

        assertEquals(
            LinkType.WIFI,
            scheduler.selectLink(wifiAvailable = true, cellularAvailable = true, appPolicy = AppRoutingPolicy.WIFI_ONLY)
        )
        assertNull(
            scheduler.selectLink(wifiAvailable = false, cellularAvailable = true, appPolicy = AppRoutingPolicy.WIFI_ONLY)
        )
        assertEquals(
            LinkType.CELLULAR,
            scheduler.selectLink(wifiAvailable = true, cellularAvailable = true, appPolicy = AppRoutingPolicy.CELLULAR_ONLY)
        )
        assertNull(
            scheduler.selectLink(wifiAvailable = true, cellularAvailable = false, appPolicy = AppRoutingPolicy.CELLULAR_ONLY)
        )
        assertNull(
            scheduler.selectLink(wifiAvailable = true, cellularAvailable = true, appPolicy = AppRoutingPolicy.BYPASS)
        )
    }
}
