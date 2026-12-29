package com.aritrashield.app.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import com.aritrashield.app.data.model.DualLaneMode
import com.aritrashield.app.data.model.DualLaneStats
import com.aritrashield.app.data.model.NetworkInterfaceStats
import com.aritrashield.app.data.model.SpeedMetrics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.Socket
import kotlin.math.roundToInt

/**
 * Dual-Lane network coordinator backed by the open-source `net-merge` Go bonding engine
 * (gVisor + tun2socks + `android_setsocknetwork()`).
 *
 * - Keeps Wi-Fi, Mobile Data, and Ethernet radios simultaneously alive via `requestNetwork`
 *   with `NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_NOT_VPN`.
 * - Detects IPv4 capability on IPv6-only cellular networks via `LinkProperties.nat64Prefix` (464XLAT/CLAT).
 * - Reports local LAN subnets to the engine so routers, NAS devices, and cameras remain directly reachable.
 * - Continuously pulls real measured throughput, active flow counts, probe health, and
 *   speed-based auto-weights from `netmerge.Netmerge.stats()`.
 */
class DualLaneNetworkManager(context: Context) {

    companion object {
        private const val TAG = "DualLaneNetworkManager"
        private const val NAME_WIFI = "Wi-Fi"
        private const val NAME_CELL = "Mobile data"
        private const val NAME_ETH = "Ethernet"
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

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sampleJob: Job? = null
    @Volatile
    private var isMonitoring = false

    private var peakCombinedMbps = 0.0
    private var peakBoostMbps = 0.0
    private var dualActiveMs = 0L
    private var lastSampleMs = 0L

    private val lock = Any()
    private val links = LinkedHashMap<Network, Pair<Int, LinkProperties?>>()
    private val capsMap = HashMap<Network, NetworkCapabilities?>()
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()

    @Volatile
    var onNetworksChanged: ((List<TrackedLink>) -> Unit)? = null

    private val _dualLaneStats = MutableStateFlow(DualLaneStats())
    val dualLaneStats: StateFlow<DualLaneStats> = _dualLaneStats.asStateFlow()

    private val _speedMetrics = MutableStateFlow(SpeedMetrics())
    val speedMetrics: StateFlow<SpeedMetrics> = _speedMetrics.asStateFlow()

    private val _diagLogs = MutableStateFlow<List<com.aritrashield.app.data.model.DiagLogItem>>(emptyList())
    val diagLogs: StateFlow<List<com.aritrashield.app.data.model.DiagLogItem>> = _diagLogs.asStateFlow()
    private val diagIdSeq = java.util.concurrent.atomic.AtomicLong(1L)

    fun clearDiagLogs() {
        _diagLogs.value = emptyList()
    }

    init {
        scope.launch { refreshPassiveLinkInfo() }
    }

    /** Reads current system Wi-Fi / Cellular link properties passively so the UI never looks blank before Start. */
    fun refreshPassiveLinkInfo() {
        if (isMonitoring) return
        runCatching {
            val active = connectivityManager.activeNetwork
            var wifiStats: NetworkInterfaceStats? = null
            var cellStats: NetworkInterfaceStats? = null
            if (active != null) {
                val caps = connectivityManager.getNetworkCapabilities(active)
                if (caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    val lp = connectivityManager.getLinkProperties(active)
                    val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    val isCell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    val info = NetworkInterfaceStats(
                        name = if (isWifi) "Wi-Fi" else "Mobile Data",
                        isConnected = true,
                        linkSpeedMbps = (caps.linkDownstreamBandwidthKbps / 1000).coerceAtLeast(0),
                        localIp = extractIp(lp),
                        signalStrengthPercent = extractSignalPercent(caps),
                        dataUsedMb = 0.0,
                        activeConnections = 0,
                        liveMbps = 0.0,
                        weightPercent = 0,
                        probeStatus = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "ready" else "standby"
                    )
                    if (isWifi) wifiStats = info
                    if (isCell) cellStats = info
                }
            }
            val activeCount = listOfNotNull(wifiStats, cellStats).size
            val share = if (activeCount > 0) 100 / activeCount else 0
            _dualLaneStats.update {
                it.copy(
                    wifi = wifiStats?.copy(weightPercent = share) ?: it.wifi.copy(isConnected = false, probeStatus = "offline"),
                    cellular = cellStats?.copy(weightPercent = share) ?: it.cellular.copy(isConnected = false, probeStatus = "offline")
                )
            }
        }
    }

    fun startMonitoring() {
        if (isMonitoring) return
        isMonitoring = true

        val transports = listOf(
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_ETHERNET
        )

        for (transport in transports) {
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
                    pushNetworksToEngine()
                }

                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                    synchronized(lock) {
                        links[network] = transport to lp
                    }
                    pushNetworksToEngine()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val changed = synchronized(lock) {
                        val old = capsMap.put(network, caps)?.linkDownstreamBandwidthKbps
                        old == null || kotlin.math.abs(caps.linkDownstreamBandwidthKbps - old) > old / 4
                    }
                    if (changed) {
                        pushNetworksToEngine()
                    }
                }

                override fun onLost(network: Network) {
                    synchronized(lock) {
                        links.remove(network)
                        capsMap.remove(network)
                    }
                    pushNetworksToEngine()
                }
            }

