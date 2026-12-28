package com.aritrashield.app.data.repository

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.aritrashield.app.data.local.AritraShieldDatabase
import com.aritrashield.app.data.local.BlocklistEntity
import com.aritrashield.app.data.local.DnsLogEntity
import com.aritrashield.app.data.model.AdBlockStats
import com.aritrashield.app.data.model.DualLaneMode
import com.aritrashield.app.data.model.DualLaneStats
import com.aritrashield.app.data.model.EngineState
import com.aritrashield.app.data.model.SpeedMetrics
import com.aritrashield.app.data.prefs.AritraShieldPreferences
import com.aritrashield.app.engine.AritraShieldVpnService
import com.aritrashield.app.engine.DnsFilterEngine
import com.aritrashield.app.engine.DualLaneNetworkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.roundToInt

/**
 * Production Stage 2 implementation of [NetworkEngineRepository].
 *
 * Connects the Material 3 Expressive UI ViewModels directly to:
 * - [AritraShieldVpnService]
 * - [DualLaneNetworkManager]
 * - [DnsFilterEngine]
 * - Room ([AritraShieldDatabase]) & DataStore ([AritraShieldPreferences])
 */
class UnifiedNetworkEngineRepository(
    private val context: Context,
    private val database: AritraShieldDatabase,
    private val preferences: AritraShieldPreferences,
    private val dualLaneManager: DualLaneNetworkManager,
    private val dnsFilterEngine: DnsFilterEngine
) : NetworkEngineRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val engineState: StateFlow<EngineState> = AritraShieldVpnService.engineState
    override val speedMetrics: StateFlow<SpeedMetrics> = dualLaneManager.speedMetrics
    override val dualLaneStats: StateFlow<DualLaneStats> = dualLaneManager.dualLaneStats

    private val _adBlockStats = MutableStateFlow(AdBlockStats())
    override val adBlockStats: StateFlow<AdBlockStats> = _adBlockStats.asStateFlow()

    private val _dnsLogs = MutableStateFlow<List<DnsLogEntity>>(emptyList())
    override val dnsLogs: StateFlow<List<DnsLogEntity>> = _dnsLogs.asStateFlow()

    init {
        scope.launch {
            seedDefaultBlocklistsIfEmpty()
            val dualEnabled = preferences.dualLaneEnabled.first()
            val dualMode = preferences.dualLaneMode.first()
            val adBlockEnabled = preferences.adBlockEnabled.first()

            dualLaneManager.setEnabled(dualEnabled)
            dualLaneManager.setMode(dualMode)
            dnsFilterEngine.setEnabled(adBlockEnabled)
            dnsFilterEngine.loadCachedBlocklists()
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
                database.blocklistDao().observeActiveDomainCount(),
                dnsFilterEngine.activeDomainCount
            ) { enabled, blocked, allowed, dbDomains, memoryDomains ->
                dnsFilterEngine.setEnabled(enabled)
                AdBlockStats(
                    enabled = enabled,
                    blockedToday = blocked,
                    allowedToday = allowed,
                    activeDomainsCount = maxOf(dbDomains, memoryDomains)
                )
            }.collect { stats ->
                _adBlockStats.value = stats
            }
        }
    }

    override suspend fun startEngine() {
        val intent = Intent(context, AritraShieldVpnService::class.java).apply {
            action = AritraShieldVpnService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    override suspend fun stopEngine() {
        val intent = Intent(context, AritraShieldVpnService::class.java).apply {
            action = AritraShieldVpnService.ACTION_STOP
        }
        context.startService(intent)
    }

    override suspend fun toggleEngine() {
        when (engineState.value) {
            EngineState.RUNNING, EngineState.STARTING -> stopEngine()
            else -> startEngine()
        }
    }

    override suspend fun setDualLaneEnabled(enabled: Boolean) {
        preferences.setDualLaneEnabled(enabled)
        dualLaneManager.setEnabled(enabled)
    }

    override suspend fun setDualLaneMode(mode: DualLaneMode) {
        preferences.setDualLaneMode(mode)
        dualLaneManager.setMode(mode)
    }

    /**
     * Performs a lightweight socket throughput probe bound through [DualLaneNetworkManager.bindSocket].
     */
    override suspend fun runSpeedTest() = withContext(Dispatchers.IO) {
        if (dualLaneManager.dualLaneStats.value.isSpeedTestRunning) return@withContext
        dualLaneManager.setSpeedTestState(running = true)

        val resultMbps = runCatching {
            val socket = Socket()
            val boundNet = dualLaneManager.bindSocket(socket)
            try {
                socket.connect(InetSocketAddress("speed.cloudflare.com", 80), 4000)
                socket.soTimeout = 5000
                val request = "GET /__down?bytes=2000000 HTTP/1.1\r\nHost: speed.cloudflare.com\r\nConnection: close\r\n\r\n"
                val startNs = System.nanoTime()
                socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()

                val input: InputStream = socket.getInputStream()
                val buf = ByteArray(16 * 1024)
                var totalBytes = 0L
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    totalBytes += read
                }
                val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                round1((totalBytes * 8.0) / (elapsedSec * 1_000_000.0))
            } finally {
                dualLaneManager.releaseSocketTrack(boundNet)
                runCatching { socket.close() }
            }
        }.getOrElse {
            0.0
        }

        dualLaneManager.setSpeedTestState(running = false, resultMbps = resultMbps)
    }

    override suspend fun setAdBlockEnabled(enabled: Boolean) {
        preferences.setAdBlockEnabled(enabled)
        dnsFilterEngine.setEnabled(enabled)
    }

    override suspend fun setDomainBlocked(domain: String, blocked: Boolean) {
        dnsFilterEngine.setDomainOverride(domain, blocked)
        val reason = if (blocked) "Custom Blacklist" else "User Whitelist"
        database.dnsLogDao().updateDomainStatus(domain, blocked, reason)
    }

    override suspend fun clearDnsLogs() {
        database.dnsLogDao().clearLogs()
    }

    suspend fun syncBlocklists(): Int {
        return dnsFilterEngine.syncRemoteBlocklists()
    }

    private suspend fun seedDefaultBlocklistsIfEmpty() {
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
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
