package com.aritrashield.app.data.repository

import com.aritrashield.app.data.local.AritraShieldDatabase
import com.aritrashield.app.data.local.BlocklistEntity
import com.aritrashield.app.data.local.DnsLogEntity
import com.aritrashield.app.data.model.AdBlockStats
import com.aritrashield.app.data.model.DualLaneMode
import com.aritrashield.app.data.model.DualLaneStats
import com.aritrashield.app.data.model.EngineState
import com.aritrashield.app.data.model.NetworkInterfaceStats
import com.aritrashield.app.data.model.SpeedMetrics
import com.aritrashield.app.data.prefs.AritraShieldPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Stage 1 implementation of [NetworkEngineRepository].
 * Provides realistic reactive telemetry placeholders and Room-backed DNS logs / blocklists
 * until Stage 2 attaches the live VpnService packet & DNS engine.
 */
class PlaceholderNetworkEngineRepository(
    private val database: AritraShieldDatabase,
    private val preferences: AritraShieldPreferences
) : NetworkEngineRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var telemetryJob: Job? = null

    private val _engineState = MutableStateFlow(EngineState.STOPPED)
    override val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private val _speedMetrics = MutableStateFlow(SpeedMetrics())
    override val speedMetrics: StateFlow<SpeedMetrics> = _speedMetrics.asStateFlow()

    private val _dualLaneStats = MutableStateFlow(DualLaneStats())
    override val dualLaneStats: StateFlow<DualLaneStats> = _dualLaneStats.asStateFlow()

    private val _adBlockStats = MutableStateFlow(AdBlockStats())
    override val adBlockStats: StateFlow<AdBlockStats> = _adBlockStats.asStateFlow()

    private val _dnsLogs = MutableStateFlow<List<DnsLogEntity>>(emptyList())
    override val dnsLogs: StateFlow<List<DnsLogEntity>> = _dnsLogs.asStateFlow()

    init {
        scope.launch {
            seedInitialDataIfEmpty()

            val dualEnabled = preferences.dualLaneEnabled.first()
            val dualMode = preferences.dualLaneMode.first()
            _dualLaneStats.update { it.copy(enabled = dualEnabled, mode = dualMode) }
        }

        scope.launch {
            database.dnsLogDao().observeRecentLogs(120).collect { logs ->
                _dnsLogs.value = logs
            }
        }

        scope.launch {
            combine(
                preferences.adBlockEnabled,
                database.dnsLogDao().observeBlockedCount(),
                database.dnsLogDao().observeAllowedCount(),
                database.blocklistDao().observeActiveDomainCount()
            ) { enabled, blocked, allowed, activeDomains ->
                AdBlockStats(
                    enabled = enabled,
                    blockedToday = blocked,
                    allowedToday = allowed,
                    activeDomainsCount = activeDomains
                )
            }.collect { stats ->
                _adBlockStats.value = stats
            }
        }
    }

    override suspend fun startEngine() {
        if (_engineState.value == EngineState.RUNNING || _engineState.value == EngineState.STARTING) return
        _engineState.value = EngineState.STARTING
        delay(450)
        _engineState.value = EngineState.RUNNING
        startTelemetrySimulation()
    }

    override suspend fun stopEngine() {
        if (_engineState.value == EngineState.STOPPED || _engineState.value == EngineState.STOPPING) return
        _engineState.value = EngineState.STOPPING
        telemetryJob?.cancel()
        telemetryJob = null
        delay(250)
        _engineState.value = EngineState.STOPPED
        _speedMetrics.value = SpeedMetrics()
    }

    override suspend fun toggleEngine() {
        when (_engineState.value) {
            EngineState.RUNNING, EngineState.STARTING -> stopEngine()
            else -> startEngine()
        }
    }

    override suspend fun setDualLaneEnabled(enabled: Boolean) {
        preferences.setDualLaneEnabled(enabled)
        _dualLaneStats.update { it.copy(enabled = enabled) }
    }

    override suspend fun setDualLaneMode(mode: DualLaneMode) {
        preferences.setDualLaneMode(mode)
        _dualLaneStats.update { it.copy(mode = mode) }
    }

    override suspend fun runSpeedTest() {
        if (_dualLaneStats.value.isSpeedTestRunning) return
        _dualLaneStats.update { it.copy(isSpeedTestRunning = true) }
        delay(1600)
        val dualActive = _dualLaneStats.value.enabled
        val result = if (dualActive) {
            round1(168.0 + Random.nextDouble(0.0, 54.0))
        } else {
            round1(84.0 + Random.nextDouble(0.0, 32.0))
        }
        _dualLaneStats.update {
            it.copy(
                isSpeedTestRunning = false,
                lastTestResultMbps = result
            )
        }
    }

    override suspend fun setAdBlockEnabled(enabled: Boolean) {
        preferences.setAdBlockEnabled(enabled)
    }

    override suspend fun setDomainBlocked(domain: String, blocked: Boolean) {
        val reason = if (blocked) "Custom Blacklist" else "User Whitelist"
        database.dnsLogDao().updateDomainStatus(domain, blocked, reason)
    }

    override suspend fun clearDnsLogs() {
        database.dnsLogDao().clearLogs()
    }

    private fun startTelemetrySimulation() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (isActive && _engineState.value == EngineState.RUNNING) {
                val dualEnabled = _dualLaneStats.value.enabled
                val wifi = round1(18.0 + Random.nextDouble(2.0, 62.0))
                val cell = if (dualEnabled) round1(8.0 + Random.nextDouble(1.0, 38.0)) else 0.0
                val combined = round1(wifi + cell)
                val upload = round1(combined * Random.nextDouble(0.18, 0.32))
                val latency = if (dualEnabled) Random.nextInt(14, 29) else Random.nextInt(22, 48)

                _speedMetrics.value = SpeedMetrics(
                    combinedMbps = combined,
                    wifiMbps = wifi,
                    cellularMbps = cell,
                    uploadMbps = upload,
                    latencyMs = latency
                )

                _dualLaneStats.update { current ->
                    current.copy(
                        wifi = NetworkInterfaceStats(
                            name = "Wi-Fi",
                            isConnected = true,
                            linkSpeedMbps = 433 + Random.nextInt(-18, 18),
                            localIp = "192.168.1.42",
                            signalStrengthPercent = (85 + Random.nextInt(-4, 5)).coerceIn(0, 100),
                            dataUsedMb = round1(current.wifi.dataUsedMb + wifi * 0.06),
                            activeConnections = Random.nextInt(12, 28)
                        ),
                        cellular = NetworkInterfaceStats(
                            name = "Mobile Data (5G)",
                            isConnected = true,
                            linkSpeedMbps = 185 + Random.nextInt(-15, 25),
                            localIp = "10.148.22.9",
                            signalStrengthPercent = (72 + Random.nextInt(-5, 6)).coerceIn(0, 100),
                            dataUsedMb = round1(current.cellular.dataUsedMb + cell * 0.06),
                            activeConnections = if (dualEnabled) Random.nextInt(4, 14) else 0
                        )
                    )
                }

                delay(1200)
            }
        }
    }

    private suspend fun seedInitialDataIfEmpty() {
        val blocklistDao = database.blocklistDao()
        if (blocklistDao.count() == 0) {
            blocklistDao.insertAll(
                listOf(
                    BlocklistEntity(
                        name = "StevenBlack Unified",
                        url = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
                        description = "Adware + Malware unified hosts list",
                        domainCount = 158_420,
                        isEnabled = true
                    ),
                    BlocklistEntity(
                        name = "AdGuard DNS Filter",
                        url = "https://adguardteam.github.io/AdGuardSDNSFilter/Filters/filter.txt",
                        description = "Comprehensive mobile ad & tracker blocking",
                        domainCount = 112_300,
                        isEnabled = true
                    ),
                    BlocklistEntity(
                        name = "EasyList Mobile",
                        url = "https://easylist.to/easylist/easylist.txt",
                        description = "Classic web advertising filter list",
                        domainCount = 64_180,
                        isEnabled = false
                    )
                )
            )
        }

        val dnsLogDao = database.dnsLogDao()
        if (dnsLogDao.observeRecentLogs(1).first().isEmpty()) {
            val now = System.currentTimeMillis()
            dnsLogDao.insertLogs(
                listOf(
                    DnsLogEntity(
                        domain = "googleads.g.doubleclick.net",
                        packageName = "com.android.chrome",
                        appName = "Chrome",
                        queryType = "A",
                        isBlocked = true,
                        matchedList = "AdGuard DNS Filter",
                        timestamp = now - 8_000
                    ),
                    DnsLogEntity(
                        domain = "graph.instagram.com",
                        packageName = "com.instagram.android",
                        appName = "Instagram",
                        queryType = "AAAA",
                        isBlocked = false,
                        matchedList = null,
                        timestamp = now - 22_000
                    ),
                    DnsLogEntity(
                        domain = "analytics.tiktok.com",
                        packageName = "com.zhiliaoapp.musically",
                        appName = "TikTok",
                        queryType = "A",
                        isBlocked = true,
                        matchedList = "StevenBlack Unified",
                        timestamp = now - 39_000
                    ),
                    DnsLogEntity(
                        domain = "api.github.com",
                        packageName = "com.github.android",
                        appName = "GitHub",
                        queryType = "AAAA",
                        isBlocked = false,
                        matchedList = null,
                        timestamp = now - 64_000
                    ),
                    DnsLogEntity(
                        domain = "telemetry.sdk.unity3d.com",
                        packageName = "com.example.game",
                        appName = "Unity Game",
                        queryType = "A",
                        isBlocked = true,
                        matchedList = "AdGuard DNS Filter",
                        timestamp = now - 95_000
                    ),
                    DnsLogEntity(
                        domain = "mtalk.google.com",
                        packageName = "com.google.android.gms",
                        appName = "Google Play Services",
                        queryType = "A",
                        isBlocked = false,
                        matchedList = null,
                        timestamp = now - 130_000
                    )
                )
            )
        }
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