            runCatching {
                // requestNetwork (not registerNetworkCallback) keeps mobile radio alive alongside Wi-Fi.
                connectivityManager.requestNetwork(request, cb)
                synchronized(callbacks) { callbacks += cb }
            }.onFailure {
                Log.w(TAG, "Failed to request transport $transport", it)
            }
        }

        applyEngineMode()
        startSamplingLoop()
        pushNetworksToEngine()
    }

    fun stopMonitoring() {
        if (!isMonitoring) return
        isMonitoring = false

        sampleJob?.cancel()
        sampleJob = null

        val snapshot = synchronized(callbacks) {
            val copy = callbacks.toList()
            callbacks.clear()
            copy
        }
        for (cb in snapshot) {
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }

        synchronized(lock) {
            links.clear()
            capsMap.clear()
        }

        peakCombinedMbps = 0.0
        peakBoostMbps = 0.0
        dualActiveMs = 0L
        lastSampleMs = 0L
        onNetworksChanged?.invoke(emptyList())
        _speedMetrics.value = SpeedMetrics()
        _dualLaneStats.update {
            it.copy(
                wifi = NetworkInterfaceStats(NAME_WIFI, false, 0, "—", 0, 0.0, 0, 0.0, 0, "idle"),
                cellular = NetworkInterfaceStats("Mobile Data", false, 0, "—", 0, 0.0, 0, 0.0, 0, "idle"),
                bindingBoostMbps = 0.0,
                bindingBoostPercent = 0,
                peakCombinedMbps = 0.0,
                peakBoostMbps = 0.0,
                dualActiveSeconds = 0L
            )
        }
        scope.launch { refreshPassiveLinkInfo() }
    }

    fun setEnabled(enabled: Boolean) {
        _dualLaneStats.update { it.copy(enabled = enabled) }
        applyEngineMode()
        pushNetworksToEngine()
    }

    fun setMode(mode: DualLaneMode) {
        _dualLaneStats.update { it.copy(mode = mode) }
        applyEngineMode()
    }

    fun setSpeedTestState(running: Boolean, resultMbps: Double? = _dualLaneStats.value.lastTestResultMbps) {
        _dualLaneStats.update {
            it.copy(
                isSpeedTestRunning = running,
                lastTestResultMbps = resultMbps
            )
        }
    }

    fun getWifiNetwork(): Network? = currentTracked().firstOrNull {
        it.transport == NetworkCapabilities.TRANSPORT_WIFI
    }?.network

    fun getCellularNetwork(): Network? = currentTracked().firstOrNull {
        it.transport == NetworkCapabilities.TRANSPORT_CELLULAR
    }?.network

    fun getUnderlyingNetworksArray(): Array<Network>? {
        val list = currentTracked().map { it.network }
        return if (list.isEmpty()) null else list.toTypedArray()
    }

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
            val name = if (n == 1) base else "$base $n"
            val caps = capsSnap[network]
            val subnets = if (transport == NetworkCapabilities.TRANSPORT_CELLULAR) {
                emptyList()
            } else {
                lp?.linkAddresses.orEmpty().map { "${it.address.hostAddress}/${it.prefixLength}" }
            }
            TrackedLink(
                name = name,
                transport = transport,
                network = network,
                caps = caps,
                link = lp,
                hasV4 = hasV4(lp),
                hasV6 = hasV6(lp),
                downKbps = (caps?.linkDownstreamBandwidthKbps ?: 0).coerceAtLeast(0),
                subnets = subnets
            )
        }.filter { it.hasV4 || it.hasV6 }
    }

    fun applyEngineMode() {
        val state = _dualLaneStats.value
        runCatching {
            // Auto IPv6: uses IPv6 only if every usable link supports it, otherwise RSTs IPv6 so
            // Happy Eyeballs switches instantly to IPv4 and BOTH Wi-Fi + Mobile Data carry traffic.
            netmerge.Netmerge.setIPv6Mode("auto")
            if (!state.enabled) {
                netmerge.Netmerge.setAggressiveSpeed(false)
                netmerge.Netmerge.setAutoWeights(false)
                netmerge.Netmerge.setPrimaryOnly(NAME_WIFI)
                return@runCatching
            }
            when (state.mode) {
                DualLaneMode.SMART_BALANCE -> {
                    // Instant speed + RTT weighted allocation (sends most traffic to the fastest link).
                    netmerge.Netmerge.setPrimaryOnly("")
                    netmerge.Netmerge.setAggressiveSpeed(true)
                    netmerge.Netmerge.setAutoWeights(true)
                }
                DualLaneMode.SPEED_BOOST -> {
                    // Evenly splits parallel streams across all healthy lanes for peak aggregate speed.
                    netmerge.Netmerge.setPrimaryOnly("")
                    netmerge.Netmerge.setAggressiveSpeed(false)
                    netmerge.Netmerge.setAutoWeights(false)
                }
                DualLaneMode.FAILOVER -> {
                    // Keeps both links probed/warm; pins to Wi-Fi while healthy, instant failover on drop.
                    netmerge.Netmerge.setAggressiveSpeed(false)
                    netmerge.Netmerge.setAutoWeights(true)
                    netmerge.Netmerge.setPrimaryOnly(NAME_WIFI)
                }
            }
        }.onFailure {
            Log.d(TAG, "Engine mode not ready yet: ${it.message}")
        }
    }

    fun pushNetworksToEngine() {
        val tracked = currentTracked()
        onNetworksChanged?.invoke(tracked)

        val arr = JSONArray()
        for (item in tracked) {
            val obj = JSONObject()
                .put("name", item.name)
                .put("handle", item.network.networkHandle.toString())
                .put("v4", item.hasV4)
                .put("v6", item.hasV6)
                .put("downKbps", item.downKbps.toDouble())
                .put("subnets", JSONArray(item.subnets))
            arr.put(obj)
        }
        runCatching {
            netmerge.Netmerge.setNetworks(arr.toString())
        }.onFailure {
            Log.d(TAG, "setNetworks deferred: ${it.message}")
        }

        updateStatsFromEngine(tracked)
    }

    private fun startSamplingLoop() {
        sampleJob?.cancel()
        lastSampleMs = System.currentTimeMillis()
        sampleJob = scope.launch {
            while (isActive && isMonitoring) {
                // Suspend completely while screen is off to eliminate idle CPU wakeups.
                if (!AritraShieldVpnService.screenInteractive.value) {
                    AritraShieldVpnService.screenInteractive.first { it }
                    continue
                }
                delay(2000L)
                updateStatsFromEngine(currentTracked())
            }
        }
    }

    private fun updateStatsFromEngine(tracked: List<TrackedLink>) {
        val nowMs = System.currentTimeMillis()
        val dtMs = if (lastSampleMs > 0L) (nowMs - lastSampleMs).coerceIn(0L, 10_000L) else 0L
        lastSampleMs = nowMs

        val json = runCatching { netmerge.Netmerge.stats() }.getOrNull().orEmpty()
        val engineMap = HashMap<String, JSONObject>()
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

        val wifiStats = buildInterfaceStats(
            displayName = "Wi-Fi",
            link = wifiLink,
            engineObj = wifiObj,
            liveMbps = round1(wifiDownMbps + wifiUpMbps),
            weightPercent = wifiWeightPct,
            downBps = wifiDownBps,
            upBps = wifiUpBps
        )
        val cellStats = buildInterfaceStats(
            displayName = "Mobile Data",
            link = cellLink,
            engineObj = cellObj,
            liveMbps = round1(cellDownMbps + cellUpMbps),
            weightPercent = cellWeightPct,
            downBps = cellDownBps,
            upBps = cellUpBps
        )

        val combinedDownBps = wifiDownBps + cellDownBps
        val combinedUpBps = wifiUpBps + cellUpBps
        val combinedDown = wifiDownMbps + cellDownMbps
        val singleMaxDown = maxOf(wifiDownMbps, cellDownMbps)
        // Use 2 KB/s total threshold so binding gain reflects real-time browsing & streaming immediately.
        val bothActive = (wifiDownBps + wifiUpBps) >= 2048.0 && (cellDownBps + cellUpBps) >= 2048.0
        val boostMbps = if (bothActive) (combinedDown - singleMaxDown).coerceAtLeast(0.0) else 0.0
        val boostPct = if (bothActive && singleMaxDown > 0.05) {
            ((boostMbps / singleMaxDown) * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            0
        }

        if (bothActive && _dualLaneStats.value.enabled) {
            dualActiveMs += dtMs
        }
        if (combinedDown > peakCombinedMbps) peakCombinedMbps = combinedDown
        if (boostMbps > peakBoostMbps) peakBoostMbps = boostMbps

        val bestRtt = listOf(wifiStats.rttMs, cellStats.rttMs).filter { it > 0 }.minOrNull()
            ?: estimateLatencyMs(wifiStats.probeStatus, cellStats.probeStatus)

        val cacheHits = runCatching { netmerge.Netmerge.getDnsCacheHits() }.getOrDefault(0L)
        val failovers = runCatching { netmerge.Netmerge.getDnsFailovers() }.getOrDefault(0L)
        val timeouts = runCatching { netmerge.Netmerge.getDnsTimeouts() }.getOrDefault(0L)

        // Drain Go diagnostic events (DNS timeouts, failovers, TCP retries, link flips).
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
            return NetworkInterfaceStats(
                name = displayName,
                isConnected = false,
                linkSpeedMbps = 0,
                localIp = "—",
                signalStrengthPercent = 0,
                dataUsedMb = 0.0,
                activeConnections = 0,
                liveMbps = 0.0,
                weightPercent = 0,
                probeStatus = "offline",
                rttMs = 0,
                downBps = 0.0,
                upBps = 0.0,
                failedCount = 0
            )
        }

        val state4 = engineObj?.optString("state", "-") ?: "-"
        val state6 = engineObj?.optString("state6", "-") ?: "-"
        val probeStatus = when {
            state4 == "up" || state6 == "up" -> "up"
            state4 == "checking" || state6 == "checking" -> "checking"
            state4 == "-" && state6 == "-" -> "checking"
            else -> "no internet"
        }

        val bytesIn = engineObj?.optLong("bytesIn", 0L) ?: 0L
        val bytesOut = engineObj?.optLong("bytesOut", 0L) ?: 0L
        val active = engineObj?.optInt("active", 0) ?: 0
        val rttMs = engineObj?.optInt("rttMs", 0) ?: 0
        val failed = engineObj?.optInt("failed", 0) ?: 0

        return NetworkInterfaceStats(
            name = displayName,
            isConnected = true,
            linkSpeedMbps = (link.downKbps / 1000).coerceAtLeast(0),
            localIp = extractIp(link.link),
            signalStrengthPercent = extractSignalPercent(link.caps),
            dataUsedMb = round1((bytesIn + bytesOut) / (1024.0 * 1024.0)),
            activeConnections = active,
            liveMbps = liveMbps,
            weightPercent = weightPercent,
            probeStatus = probeStatus,
            rttMs = rttMs,
            downBps = downBps,
            upBps = upBps,
            failedCount = failed
        )
    }

    private fun weightPercent(obj: JSONObject?, totalWeight: Double, fallbackCount: Int): Int {
        if (obj == null) return 0
        if (totalWeight <= 0.0) return if (fallbackCount > 0) 100 / fallbackCount else 0
        val w = obj.optDouble("weight", 0.0).coerceAtLeast(0.0)
        return ((w / totalWeight) * 100.0).roundToInt().coerceIn(0, 100)
    }

    // Legacy socket binding helpers kept for compatibility with UnifiedNetworkEngineRepository speed test.
    fun bindSocket(socket: Socket, mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        val target = getWifiNetwork() ?: getCellularNetwork() ?: return null
        return runCatching { target.bindSocket(socket); target }.getOrNull()
    }

    fun bindDatagramSocket(socket: DatagramSocket, mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        val target = getWifiNetwork() ?: getCellularNetwork() ?: return null
        return runCatching { target.bindSocket(socket); target }.getOrNull()
    }

    fun releaseSocketTrack(network: Network?) = Unit

    private fun hasV4(lp: LinkProperties?): Boolean {
        if (lp == null) return false
        if (lp.linkAddresses.any { it.address is Inet4Address }) return true
        // IPv6-only cellular with 464XLAT still carries IPv4 via CLAT.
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
        val v4 = link?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        if (v4 != null) return v4.hostAddress ?: "—"
        val v6 = link?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet6Address && !it.isLinkLocalAddress && !it.isLoopbackAddress }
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

    private fun estimateLatencyMs(wifiStatus: String, cellStatus: String): Int = when {
        wifiStatus == "up" && cellStatus == "up" && _dualLaneStats.value.enabled -> 18
        wifiStatus == "up" -> 24
        cellStatus == "up" -> 38
        else -> 0
    }

    private fun bytesPerSecToMbps(bytesPerSec: Double): Double = (bytesPerSec * 8.0) / 1_000_000.0
    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
