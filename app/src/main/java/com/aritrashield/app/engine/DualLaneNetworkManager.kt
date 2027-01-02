package com.aritrashield.app.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Process
import android.util.Log
import com.aritrashield.app.data.model.DualLaneStats
import com.aritrashield.app.data.model.NetworkInterfaceStats
import com.aritrashield.app.data.model.PowerProfile
import com.aritrashield.app.data.model.SpeedMetrics
import com.aritrashield.app.data.model.TunMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Keeps Wi-Fi / Ethernet and mobile data available at the same time and tells the engine about them.
 *
 * - Wi-Fi and Ethernet are watched all the time (no radio cost).
 * - Mobile data is requested while it is useful (see [wantsCellular]) and released
 *   [CELLULAR_RELEASE_MS] after it stops being useful, but never in the middle of a transfer.
 * - The tunnel stays the same while the screen goes on and off, so open connections survive.
 */
class DualLaneNetworkManager(context: Context) {

    companion object {
        private const val TAG = "DualLaneNetworkManager"
        private const val NAME_WIFI = "Wi-Fi"
        private const val NAME_CELL = "Mobile data"
        private const val NAME_ETH = "Ethernet"

        private const val CELLULAR_RELEASE_MS = 30_000L
        private const val BUSY_BYTES_PER_SEC = 32 * 1024.0
        private const val UI_SAMPLE_INTERVAL_MS = 2_000L
    }

    data class TrackedLink(
        val name: String,
        val transport: Int,
        val network: Network,
        val caps: NetworkCapabilities?,
        val link: LinkProperties?,
        val hasV4: Boolean,
        val hasV6: Boolean,
        val downKbps: Int,
        val subnets: List<String>
    )

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var sampleJob: Job? = null
    private var cellularReleaseJob: Job? = null

    @Volatile
    private var isMonitoring = false
    @Volatile
    private var isUiVisible = false
    @Volatile
    private var isScreenInteractive = true
    @Volatile
    private var powerProfile: PowerProfile = PowerProfile.SMART_SPILLOVER
    @Volatile
    private var currentTunMode: TunMode = TunMode.DNS_ONLY
    @Volatile
    private var firewallNeedsEngine = false
    @Volatile
    private var firewallNeedsMobile = false

    private var peakCombinedMbps = 0.0
    private var peakBoostMbps = 0.0
    private var dualActiveMs = 0L
    private var lastSampleMs = 0L

    private val lock = Any()
    private val links = LinkedHashMap<Network, Pair<Int, LinkProperties?>>()
    private val capsMap = HashMap<Network, NetworkCapabilities?>()
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var ethernetCallback: ConnectivityManager.NetworkCallback? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var onNetworksChanged: ((List<TrackedLink>) -> Unit)? = null

    @Volatile
    var onModeReconfigureNeeded: ((TunMode) -> Unit)? = null

    private val _dualLaneStats = MutableStateFlow(DualLaneStats())
    val dualLaneStats: StateFlow<DualLaneStats> = _dualLaneStats.asStateFlow()

    private val _speedMetrics = MutableStateFlow(SpeedMetrics())
    val speedMetrics: StateFlow<SpeedMetrics> = _speedMetrics.asStateFlow()

    private val _diagLogs = MutableStateFlow<List<com.aritrashield.app.data.model.DiagLogItem>>(emptyList())
    val diagLogs: StateFlow<List<com.aritrashield.app.data.model.DiagLogItem>> = _diagLogs.asStateFlow()
    private val diagIdSeq = AtomicLong(1L)

    fun clearDiagLogs() {
        _diagLogs.value = emptyList()
    }

    init {
        scope.launch { refreshPassiveLinkInfo() }
    }

    /** Reads the active link without requesting anything, so the UI is not blank before Start. */
    fun refreshPassiveLinkInfo() {
        if (isMonitoring) return
        runCatching {
            val active = connectivityManager.activeNetwork ?: return@runCatching
            val caps = connectivityManager.getNetworkCapabilities(active) ?: return@runCatching
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@runCatching
            val lp = connectivityManager.getLinkProperties(active)
            val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val info = NetworkInterfaceStats(
                name = if (isWifi) NAME_WIFI else "Mobile Data",
                isConnected = true,
                linkSpeedMbps = (caps.linkDownstreamBandwidthKbps / 1000).coerceAtLeast(0),
                localIp = extractIp(lp),
                signalStrengthPercent = extractSignalPercent(caps),
                dataUsedMb = 0.0,
                activeConnections = 0,
                weightPercent = 100,
                probeStatus = "ready"
            )
            _dualLaneStats.update { if (isWifi) it.copy(wifi = info) else it.copy(cellular = info) }
        }
    }

