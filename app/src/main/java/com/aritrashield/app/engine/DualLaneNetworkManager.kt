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
import com.aritrashield.app.data.model.DualLaneMode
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
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Zero-waste Dual-Lane network coordinator supporting Hybrid Dual-Mode TUN:
 *
 * - **Strict Lazy Cellular Acquisition:** On startup in [PowerProfile.ULTRA_ECO] (default),
 *   if Wi-Fi is already connected and healthy, `TRANSPORT_CELLULAR` is NOT requested so the
 *   5G/LTE modem remains in deep sleep even during active browsing/streaming.
 * - **On-Demand Cellular Wakeup & Release:** Cellular is requested ONLY when Mode B
 *   ([TunMode.FULL_TUNNEL]) requires bonding (Max Speed, Smart Spillover, Boost Now, or Wi-Fi
 *   degradation `RSSI < -75 dBm` / `RTT > 180 ms` / loss). After 20 s of recovery/idle
 *   (or 10 s after `ACTION_SCREEN_OFF`), the Cellular `NetworkCallback` is unregistered.
 * - **Zero Background Polling Loops:** The UI stats sampler runs ONLY while the screen is on,
 *   the app UI is visible (`isUiVisible`), AND Mode B (`FULL_TUNNEL`) is active.
 */
class DualLaneNetworkManager(context: Context) {

