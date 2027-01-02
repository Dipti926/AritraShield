package com.aritrashield.app.data.repository

import com.aritrashield.app.data.local.DnsLogEntity
import com.aritrashield.app.data.model.AdBlockStats
import com.aritrashield.app.data.model.DualLaneStats
import com.aritrashield.app.data.model.EngineState
import com.aritrashield.app.data.model.SpeedMetrics
import kotlinx.coroutines.flow.StateFlow

/** Clean contract separating the UI from the network engine. */
interface NetworkEngineRepository {
    val engineState: StateFlow<EngineState>
    val speedMetrics: StateFlow<SpeedMetrics>
    val dualLaneStats: StateFlow<DualLaneStats>
    val adBlockStats: StateFlow<AdBlockStats>
    val dnsLogs: StateFlow<List<DnsLogEntity>>

    suspend fun startEngine()
    suspend fun stopEngine()
    suspend fun toggleEngine()

    suspend fun runSpeedTest()

    suspend fun setAdBlockEnabled(enabled: Boolean)
    suspend fun setDomainBlocked(domain: String, blocked: Boolean)
    suspend fun clearDnsLogs()
}