    /** The tunnel everything goes through is needed for merging and for the built-in firewall. */
    fun desiredTunMode(): TunMode =
        if (powerProfile != PowerProfile.ULTRA_ECO || firewallNeedsEngine) TunMode.FULL_TUNNEL else TunMode.DNS_ONLY

    private fun hasUsablePrimary(): Boolean = synchronized(lock) {
        links.any { (network, info) ->
            info.first != NetworkCapabilities.TRANSPORT_CELLULAR &&
                capsMap[network]?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
    }

    private fun wantsCellular(): Boolean = when {
        // Without a working Wi-Fi or Ethernet, mobile data is the only way out.
        !hasUsablePrimary() -> true
        desiredTunMode() == TunMode.DNS_ONLY -> false
        firewallNeedsMobile -> true
        powerProfile == PowerProfile.MAX_SPEED -> true
        powerProfile == PowerProfile.ULTRA_ECO -> false
        else -> isScreenInteractive
    }

    @Synchronized
    private fun updateCellular() {
        if (!isMonitoring) return
        if (wantsCellular()) {
            cellularReleaseJob?.cancel()
            cellularReleaseJob = null
            if (cellularCallback == null) {
                registerTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                _dualLaneStats.update { it.copy(cellularRadioRequested = true) }
                Log.i(TAG, "Mobile data requested")
            }
        } else if (cellularCallback != null && cellularReleaseJob?.isActive != true) {
            cellularReleaseJob = scope.launch {
                do {
                    delay(CELLULAR_RELEASE_MS)
                } while (mobileIsBusy())
                if (isMonitoring && !wantsCellular()) releaseCellular()
            }
        }
    }

    private fun mobileIsBusy(): Boolean = runCatching {
        val arr = JSONArray(netmerge.Netmerge.stats())
        (0 until arr.length()).map { arr.getJSONObject(it) }.any {
            it.optString("name").startsWith(NAME_CELL) &&
                it.optDouble("rateIn", 0.0) + it.optDouble("rateOut", 0.0) >= BUSY_BYTES_PER_SEC
        }
    }.getOrDefault(false)

    @Synchronized
    private fun releaseCellular() {
        val cb = cellularCallback ?: return
        unregisterCallback(cb)
        cellularCallback = null
        synchronized(lock) {
            val gone = links.filterValues { it.first == NetworkCapabilities.TRANSPORT_CELLULAR }.keys.toList()
            gone.forEach { links.remove(it); capsMap.remove(it) }
        }
        _dualLaneStats.update {
            it.copy(
                cellularRadioRequested = false,
                cellular = it.cellular.copy(isConnected = false, probeStatus = "sleeping", weightPercent = 0, liveMbps = 0.0)
            )
        }
        Log.i(TAG, "Mobile data released")
        pushNetworksToEngine()
    }

    fun startMonitoring() {
        if (isMonitoring) return
        isMonitoring = true
        registerTransport(NetworkCapabilities.TRANSPORT_WIFI)
        registerTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        updateCellular()
        applyEngineMode()
        updateSamplingLoopState()
    }

    @Synchronized
    fun stopMonitoring() {
        if (!isMonitoring) return
        isMonitoring = false

        sampleJob?.cancel()
        sampleJob = null
        cellularReleaseJob?.cancel()
        cellularReleaseJob = null

        unregisterCallback(wifiCallback)
        wifiCallback = null
        unregisterCallback(ethernetCallback)
        ethernetCallback = null
        unregisterCallback(cellularCallback)
        cellularCallback = null

        synchronized(lock) {
            links.clear()
            capsMap.clear()
        }

        peakCombinedMbps = 0.0
        peakBoostMbps = 0.0
        dualActiveMs = 0L
        lastSampleMs = 0L
        currentTunMode = TunMode.DNS_ONLY
        onNetworksChanged?.invoke(emptyList())
        _speedMetrics.value = SpeedMetrics()
        _dualLaneStats.update { DualLaneStats(powerProfile = powerProfile, lastTestResultMbps = it.lastTestResultMbps) }
        scope.launch { refreshPassiveLinkInfo() }
    }

    fun setScreenInteractive(interactive: Boolean) {
        isScreenInteractive = interactive
        updateSamplingLoopState()
        updateCellular()
    }

    fun setUiVisible(visible: Boolean) {
        isUiVisible = visible
        updateSamplingLoopState()
        if (visible && isMonitoring) scope.launch { updateStatsFromEngine(currentTracked()) }
    }

    fun setPowerProfile(profile: PowerProfile) {
        powerProfile = profile
        _dualLaneStats.update { it.copy(powerProfile = profile) }
        reevaluate()
    }

    fun setFirewallNeeds(engine: Boolean, mobile: Boolean) {
        firewallNeedsEngine = engine
        firewallNeedsMobile = mobile
        reevaluate()
    }

    private fun reevaluate() {
        if (!isMonitoring) return
        updateCellular()
        applyEngineMode()
        if (desiredTunMode() != currentTunMode) onModeReconfigureNeeded?.invoke(desiredTunMode())
    }

    fun setCurrentTunMode(mode: TunMode) {
        currentTunMode = mode
        _dualLaneStats.update { it.copy(tunMode = mode) }
        updateSamplingLoopState()
    }

    fun getPowerProfile(): PowerProfile = powerProfile

    private fun registerTransport(transport: Int) {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(transport)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(lock) {
                    links[network] = transport to connectivityManager.getLinkProperties(network)
                    capsMap[network] = connectivityManager.getNetworkCapabilities(network)
                }
                changed()
            }

            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                synchronized(lock) { links[network] = transport to lp }
                pushNetworksToEngine()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val significant = synchronized(lock) {
                    val old = capsMap.put(network, caps)
                    old == null ||
                        old.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) !=
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                        kotlin.math.abs(caps.linkDownstreamBandwidthKbps - old.linkDownstreamBandwidthKbps) >
                        old.linkDownstreamBandwidthKbps / 4
                }
                if (significant) changed()
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    links.remove(network)
                    capsMap.remove(network)
                }
                changed()
            }

            private fun changed() {
                updateCellular()
                pushNetworksToEngine()
            }
        }

        runCatching {
            // Only mobile data is "requested" (which keeps its radio up); the others are only watched.
            if (transport == NetworkCapabilities.TRANSPORT_CELLULAR) {
                connectivityManager.requestNetwork(request, cb)
            } else {
                connectivityManager.registerNetworkCallback(request, cb)
            }
            when (transport) {
                NetworkCapabilities.TRANSPORT_WIFI -> wifiCallback = cb
                NetworkCapabilities.TRANSPORT_ETHERNET -> ethernetCallback = cb
                NetworkCapabilities.TRANSPORT_CELLULAR -> cellularCallback = cb
            }
        }.onFailure {
            Log.w(TAG, "Failed to watch transport $transport", it)
        }
    }

    private fun unregisterCallback(cb: ConnectivityManager.NetworkCallback?) {
        if (cb == null) return
        runCatching { connectivityManager.unregisterNetworkCallback(cb) }
    }

    fun setSpeedTestState(running: Boolean, resultMbps: Double? = _dualLaneStats.value.lastTestResultMbps) {
        _dualLaneStats.update { it.copy(isSpeedTestRunning = running, lastTestResultMbps = resultMbps) }
    }

    fun getWifiNetwork(): Network? = currentTracked().firstOrNull {
        it.transport == NetworkCapabilities.TRANSPORT_WIFI
    }?.network

    fun getCellularNetwork(): Network? = currentTracked().firstOrNull {
        it.transport == NetworkCapabilities.TRANSPORT_CELLULAR
    }?.network

    /** The usable links, Wi-Fi and Ethernet first (Android treats the first underlying one as primary). */
    fun currentTracked(): List<TrackedLink> {
        val (snapshot, capsSnap) = synchronized(lock) {
            links.toList() to HashMap(capsMap)
        }
        val seen = HashMap<String, Int>()
        return snapshot.map { (network, info) ->
            val (transport, lp) = info
            val base = when (transport) {
                NetworkCapabilities.TRANSPORT_WIFI -> NAME_WIFI
                NetworkCapabilities.TRANSPORT_ETHERNET -> NAME_ETH
                else -> NAME_CELL
            }
            val n = (seen[base] ?: 0) + 1
            seen[base] = n
            val caps = capsSnap[network]
            TrackedLink(
                name = if (n == 1) base else "$base $n",
                transport = transport,
                network = network,
                caps = caps,
                link = lp,
                hasV4 = hasV4(lp),
                hasV6 = hasV6(lp),
                downKbps = (caps?.linkDownstreamBandwidthKbps ?: 0).coerceAtLeast(0),
                subnets = if (transport == NetworkCapabilities.TRANSPORT_CELLULAR) {
                    emptyList()
                } else {
                    lp?.linkAddresses.orEmpty().map { "${it.address.hostAddress}/${it.prefixLength}" }
                }
            )
        }.filter { it.hasV4 || it.hasV6 }
            .sortedBy { it.transport == NetworkCapabilities.TRANSPORT_CELLULAR }
    }

    fun applyEngineMode() {
        runCatching {
            netmerge.Netmerge.setIPv6Mode("auto")
            netmerge.Netmerge.setAutoWeights(true)
            netmerge.Netmerge.setAggressiveSpeed(powerProfile == PowerProfile.MAX_SPEED)
            // Stable and Battery Saver stay on Wi-Fi and only move to mobile data when it fails.
            val pinned = powerProfile == PowerProfile.FAILOVER || powerProfile == PowerProfile.ULTRA_ECO
            netmerge.Netmerge.setPrimaryOnly(if (pinned) NAME_WIFI else "")
        }.onFailure {
            Log.d(TAG, "Engine mode not ready yet: ${it.message}")
        }
    }

    fun pushNetworksToEngine() {
        val tracked = currentTracked()
        onNetworksChanged?.invoke(tracked)

        val arr = JSONArray()
        for (item in tracked) {
            arr.put(
                JSONObject()
                    .put("name", item.name)
                    .put("handle", item.network.networkHandle.toString())
                    .put("v4", item.hasV4)
                    .put("v6", item.hasV6)
                    .put("downKbps", item.downKbps.toDouble())
                    .put("subnets", JSONArray(item.subnets))
                    .put("phone", item.transport == NetworkCapabilities.TRANSPORT_CELLULAR)
            )
        }
        runCatching {
            netmerge.Netmerge.setNetworks(arr.toString())
        }.onFailure {
            Log.d(TAG, "setNetworks deferred: ${it.message}")
        }

        if (isUiVisible) updateStatsFromEngine(tracked)
    }

    /** Samples statistics only while someone can see them. */
    private fun updateSamplingLoopState() {
        val shouldRun = isMonitoring && isScreenInteractive && isUiVisible && currentTunMode == TunMode.FULL_TUNNEL
        if (!shouldRun) {
            sampleJob?.cancel()
            sampleJob = null
            return
        }
        if (sampleJob?.isActive == true) return
        lastSampleMs = System.currentTimeMillis()
        sampleJob = scope.launch {
            while (isActive) {
                delay(UI_SAMPLE_INTERVAL_MS)
                updateStatsFromEngine(currentTracked())
            }
        }
    }

    private fun updateStatsFromEngine(tracked: List<TrackedLink>) {
        val nowMs = System.currentTimeMillis()
        val dtMs = if (lastSampleMs > 0L) (nowMs - lastSampleMs).coerceIn(0L, 10_000L) else 0L
        lastSampleMs = nowMs

        val engineMap = HashMap<String, JSONObject>()
        if (currentTunMode == TunMode.FULL_TUNNEL) {
            val json = runCatching { netmerge.Netmerge.stats() }.getOrNull().orEmpty()
            if (json.isNotBlank()) {
                runCatching {
                    val arr = JSONArray(json)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.optBoolean("present", false)) {
                            engineMap[o.optString("name")] = o
                        }
                    }
                }
            }
        }

        val totalWeight = engineMap.values.sumOf { it.optDouble("weight", 0.0).coerceAtLeast(0.0) }
        val wifiLink = tracked.firstOrNull { it.transport == NetworkCapabilities.TRANSPORT_WIFI }
        val cellLink = tracked.firstOrNull { it.transport == NetworkCapabilities.TRANSPORT_CELLULAR }
        val wifiObj = wifiLink?.let { engineMap[it.name] }
        val cellObj = cellLink?.let { engineMap[it.name] }

        val wifiDownBps = wifiObj?.optDouble("rateIn", 0.0) ?: 0.0
        val wifiUpBps = wifiObj?.optDouble("rateOut", 0.0) ?: 0.0
        val cellDownBps = cellObj?.optDouble("rateIn", 0.0) ?: 0.0
        val cellUpBps = cellObj?.optDouble("rateOut", 0.0) ?: 0.0

        val wifiDownMbps = bytesPerSecToMbps(wifiDownBps)
        val wifiUpMbps = bytesPerSecToMbps(wifiUpBps)
        val cellDownMbps = bytesPerSecToMbps(cellDownBps)
        val cellUpMbps = bytesPerSecToMbps(cellUpBps)

        val wifiWeightPct = weightPercent(wifiObj, totalWeight, fallbackCount = listOfNotNull(wifiObj, cellObj).size)
        val cellWeightPct = weightPercent(cellObj, totalWeight, fallbackCount = listOfNotNull(wifiObj, cellObj).size)

        val wifiStats = buildInterfaceStats("Wi-Fi", wifiLink, wifiObj, round1(wifiDownMbps + wifiUpMbps), wifiWeightPct, wifiDownBps, wifiUpBps)
        val cellStats = buildInterfaceStats("Mobile Data", cellLink, cellObj, round1(cellDownMbps + cellUpMbps), cellWeightPct, cellDownBps, cellUpBps)

        val combinedDownBps = wifiDownBps + cellDownBps
        val combinedUpBps = wifiUpBps + cellUpBps
        val combinedDown = wifiDownMbps + cellDownMbps
        val singleMaxDown = maxOf(wifiDownMbps, cellDownMbps)
        val bothActive = (wifiDownBps + wifiUpBps) >= 2048.0 && (cellDownBps + cellUpBps) >= 2048.0
        val boostMbps = if (bothActive) (combinedDown - singleMaxDown).coerceAtLeast(0.0) else 0.0
        val boostPct = if (bothActive && singleMaxDown > 0.05) {
            ((boostMbps / singleMaxDown) * 100.0).roundToInt().coerceIn(0, 100)
        } else 0

        if (bothActive) dualActiveMs += dtMs
        if (combinedDown > peakCombinedMbps) peakCombinedMbps = combinedDown
        if (boostMbps > peakBoostMbps) peakBoostMbps = boostMbps

        val bestRtt = listOf(wifiStats.rttMs, cellStats.rttMs).filter { it > 0 }.minOrNull() ?: 0
        val cacheHits = if (currentTunMode == TunMode.FULL_TUNNEL) runCatching { netmerge.Netmerge.getDnsCacheHits() }.getOrDefault(0L) else _dualLaneStats.value.dnsCacheHits
        val failovers = if (currentTunMode == TunMode.FULL_TUNNEL) runCatching { netmerge.Netmerge.getDnsFailovers() }.getOrDefault(0L) else _dualLaneStats.value.dnsFailovers
        val timeouts = if (currentTunMode == TunMode.FULL_TUNNEL) runCatching { netmerge.Netmerge.getDnsTimeouts() }.getOrDefault(0L) else _dualLaneStats.value.dnsTimeouts

        if (currentTunMode == TunMode.FULL_TUNNEL) {
            val rawDiag = runCatching { netmerge.Netmerge.drainDiagEvents() }.getOrNull()
            if (!rawDiag.isNullOrBlank() && rawDiag != "[]") {
                runCatching {
                    val arr = JSONArray(rawDiag)
                    val added = ArrayList<com.aritrashield.app.data.model.DiagLogItem>(arr.length())
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        added.add(
                            com.aritrashield.app.data.model.DiagLogItem(
                                id = diagIdSeq.getAndIncrement(),
                                level = o.optString("level", "INFO"),
                                tag = o.optString("tag", "NET"),
                                message = o.optString("message", ""),
                                timestamp = o.optLong("timestamp", nowMs)
                            )
                        )
                    }
                    if (added.isNotEmpty()) {
                        _diagLogs.update { cur -> (added.reversed() + cur).take(80) }
                    }
                }
            }
        }

        _speedMetrics.value = SpeedMetrics(
            combinedMbps = round1(combinedDown),
            wifiMbps = round1(wifiDownMbps),
            cellularMbps = round1(cellDownMbps),
            uploadMbps = round1(wifiUpMbps + cellUpMbps),
            latencyMs = bestRtt,
            bindingBoostMbps = round1(boostMbps),
            bindingBoostPercent = boostPct,
            combinedDownBps = combinedDownBps,
            combinedUpBps = combinedUpBps,
            wifiDownBps = wifiDownBps,
            wifiUpBps = wifiUpBps,
            cellularDownBps = cellDownBps,
            cellularUpBps = cellUpBps
        )

        _dualLaneStats.update {
            it.copy(
                powerProfile = powerProfile,
                tunMode = currentTunMode,
                cellularRadioRequested = cellularCallback != null,
                appCpuSeconds = readAppCpuSeconds(),
                wifi = wifiStats,
                cellular = cellStats,
                bindingBoostMbps = round1(boostMbps),
                bindingBoostPercent = boostPct,
                peakCombinedMbps = round1(peakCombinedMbps),
                peakBoostMbps = round1(peakBoostMbps),
                dualActiveSeconds = dualActiveMs / 1000L,
                dnsCacheHits = cacheHits,
                dnsFailovers = failovers,
                dnsTimeouts = timeouts
            )
        }
    }

    private fun readAppCpuSeconds(): Double = runCatching {
        round1(Process.getElapsedCpuTime() / 1000.0)
    }.getOrDefault(0.0)

    private fun buildInterfaceStats(
        displayName: String,
        link: TrackedLink?,
        engineObj: JSONObject?,
        liveMbps: Double,
        weightPercent: Int,
        downBps: Double = 0.0,
        upBps: Double = 0.0
    ): NetworkInterfaceStats {
        if (link == null) {
            val status = if (displayName == "Mobile Data" && cellularCallback == null) "sleeping" else "offline"
            return NetworkInterfaceStats(displayName, false, 0, "—", 0, 0.0, 0, 0.0, 0, status, 0, 0.0, 0.0, 0)
        }
        val state4 = engineObj?.optString("state", "-") ?: "-"
        val state6 = engineObj?.optString("state6", "-") ?: "-"
        val probeStatus = when {
            currentTunMode == TunMode.DNS_ONLY -> if (link.caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) "ready (kernel)" else "standby"
            state4 == "up" || state6 == "up" -> "up"
            state4 == "checking" || state6 == "checking" -> "checking"
            state4 == "-" && state6 == "-" -> "ready"
            else -> "no internet"
        }
        val bytesIn = engineObj?.optLong("bytesIn", 0L) ?: 0L
        val bytesOut = engineObj?.optLong("bytesOut", 0L) ?: 0L
        return NetworkInterfaceStats(
            name = displayName,
            isConnected = true,
            linkSpeedMbps = (link.downKbps / 1000).coerceAtLeast(0),
            localIp = extractIp(link.link),
            signalStrengthPercent = extractSignalPercent(link.caps),
            dataUsedMb = round1((bytesIn + bytesOut) / (1024.0 * 1024.0)),
            activeConnections = engineObj?.optInt("active", 0) ?: 0,
            liveMbps = liveMbps,
            weightPercent = weightPercent,
            probeStatus = probeStatus,
            rttMs = engineObj?.optInt("rttMs", 0) ?: 0,
            downBps = downBps,
            upBps = upBps,
            failedCount = engineObj?.optInt("failed", 0) ?: 0
        )
    }

    private fun weightPercent(obj: JSONObject?, totalWeight: Double, fallbackCount: Int): Int {
        if (obj == null) return 0
        if (totalWeight <= 0.0) return if (fallbackCount > 0) 100 / fallbackCount else 0
        val w = obj.optDouble("weight", 0.0).coerceAtLeast(0.0)
        return ((w / totalWeight) * 100.0).roundToInt().coerceIn(0, 100)
    }

    private fun hasV4(lp: LinkProperties?): Boolean {
        if (lp == null) return false
        if (lp.linkAddresses.any { it.address is Inet4Address }) return true
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lp.nat64Prefix != null
    }

    private fun hasV6(lp: LinkProperties?): Boolean {
        if (lp == null) return false
        return lp.linkAddresses.any {
            val a = it.address
            a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress &&
                (a.address[0].toInt() and 0xfe) != 0xfc
        }
    }

    private fun extractIp(link: LinkProperties?): String {
        val v4 = link?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        if (v4 != null) return v4.hostAddress ?: "—"
        val v6 = link?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet6Address && !it.isLinkLocalAddress && !it.isLoopbackAddress }
        return v6?.hostAddress ?: "—"
    }

    private fun extractSignalPercent(caps: NetworkCapabilities?): Int {
        if (caps == null) return 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val dbm = caps.signalStrength
            if (dbm != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED && dbm != Int.MIN_VALUE) {
                return when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                        (((dbm + 95) / 55.0) * 100.0).roundToInt().coerceIn(5, 100)
                    else ->
                        (((dbm + 120) / 60.0) * 100.0).roundToInt().coerceIn(5, 100)
                }
            }
        }
        return if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 80 else 45
    }

    private fun bytesPerSecToMbps(bytesPerSec: Double): Double = (bytesPerSec * 8.0) / 1_000_000.0
    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
