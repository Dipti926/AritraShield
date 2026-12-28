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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlin.random.Random

enum class LaneType {
    WIFI,
    CELLULAR,
    DEFAULT
}

data class LaneCandidate(
    val type: LaneType,
    val network: Network?
)

/**
 * Event-driven Dual-Lane network coordinator inspired by Duolane.
 *
 * Simultaneously requests and monitors both [NetworkCapabilities.TRANSPORT_WIFI] and
 * [NetworkCapabilities.TRANSPORT_CELLULAR] (with [NetworkCapabilities.NET_CAPABILITY_NOT_VPN])
 * via [ConnectivityManager.NetworkCallback], assigns each outbound connection to a lane
 * with [Network.bindSocket], tracks real proxy byte throughput per lane, and notifies the
 * [AritraShieldVpnService] to update [android.net.VpnService.setUnderlyingNetworks].
 */
class DualLaneNetworkManager(context: Context) {

    companion object {
        private const val TAG = "DualLaneNetworkManager"
        private const val LANE_PENALTY_MS = 20_000L
    }

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var trafficJob: Job? = null
    private var isMonitoring = false

    @Volatile
    var onLanesChanged: ((Array<Network>?) -> Unit)? = null

    @Volatile
    private var wifiNetwork: Network? = null

    @Volatile
    private var cellularNetwork: Network? = null

    @Volatile
    private var wifiCaps: NetworkCapabilities? = null

    @Volatile
    private var cellularCaps: NetworkCapabilities? = null

    @Volatile
    private var wifiLink: LinkProperties? = null

    @Volatile
    private var cellularLink: LinkProperties? = null

    private val wifiPenaltyUntilMs = AtomicLong(0L)
    private val cellularPenaltyUntilMs = AtomicLong(0L)

    private val tieBreaker = AtomicInteger(0)
    private val wifiConnections = AtomicInteger(0)
    private val cellularConnections = AtomicInteger(0)

    // Real per-lane proxy byte counters (avoids TrafficStats TUN double-counting)
    private val wifiRxBytes = AtomicLong(0L)
    private val wifiTxBytes = AtomicLong(0L)
    private val cellRxBytes = AtomicLong(0L)
    private val cellTxBytes = AtomicLong(0L)

    private val _dualLaneStats = MutableStateFlow(
        DualLaneStats(
            enabled = false,
            mode = DualLaneMode.SMART_BALANCE,
            wifi = NetworkInterfaceStats(
                name = "Wi-Fi",
                isConnected = false,
                linkSpeedMbps = 0,
                localIp = "—",
                signalStrengthPercent = 0,
                dataUsedMb = 0.0,
                activeConnections = 0
            ),
            cellular = NetworkInterfaceStats(
                name = "Mobile Data",
                isConnected = false,
                linkSpeedMbps = 0,
                localIp = "—",
                signalStrengthPercent = 0,
                dataUsedMb = 0.0,
                activeConnections = 0
            )
        )
    )
    val dualLaneStats: StateFlow<DualLaneStats> = _dualLaneStats.asStateFlow()

