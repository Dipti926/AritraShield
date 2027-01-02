package com.aritrashield.app.data.repository

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.aritrashield.app.data.local.AritraShieldDatabase
import com.aritrashield.app.data.local.BlocklistEntity
import com.aritrashield.app.data.local.DnsLogEntity
import com.aritrashield.app.data.model.AdBlockStats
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
            val adBlockEnabled = preferences.adBlockEnabled.first()
            val whitelist = preferences.dnsWhitelist.first()
            val blacklist = preferences.dnsBlacklist.first()

            dualLaneManager.setPowerProfile(preferences.powerProfile.first())
            dnsFilterEngine.setEnabled(adBlockEnabled)
            dnsFilterEngine.loadUserOverrides(whitelist, blacklist)
            dnsFilterEngine.loadCachedBlocklists()
            pushAdBlockRulesToGo(adBlockEnabled)
        }

        scope.launch {
            database.dnsLogDao().observeRecentLogs(120).collect { logs ->
                _dnsLogs.value = logs
            }
        }

        // Drain native Go in-tunnel DNS logs into Room only while VPN is running (zero idle wakeups).
        scope.launch {
            var tick = 0
            while (true) {
                if (AritraShieldVpnService.engineState.value != EngineState.RUNNING) {
                    AritraShieldVpnService.engineState.first { it == EngineState.RUNNING }
                }
                if (AritraShieldVpnService.activeTunMode.value != com.aritrashield.app.data.model.TunMode.FULL_TUNNEL) {
                    AritraShieldVpnService.activeTunMode.first { it == com.aritrashield.app.data.model.TunMode.FULL_TUNNEL }
                    continue
                }
                if (!AritraShieldVpnService.screenInteractive.value) {
                    AritraShieldVpnService.screenInteractive.first { it }
                    continue
                }
                kotlinx.coroutines.delay(3000L)
                val raw = runCatching { netmerge.Netmerge.drainDnsLogs() }.getOrNull()
                if (!raw.isNullOrBlank() && raw != "[]") {
                    runCatching {
                        val arr = org.json.JSONArray(raw)
                        val entities = ArrayList<DnsLogEntity>(arr.length())
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val blocked = o.optBoolean("blocked", false)
                            entities.add(
                                DnsLogEntity(
                                    domain = o.optString("domain"),
                                    packageName = "system.dns",
                                    appName = "DNS Shield",
                                    queryType = o.optString("queryType", "A"),
                                    isBlocked = blocked,
                                    matchedList = if (blocked) "VPN Filter" else null,
                                    timestamp = o.optLong("timestamp", System.currentTimeMillis())
                                )
                            )
                        }
                        if (entities.isNotEmpty()) {
                            database.dnsLogDao().insertLogs(entities)
                            if (++tick % 20 == 0) {
                                database.dnsLogDao().trimOldLogs(2000)
                            }
                        }
                    }
                }
            }
        }

        val last24hSinceMs = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        scope.launch {
            val baseStatsFlow = combine(
                preferences.adBlockEnabled,
                database.dnsLogDao().observeBlockedCount(),
                database.dnsLogDao().observeAllowedCount(),
                database.blocklistDao().observeActiveDomainCount(),
                dnsFilterEngine.activeDomainCount
            ) { enabled, blocked, allowed, dbDomains, memoryDomains ->
                dnsFilterEngine.setEnabled(enabled)
                runCatching { netmerge.Netmerge.setAdBlockEnabled(enabled) }
                AdBlockStats(
                    enabled = enabled,
                    blockedToday = maxOf(blocked, runCatching { netmerge.Netmerge.getBlockedCount() }.getOrDefault(0L)),
                    allowedToday = maxOf(allowed, runCatching { netmerge.Netmerge.getAllowedCount() }.getOrDefault(0L)),
                    activeDomainsCount = maxOf(dbDomains, memoryDomains)
                )
            }
            combine(
                baseStatsFlow,
                database.dnsLogDao().observeBlockedSince(last24hSinceMs),
                database.dnsLogDao().observeAllowedSince(last24hSinceMs),
                AritraShieldVpnService.sessionStartMs
            ) { base, blocked24h, allowed24h, sessionStart ->
                base.copy(
                    blockedLast24h = maxOf(blocked24h, 0L),
                    allowedLast24h = maxOf(allowed24h, 0L),
                    sessionStartMs = if (base.enabled) sessionStart else 0L
                )
            }.collect { stats ->
                _adBlockStats.value = stats
            }
        }
    }

    private fun pushAdBlockRulesToGo(enabled: Boolean = _adBlockStats.value.enabled) {
        runCatching {
            netmerge.Netmerge.setWhitelistDomains(dnsFilterEngine.exportWhitelistText())
            netmerge.Netmerge.setBlocklistDomains(dnsFilterEngine.exportBlockedDomainsText())
            netmerge.Netmerge.setAdBlockEnabled(enabled)
        }
    }

    override suspend fun startEngine() {
        val intent = Intent(context, AritraShieldVpnService::class.java).apply {
            action = AritraShieldVpnService.ACTION_START
        }
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure {
            com.aritrashield.app.engine.AppCrashLogger.recordException(
                "UnifiedRepo",
                "Failed to launch AritraShieldVpnService",
                it
            )
        }
    }

    override suspend fun stopEngine() {
        if (engineState.value == EngineState.STOPPED) return
        val intent = Intent(context, AritraShieldVpnService::class.java).apply {
            action = AritraShieldVpnService.ACTION_STOP
        }
        runCatching {
            context.startService(intent)
        }.onFailure {
            com.aritrashield.app.engine.AppCrashLogger.recordException(
                "UnifiedRepo",
                "Failed to stop AritraShieldVpnService",
                it
            )
        }
    }

    override suspend fun toggleEngine() {
        when (engineState.value) {
            EngineState.RUNNING, EngineState.STARTING -> stopEngine()
            else -> startEngine()
        }
    }

    /**
     * Runs a multi-stream throughput probe across all available lanes (Wi-Fi + Cellular
     * in parallel when Dual-Lane is enabled), measuring aggregate real-world speed.
     */
    override suspend fun runSpeedTest() = withContext(Dispatchers.IO) {
        if (dualLaneManager.dualLaneStats.value.isSpeedTestRunning) return@withContext
        dualLaneManager.setSpeedTestState(running = true)

        val resultMbps = try {
            val wifi = dualLaneManager.getWifiNetwork()
            val cell = dualLaneManager.getCellularNetwork()

            val targets: List<android.net.Network?> = when {
                wifi != null && cell != null -> listOf(wifi, wifi, cell, cell)
                wifi != null -> listOf(wifi, wifi)
                cell != null -> listOf(cell, cell)
                else -> listOf(null)
            }

            val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
            val startNs = System.nanoTime()

            val threads = targets.mapIndexed { idx, net ->
                Thread({ runSingleProbe(net, totalBytes) }, "aritrashield-probe-$idx").apply {
                    isDaemon = true
                    start()
                }
            }
            threads.forEach { t -> runCatching { t.join(10_000L) } }

            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
            round1((totalBytes.get() * 8.0) / (elapsedSec * 1_000_000.0))
        } catch (_: Exception) {
            0.0
        }

        dualLaneManager.setSpeedTestState(running = false, resultMbps = resultMbps)
    }

    private fun runSingleProbe(
        network: android.net.Network?,
        totalBytes: java.util.concurrent.atomic.AtomicLong
    ) {
        val socket = Socket()
        try {
            network?.bindSocket(socket)
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("speed.cloudflare.com", 80), 4000)
            socket.soTimeout = 5000
            val request = "GET /__down?bytes=2000000 HTTP/1.1\r\nHost: speed.cloudflare.com\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()

            val input: InputStream = socket.getInputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                totalBytes.addAndGet(read.toLong())
            }
        } catch (_: Exception) {
            // Best-effort probe on this lane
        } finally {
            runCatching { socket.close() }
        }
    }

    override suspend fun setAdBlockEnabled(enabled: Boolean) {
        preferences.setAdBlockEnabled(enabled)
        dnsFilterEngine.setEnabled(enabled)
        runCatching { netmerge.Netmerge.setAdBlockEnabled(enabled) }
        if (enabled) pushAdBlockRulesToGo(true)
    }

    override suspend fun setDomainBlocked(domain: String, blocked: Boolean) {
        dnsFilterEngine.setDomainOverride(domain, blocked)
        preferences.setDnsDomainOverride(domain, blocked)
        pushAdBlockRulesToGo()
        val reason = if (blocked) "Custom Blacklist" else "User Whitelist"
        database.dnsLogDao().updateDomainStatus(domain, blocked, reason)
    }

    override suspend fun clearDnsLogs() {
        database.dnsLogDao().clearLogs()
    }

    suspend fun importHostsFile(name: String, input: InputStream): Int {
        val count = dnsFilterEngine.importHostsFile(name, input)
        if (count > 0) pushAdBlockRulesToGo()
        return count
    }

    /** Reloads from the cached copies, after a list was removed or switched off. */
    suspend fun reloadBlocklists() {
        dnsFilterEngine.loadCachedBlocklists()
        pushAdBlockRulesToGo()
    }

    suspend fun deleteBlocklist(entity: BlocklistEntity) {
        database.blocklistDao().delete(entity)
        dnsFilterEngine.deleteCache(entity)
        reloadBlocklists()
    }

    suspend fun syncBlocklists(): Int {
        val count = dnsFilterEngine.syncRemoteBlocklists()
        pushAdBlockRulesToGo()
        return count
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