    companion object {
        private const val TAG = "DualLaneNetworkManager"
        private const val NAME_WIFI = "Wi-Fi"
        private const val NAME_CELL = "Mobile data"
        private const val NAME_ETH = "Ethernet"

        private const val WIFI_WEAK_RSSI_DBM = -75
        private const val WIFI_DEGRADED_RTT_MS = 180
        private const val CELLULAR_RELEASE_IDLE_MS = 20_000L
        private const val UI_SAMPLE_INTERVAL_MS = 2_000L
        private const val HIGH_LOAD_BPS = 512L * 1024L // 512 KB/s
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
    private var powerProfile: PowerProfile = PowerProfile.ULTRA_ECO
    @Volatile
    private var currentTunMode: TunMode = TunMode.DNS_ONLY
    @Volatile
    private var boostNowActive: Boolean = false

    private var peakCombinedMbps = 0.0
    private var peakBoostMbps = 0.0
    private var dualActiveMs = 0L
    private var lastSampleMs = 0L
    private var lastWifiRttMs = 0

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

    /** Reads current system active link properties passively so the UI never looks blank before Start. */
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
                        weightPercent = 100,
                        probeStatus = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "ready" else "standby"
                    )
                    if (isWifi) wifiStats = info
                    if (isCell) cellStats = info
                }
            }
            _dualLaneStats.update {
                it.copy(
                    wifi = wifiStats ?: it.wifi.copy(isConnected = false, probeStatus = "offline", weightPercent = 0),
                    cellular = cellStats ?: it.cellular.copy(isConnected = false, probeStatus = "sleeping", weightPercent = 0),
                    appCpuSeconds = readAppCpuSeconds()
                )
            }
        }
    }

    /** Returns true if current Wi-Fi is connected, validated, strong RSSI, and low RTT. */
    fun isWifiHealthyAndStrong(): Boolean {
        val trackedWifi = currentTracked().firstOrNull { it.transport == NetworkCapabilities.TRANSPORT_WIFI }
            ?: return isSystemWifiValidatedAndStrong()
        val caps = trackedWifi.caps ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val dbm = caps.signalStrength
            if (dbm != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED && dbm != Int.MIN_VALUE && dbm < WIFI_WEAK_RSSI_DBM) {
                return false
            }
        }
        if (lastWifiRttMs > WIFI_DEGRADED_RTT_MS) return false
        return true
    }

    private fun isSystemWifiValidatedAndStrong(): Boolean {
        val active = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val dbm = caps.signalStrength
            if (dbm != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED && dbm != Int.MIN_VALUE && dbm < WIFI_WEAK_RSSI_DBM) {
                return false
            }
        }
        return true
    }

    /** Determines whether Mode B (`FULL_TUNNEL` MTU 8500) should be active right now. */
    fun desiredTunMode(): TunMode {
        if (!isScreenInteractive && powerProfile != PowerProfile.MAX_SPEED && !boostNowActive) {
            return TunMode.DNS_ONLY
        }
        return when (powerProfile) {
            PowerProfile.MAX_SPEED -> TunMode.FULL_TUNNEL
            PowerProfile.SMART_SPILLOVER -> TunMode.FULL_TUNNEL
            PowerProfile.ULTRA_ECO -> {
                if (boostNowActive) {
                    TunMode.FULL_TUNNEL
                } else if (!isWifiHealthyAndStrong() && hasCellularAvailablePassive()) {
                    TunMode.FULL_TUNNEL
                } else {
                    TunMode.DNS_ONLY
                }
            }
        }
    }

    private fun hasCellularAvailablePassive(): Boolean {
        return runCatching {
            android.provider.Settings.Global.getInt(
                appContext.contentResolver,
                android.provider.Settings.Global.AIRPLANE_MODE_ON,
                0
            ) == 0
        }.getOrDefault(true)
    }

    fun startMonitoring() {
        if (isMonitoring) return
        isMonitoring = true

        // Always register Wi-Fi and Ethernet passively (zero cellular radio cost).
        registerTransport(NetworkCapabilities.TRANSPORT_WIFI)
        registerTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

        val needCellularNow = when (powerProfile) {
            PowerProfile.MAX_SPEED -> true
            PowerProfile.SMART_SPILLOVER -> boostNowActive || !isWifiHealthyAndStrong()
            PowerProfile.ULTRA_ECO -> boostNowActive || !isWifiHealthyAndStrong()
        }

        // Strict Lazy Cellular Acquisition: keep Cellular NetworkRequest unregistered when Wi-Fi is healthy!
        if (needCellularNow) {
            ensureCellularRequested()
        } else {
            Log.i(TAG, "Strict lazy mode: Cellular NOT requested (Wi-Fi healthy, modem stays asleep)")
        }

        currentTunMode = desiredTunMode()
        _dualLaneStats.update {
            it.copy(
                tunMode = currentTunMode,
                cellularRadioRequested = cellularCallback != null,
                appCpuSeconds = readAppCpuSeconds()
            )
        }

        applyEngineMode()
        updateSamplingLoopState()
        pushNetworksToEngine()
    }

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
        lastWifiRttMs = 0
        boostNowActive = false
        currentTunMode = TunMode.DNS_ONLY
        onNetworksChanged?.invoke(emptyList())
        _speedMetrics.value = SpeedMetrics()
        _dualLaneStats.update {
            it.copy(
                tunMode = TunMode.DNS_ONLY,
                boostNowActive = false,
                cellularRadioRequested = false,
                appCpuSeconds = readAppCpuSeconds(),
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

    fun ensureCellularRequested() {
        if (!isMonitoring) return
        cellularReleaseJob?.cancel()
        cellularReleaseJob = null
        synchronized(this) {
            if (cellularCallback != null) return
            registerTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            _dualLaneStats.update { it.copy(cellularRadioRequested = true) }
            Log.i(TAG, "Lazy Cellular request ACTIVATED")
        }
    }

    /**
     * Releases the Cellular [ConnectivityManager.NetworkCallback] immediately so Android drops
     * the 5G/LTE radio out of RRC_CONNECTED tail state.
     */
    fun releaseCellularNow(reason: String) {
        synchronized(this) {
            val cb = cellularCallback ?: return
            unregisterCallback(cb)
            cellularCallback = null
            synchronized(lock) {
                val it = links.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.first == NetworkCapabilities.TRANSPORT_CELLULAR) {
                        capsMap.remove(e.key)
                        it.remove()
                    }
                }
            }
            _dualLaneStats.update {
                it.copy(
                    cellularRadioRequested = false,
                    cellular = it.cellular.copy(isConnected = false, probeStatus = "sleeping", weightPercent = 0, liveMbps = 0.0)
                )
            }
            Log.i(TAG, "Cellular callback RELEASED ($reason)")
        }
        pushNetworksToEngine()
    }

    /**
     * Schedules lazy release of the Cellular callback after [delayMs] (default 20 s recovery,
     * or 10 s after `ACTION_SCREEN_OFF`).
     */
    fun scheduleCellularRelease(delayMs: Long = CELLULAR_RELEASE_IDLE_MS, reason: String = "idle/recovery") {
        if (powerProfile == PowerProfile.MAX_SPEED || boostNowActive) return
        if (cellularCallback == null) return
        cellularReleaseJob?.cancel()
        cellularReleaseJob = scope.launch {
            delay(delayMs)
            if (!isMonitoring) return@launch
            if (powerProfile == PowerProfile.MAX_SPEED || boostNowActive) return@launch
            val combinedBps = _speedMetrics.value.combinedDownBps + _speedMetrics.value.combinedUpBps
            if (!isScreenInteractive || (isWifiHealthyAndStrong() && combinedBps < HIGH_LOAD_BPS)) {
                releaseCellularNow(reason)
                evaluateTunModeTransition()
            }
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        isScreenInteractive = interactive
        updateSamplingLoopState()
        if (!interactive) {
            if (powerProfile != PowerProfile.MAX_SPEED && !boostNowActive) {
                // 10s after screen-off, release Cellular and downshift to Zero-Copy DNS-Only Mode A.
                scheduleCellularRelease(delayMs = 10_000L, reason = "screen off 10s")
            }
        } else {
            cellularReleaseJob?.cancel()
            cellularReleaseJob = null
            evaluateTunModeTransition()
        }
    }

    fun setUiVisible(visible: Boolean) {
        isUiVisible = visible
        updateSamplingLoopState()
        if (visible) {
            _dualLaneStats.update { it.copy(appCpuSeconds = readAppCpuSeconds()) }
        }
    }

    fun setPowerProfile(profile: PowerProfile) {
        powerProfile = profile
        _dualLaneStats.update { it.copy(powerProfile = profile) }
        when (profile) {
            PowerProfile.MAX_SPEED -> ensureCellularRequested()
            PowerProfile.SMART_SPILLOVER -> {
                if (isWifiHealthyAndStrong()) {
                    scheduleCellularRelease(CELLULAR_RELEASE_IDLE_MS, "Smart Spillover Wi-Fi healthy")
                } else {
                    ensureCellularRequested()
                }
            }
            PowerProfile.ULTRA_ECO -> {
                if (!boostNowActive && isWifiHealthyAndStrong()) {
                    releaseCellularNow("Ultra-Eco selected")
                }
            }
        }
        applyEngineMode()
        evaluateTunModeTransition()
    }

    fun setBoostNow(active: Boolean) {
        boostNowActive = active
        _dualLaneStats.update { it.copy(boostNowActive = active) }
        if (active) {
            ensureCellularRequested()
        } else if (powerProfile == PowerProfile.ULTRA_ECO && isWifiHealthyAndStrong()) {
            scheduleCellularRelease(CELLULAR_RELEASE_IDLE_MS, "Boost ended")
        }
        evaluateTunModeTransition()
    }

    fun setCurrentTunMode(mode: TunMode) {
        currentTunMode = mode
        _dualLaneStats.update { it.copy(tunMode = mode) }
        updateSamplingLoopState()
    }

    fun getCurrentTunMode(): TunMode = currentTunMode
    fun getPowerProfile(): PowerProfile = powerProfile

    private fun evaluateTunModeTransition() {
        if (!isMonitoring) return
        val desired = desiredTunMode()
        if (desired != currentTunMode) {
            if (desired == TunMode.FULL_TUNNEL) {
                ensureCellularRequested()
            } else if (powerProfile == PowerProfile.ULTRA_ECO && !boostNowActive && isWifiHealthyAndStrong()) {
                scheduleCellularRelease(CELLULAR_RELEASE_IDLE_MS, "downshifted to DNS-Only")
            }
            onModeReconfigureNeeded?.invoke(desired)
        }
    }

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
                if (transport == NetworkCapabilities.TRANSPORT_WIFI && isWifiHealthyAndStrong()) {
                    scheduleCellularRelease(CELLULAR_RELEASE_IDLE_MS, "Wi-Fi recovered")
                }
                pushNetworksToEngine()
                evaluateTunModeTransition()
            }

            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                synchronized(lock) {
                    links[network] = transport to lp
                }
                pushNetworksToEngine()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val changed = synchronized(lock) {
                    val old = capsMap.put(network, caps)
                    val oldWeak = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && old != null) {
                        val s = old.signalStrength
                        s != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED && s != Int.MIN_VALUE && s < WIFI_WEAK_RSSI_DBM
                    } else false
                    val newWeak = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val s = caps.signalStrength
                        s != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED && s != Int.MIN_VALUE && s < WIFI_WEAK_RSSI_DBM
                    } else false
                    old == null ||
                        old.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                        oldWeak != newWeak ||
                        kotlin.math.abs(caps.linkDownstreamBandwidthKbps - old.linkDownstreamBandwidthKbps) > old.linkDownstreamBandwidthKbps / 4
                }
                if (changed) {
                    if (transport == NetworkCapabilities.TRANSPORT_WIFI && isWifiHealthyAndStrong()) {
                        scheduleCellularRelease(CELLULAR_RELEASE_IDLE_MS, "Wi-Fi validated/strong")
                    }
                    pushNetworksToEngine()
                    evaluateTunModeTransition()
                }
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    links.remove(network)
                    capsMap.remove(network)
                }
                if (transport == NetworkCapabilities.TRANSPORT_WIFI) {
                    // Wi-Fi dropped — wake Cellular immediately for seamless failover.
                    ensureCellularRequested()
                }
                pushNetworksToEngine()
                evaluateTunModeTransition()
            }
        }

        runCatching {
            connectivityManager.requestNetwork(request, cb)
            synchronized(this) {
                when (transport) {
                    NetworkCapabilities.TRANSPORT_WIFI -> wifiCallback = cb
                    NetworkCapabilities.TRANSPORT_ETHERNET -> ethernetCallback = cb
                    NetworkCapabilities.TRANSPORT_CELLULAR -> cellularCallback = cb
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to request transport $transport", it)
        }
    }

    private fun unregisterCallback(cb: ConnectivityManager.NetworkCallback?) {
        if (cb == null) return
        runCatching { connectivityManager.unregisterNetworkCallback(cb) }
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
            netmerge.Netmerge.setIPv6Mode("auto")
            if (!state.enabled && powerProfile != PowerProfile.MAX_SPEED && !boostNowActive) {
                netmerge.Netmerge.setAggressiveSpeed(false)
                netmerge.Netmerge.setAutoWeights(false)
                netmerge.Netmerge.setPrimaryOnly(NAME_WIFI)
                return@runCatching
            }
            when {
                powerProfile == PowerProfile.SMART_SPILLOVER -> {
                    // Upstream net-merge standby() keeps light flows on Wi-Fi (cellular sleeps)
                    // and automatically spills over to cellular when Wi-Fi hits >= 3 busy flows or >= 1 Mbit/s.
                    netmerge.Netmerge.setPrimaryOnly("")
                    netmerge.Netmerge.setAggressiveSpeed(false)
                    netmerge.Netmerge.setAutoWeights(true)
                }
                state.mode == DualLaneMode.SMART_BALANCE -> {
                    netmerge.Netmerge.setPrimaryOnly("")
                    netmerge.Netmerge.setAggressiveSpeed(true)
                    netmerge.Netmerge.setAutoWeights(true)
                }
                state.mode == DualLaneMode.SPEED_BOOST -> {
                    netmerge.Netmerge.setPrimaryOnly("")
                    netmerge.Netmerge.setAggressiveSpeed(false)
                    netmerge.Netmerge.setAutoWeights(false)
                }
                state.mode == DualLaneMode.FAILOVER -> {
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

        if (currentTunMode == TunMode.FULL_TUNNEL) {
            val arr = JSONArray()
            for (item in tracked) {
                val obj = JSONObject()
                    .put("name", item.name)
                    .put("handle", item.network.networkHandle.toString())
                    .put("v4", item.hasV4)
                    .put("v6", item.hasV6)
                    .put("downKbps", item.downKbps.toDouble())
                    .put("subnets", JSONArray(item.subnets))
                    .put("phone", item.transport == NetworkCapabilities.TRANSPORT_CELLULAR)
                arr.put(obj)
            }
            runCatching {
                netmerge.Netmerge.setNetworks(arr.toString())
            }.onFailure {
                Log.d(TAG, "setNetworks deferred: ${it.message}")
            }
        }

        if (isUiVisible || !isMonitoring) {
            updateStatsFromEngine(tracked)
        }
    }

    /**
     * Runs the stats sampler ONLY while the screen is ON, the UI is visible, AND Full-Tunnel
     * Mode B is active — completely canceling it during screen-off, background UI, or DNS-Only Mode A.
     */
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
            while (isActive && isMonitoring && isScreenInteractive && isUiVisible && currentTunMode == TunMode.FULL_TUNNEL) {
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
        lastWifiRttMs = wifiStats.rttMs

        val combinedDownBps = wifiDownBps + cellDownBps
        val combinedUpBps = wifiUpBps + cellUpBps
        val combinedDown = wifiDownMbps + cellDownMbps
        val singleMaxDown = maxOf(wifiDownMbps, cellDownMbps)
        val bothActive = (wifiDownBps + wifiUpBps) >= 2048.0 && (cellDownBps + cellUpBps) >= 2048.0
        val boostMbps = if (bothActive) (combinedDown - singleMaxDown).coerceAtLeast(0.0) else 0.0
        val boostPct = if (bothActive && singleMaxDown > 0.05) {
            ((boostMbps / singleMaxDown) * 100.0).roundToInt().coerceIn(0, 100)
        } else 0

        if (bothActive && _dualLaneStats.value.enabled) dualActiveMs += dtMs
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
                boostNowActive = boostNowActive,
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