    private val _speedMetrics = MutableStateFlow(SpeedMetrics())
    val speedMetrics: StateFlow<SpeedMetrics> = _speedMetrics.asStateFlow()

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.d(TAG, "Wi-Fi network available: $network")
            wifiNetwork = network
            wifiCaps = connectivityManager.getNetworkCapabilities(network)
            wifiLink = connectivityManager.getLinkProperties(network)
            wifiPenaltyUntilMs.set(0L)
            notifyUnderlyingNetworks()
            publishInterfaceStats()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            wifiNetwork = network
            wifiCaps = caps
            publishInterfaceStats()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            wifiNetwork = network
            wifiLink = linkProperties
            publishInterfaceStats()
        }

        override fun onLost(network: Network) {
            if (wifiNetwork == network) {
                Log.d(TAG, "Wi-Fi network lost")
                wifiNetwork = null
                wifiCaps = null
                wifiLink = null
                notifyUnderlyingNetworks()
                publishInterfaceStats()
            }
        }
    }

    private val cellularCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.d(TAG, "Cellular network available: $network")
            cellularNetwork = network
            cellularCaps = connectivityManager.getNetworkCapabilities(network)
            cellularLink = connectivityManager.getLinkProperties(network)
            cellularPenaltyUntilMs.set(0L)
            notifyUnderlyingNetworks()
            publishInterfaceStats()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            cellularNetwork = network
            cellularCaps = caps
            publishInterfaceStats()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            cellularNetwork = network
            cellularLink = linkProperties
            publishInterfaceStats()
        }

        override fun onLost(network: Network) {
            if (cellularNetwork == network) {
                Log.d(TAG, "Cellular network lost")
                cellularNetwork = null
                cellularCaps = null
                cellularLink = null
                notifyUnderlyingNetworks()
                publishInterfaceStats()
            }
        }
    }

    fun startMonitoring() {
        if (isMonitoring) return
        isMonitoring = true

        wifiRxBytes.set(0L)
        wifiTxBytes.set(0L)
        cellRxBytes.set(0L)
        cellTxBytes.set(0L)
        wifiPenaltyUntilMs.set(0L)
        cellularPenaltyUntilMs.set(0L)

        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cellularRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        runCatching {
            connectivityManager.requestNetwork(wifiRequest, wifiCallback)
        }.onFailure { Log.w(TAG, "Unable to request Wi-Fi network", it) }

        runCatching {
            connectivityManager.requestNetwork(cellularRequest, cellularCallback)
        }.onFailure { Log.w(TAG, "Unable to request Cellular network", it) }

        startTrafficSampling()
        notifyUnderlyingNetworks()
        publishInterfaceStats()
    }

    fun stopMonitoring() {
        if (!isMonitoring) return
        isMonitoring = false

        trafficJob?.cancel()
        trafficJob = null

        runCatching { connectivityManager.unregisterNetworkCallback(wifiCallback) }
        runCatching { connectivityManager.unregisterNetworkCallback(cellularCallback) }

        wifiNetwork = null
        cellularNetwork = null
        wifiCaps = null
        cellularCaps = null
        wifiLink = null
        cellularLink = null
        wifiConnections.set(0)
        cellularConnections.set(0)
        onLanesChanged?.invoke(null)

        _speedMetrics.value = SpeedMetrics()
        publishInterfaceStats()
    }

    fun setEnabled(enabled: Boolean) {
        _dualLaneStats.update { it.copy(enabled = enabled) }
    }

    fun setMode(mode: DualLaneMode) {
        _dualLaneStats.update { it.copy(mode = mode) }
    }

    fun setSpeedTestState(running: Boolean, resultMbps: Double? = _dualLaneStats.value.lastTestResultMbps) {
        _dualLaneStats.update {
            it.copy(
                isSpeedTestRunning = running,
                lastTestResultMbps = resultMbps
            )
        }
    }

    fun getWifiNetwork(): Network? = wifiNetwork
    fun getCellularNetwork(): Network? = cellularNetwork

    fun getUnderlyingNetworksArray(): Array<Network>? {
        val list = ArrayList<Network>(2)
        wifiNetwork?.let { list.add(it) }
        cellularNetwork?.let { list.add(it) }
        return if (list.isEmpty()) null else list.toTypedArray()
    }

    private fun notifyUnderlyingNetworks() {
        onLanesChanged?.invoke(getUnderlyingNetworksArray())
    }

    fun recordLaneFailure(lane: LaneType) {
        val until = System.currentTimeMillis() + LANE_PENALTY_MS
        when (lane) {
            LaneType.WIFI -> wifiPenaltyUntilMs.set(until)
            LaneType.CELLULAR -> cellularPenaltyUntilMs.set(until)
            LaneType.DEFAULT -> Unit
        }
    }

    fun recordLaneSuccess(lane: LaneType) {
        when (lane) {
            LaneType.WIFI -> wifiPenaltyUntilMs.set(0L)
            LaneType.CELLULAR -> cellularPenaltyUntilMs.set(0L)
            LaneType.DEFAULT -> Unit
        }
    }

    fun recordConnectionStart(lane: LaneType) {
        when (lane) {
            LaneType.WIFI -> wifiConnections.incrementAndGet()
            LaneType.CELLULAR -> cellularConnections.incrementAndGet()
            LaneType.DEFAULT -> Unit
        }
    }

    fun recordConnectionEnd(lane: LaneType) {
        when (lane) {
            LaneType.WIFI -> wifiConnections.updateAndGet { (it - 1).coerceAtLeast(0) }
            LaneType.CELLULAR -> cellularConnections.updateAndGet { (it - 1).coerceAtLeast(0) }
            LaneType.DEFAULT -> Unit
        }
    }

    fun recordBytes(lane: LaneType, rxBytes: Long, txBytes: Long) {
        when (lane) {
            LaneType.WIFI -> {
                if (rxBytes > 0) wifiRxBytes.addAndGet(rxBytes)
                if (txBytes > 0) wifiTxBytes.addAndGet(txBytes)
            }
            LaneType.CELLULAR -> {
                if (rxBytes > 0) cellRxBytes.addAndGet(rxBytes)
                if (txBytes > 0) cellTxBytes.addAndGet(txBytes)
            }
            LaneType.DEFAULT -> {
                // Attribute fallback default traffic to whichever lane is active
                if (wifiNetwork != null) {
                    if (rxBytes > 0) wifiRxBytes.addAndGet(rxBytes)
                    if (txBytes > 0) wifiTxBytes.addAndGet(txBytes)
                } else if (cellularNetwork != null) {
                    if (rxBytes > 0) cellRxBytes.addAndGet(rxBytes)
                    if (txBytes > 0) cellTxBytes.addAndGet(txBytes)
                }
            }
        }
    }

    /**
     * Returns an ordered list of candidate lanes (primary first, fallback second)
     * according to the current [DualLaneMode] and lane health penalties:
     * - [DualLaneMode.SPEED_BOOST] (Max Speed): least active connections, alternating on ties.
     * - [DualLaneMode.SMART_BALANCE] (Priority): weighted by bandwidth, defaulting to ~3:1 Wi-Fi.
     * - [DualLaneMode.FAILOVER] (Backup): Wi-Fi while healthy, else Cellular.
     */
    fun selectLaneCandidates(mode: DualLaneMode = _dualLaneStats.value.mode): List<LaneCandidate> {
        val now = System.currentTimeMillis()
        val wifi = wifiNetwork
        val cell = cellularNetwork
        val dualEnabled = _dualLaneStats.value.enabled

        if (wifi == null && cell == null) {
            return listOf(LaneCandidate(LaneType.DEFAULT, connectivityManager.activeNetwork))
        }
        if (wifi != null && cell == null) {
            return listOf(LaneCandidate(LaneType.WIFI, wifi))
        }
        if (cell != null && wifi == null) {
            return listOf(LaneCandidate(LaneType.CELLULAR, cell))
        }

        val wifiCand = LaneCandidate(LaneType.WIFI, wifi)
        val cellCand = LaneCandidate(LaneType.CELLULAR, cell)

        val wifiPenalized = now < wifiPenaltyUntilMs.get()
        val cellPenalized = now < cellularPenaltyUntilMs.get()

        if (!dualEnabled) {
            return listOf(wifiCand, cellCand)
        }

        if (wifiPenalized && !cellPenalized) return listOf(cellCand, wifiCand)
        if (cellPenalized && !wifiPenalized) return listOf(wifiCand, cellCand)

        val pickWifiFirst = when (mode) {
            DualLaneMode.SPEED_BOOST -> {
                val wActive = wifiConnections.get()
                val cActive = cellularConnections.get()
                when {
                    wActive < cActive -> true
                    cActive < wActive -> false
                    else -> (tieBreaker.getAndIncrement() and 1) == 0
                }
            }

            DualLaneMode.SMART_BALANCE -> {
                val wifiWeight = computePriorityWeight(wifiCaps, isWifi = true)
                val cellWeight = computePriorityWeight(cellularCaps, isWifi = false)
                val total = (wifiWeight + cellWeight).coerceAtLeast(1)
                Random.nextInt(total) < wifiWeight
            }

            DualLaneMode.FAILOVER -> {
                val wifiValidated = wifiCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: true
                wifiValidated
            }
        }

        return if (pickWifiFirst) listOf(wifiCand, cellCand) else listOf(cellCand, wifiCand)
    }

    fun selectNetwork(mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        return selectLaneCandidates(mode).firstOrNull()?.network
    }

    fun bindSocket(socket: Socket, mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        val candidate = selectLaneCandidates(mode).firstOrNull() ?: return null
        val target = candidate.network ?: return null
        return runCatching {
            target.bindSocket(socket)
            recordConnectionStart(candidate.type)
            target
        }.onFailure {
            Log.w(TAG, "Failed to bind TCP socket to ${candidate.type}", it)
        }.getOrNull()
    }

    fun bindDatagramSocket(socket: DatagramSocket, mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        val candidate = selectLaneCandidates(mode).firstOrNull() ?: return null
        val target = candidate.network ?: return null
        return runCatching {
            target.bindSocket(socket)
            recordConnectionStart(candidate.type)
            target
        }.onFailure {
            Log.w(TAG, "Failed to bind UDP socket to ${candidate.type}", it)
        }.getOrNull()
    }

    fun releaseSocketTrack(network: Network?) {
        if (network == null) return
        when (network) {
            wifiNetwork -> recordConnectionEnd(LaneType.WIFI)
            cellularNetwork -> recordConnectionEnd(LaneType.CELLULAR)
        }
    }

    private fun startTrafficSampling() {
        trafficJob?.cancel()
        trafficJob = scope.launch {
            var prevWifiRx = wifiRxBytes.get()
            var prevWifiTx = wifiTxBytes.get()
            var prevCellRx = cellRxBytes.get()
            var prevCellTx = cellTxBytes.get()
            var prevTime = System.currentTimeMillis()

            while (isActive && isMonitoring) {
                delay(1000)

                val now = System.currentTimeMillis()
                val elapsedSec = ((now - prevTime).coerceAtLeast(200L)) / 1000.0

                val currWifiRx = wifiRxBytes.get()
                val currWifiTx = wifiTxBytes.get()
                val currCellRx = cellRxBytes.get()
                val currCellTx = cellTxBytes.get()

                val dWifiRx = (currWifiRx - prevWifiRx).coerceAtLeast(0L)
                val dWifiTx = (currWifiTx - prevWifiTx).coerceAtLeast(0L)
                val dCellRx = (currCellRx - prevCellRx).coerceAtLeast(0L)
                val dCellTx = (currCellTx - prevCellTx).coerceAtLeast(0L)

                val wifiMbps = round1((dWifiRx * 8.0) / (elapsedSec * 1_000_000.0))
                val cellMbps = round1((dCellRx * 8.0) / (elapsedSec * 1_000_000.0))
                val uploadMbps = round1(((dWifiTx + dCellTx) * 8.0) / (elapsedSec * 1_000_000.0))
                val combinedMbps = round1(wifiMbps + cellMbps)

                val totalUsedWifiMb = round1((currWifiRx + currWifiTx) / (1024.0 * 1024.0))
                val totalUsedMobileMb = round1((currCellRx + currCellTx) / (1024.0 * 1024.0))

                _speedMetrics.value = SpeedMetrics(
                    combinedMbps = combinedMbps,
                    wifiMbps = wifiMbps,
                    cellularMbps = cellMbps,
                    uploadMbps = uploadMbps,
                    latencyMs = estimateLatencyMs()
                )

                publishInterfaceStats(
                    wifiUsedMb = totalUsedWifiMb,
                    mobileUsedMb = totalUsedMobileMb
                )

                prevWifiRx = currWifiRx
                prevWifiTx = currWifiTx
                prevCellRx = currCellRx
                prevCellTx = currCellTx
                prevTime = now
            }
        }
    }

    private fun publishInterfaceStats(
        wifiUsedMb: Double = _dualLaneStats.value.wifi.dataUsedMb,
        mobileUsedMb: Double = _dualLaneStats.value.cellular.dataUsedMb
    ) {
        val wifiStats = NetworkInterfaceStats(
            name = "Wi-Fi",
            isConnected = wifiNetwork != null,
            linkSpeedMbps = ((wifiCaps?.linkDownstreamBandwidthKbps ?: 0) / 1000).coerceAtLeast(0),
            localIp = extractIpv4(wifiLink),
            signalStrengthPercent = extractSignalPercent(wifiCaps),
            dataUsedMb = wifiUsedMb,
            activeConnections = wifiConnections.get()
        )

        val cellularStats = NetworkInterfaceStats(
            name = "Mobile Data",
            isConnected = cellularNetwork != null,
            linkSpeedMbps = ((cellularCaps?.linkDownstreamBandwidthKbps ?: 0) / 1000).coerceAtLeast(0),
            localIp = extractIpv4(cellularLink),
            signalStrengthPercent = extractSignalPercent(cellularCaps),
            dataUsedMb = mobileUsedMb,
            activeConnections = cellularConnections.get()
        )

        _dualLaneStats.update { current ->
            current.copy(
                wifi = wifiStats,
                cellular = cellularStats
            )
        }
    }

    private fun computePriorityWeight(caps: NetworkCapabilities?, isWifi: Boolean): Int {
        // Duolane Priority-style: Wi-Fi defaults to ~3:1 over Mobile Data, scaled lightly by bandwidth
        val base = if (isWifi) 3 else 1
        val bwMbps = ((caps?.linkDownstreamBandwidthKbps ?: 0) / 1000).coerceIn(0, 500)
        return if (bwMbps >= 10) (base * (bwMbps / 10)).coerceIn(base, 30) else base
    }

    private fun extractIpv4(link: LinkProperties?): String {
        val addr = link?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        return addr?.hostAddress ?: "—"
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

    private fun estimateLatencyMs(): Int {
        val wifiReady = wifiNetwork != null
        val cellReady = cellularNetwork != null
        return when {
            wifiReady && cellReady && _dualLaneStats.value.enabled -> 18
            wifiReady -> 24
            cellReady -> 38
            else -> 0
        }
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
