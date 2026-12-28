package com.aritrashield.app.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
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

/**
 * Event-driven Dual-Lane network coordinator inspired by duolane-app.
 *
 * Simultaneously requests and monitors both [NetworkCapabilities.TRANSPORT_WIFI] and
 * [NetworkCapabilities.TRANSPORT_CELLULAR] via [ConnectivityManager.NetworkCallback],
 * and binds outbound sockets cleanly with [Network.bindSocket] based on the active [DualLaneMode].
 */
class DualLaneNetworkManager(context: Context) {

    companion object {
        private const val TAG = "DualLaneNetworkManager"
    }

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var trafficJob: Job? = null
    private var isMonitoring = false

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

    private val roundRobinCounter = AtomicInteger(0)
    private val wifiConnections = AtomicInteger(0)
    private val cellularConnections = AtomicInteger(0)

    private val wifiBytesBase = AtomicLong(0L)
    private val mobileBytesBase = AtomicLong(0L)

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
                publishInterfaceStats()
            }
        }
    }

    fun startMonitoring() {
        if (isMonitoring) return
        isMonitoring = true

        wifiBytesBase.set(TrafficStats.getTotalRxBytes().coerceAtLeast(0L))
        mobileBytesBase.set(TrafficStats.getMobileRxBytes().coerceAtLeast(0L))

        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val cellularRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        runCatching {
            connectivityManager.requestNetwork(wifiRequest, wifiCallback)
        }.onFailure { Log.w(TAG, "Unable to request Wi-Fi network", it) }

        runCatching {
            connectivityManager.requestNetwork(cellularRequest, cellularCallback)
        }.onFailure { Log.w(TAG, "Unable to request Cellular network", it) }

        startTrafficSampling()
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

    fun getPrimaryActiveNetwork(): Network? {
        return selectNetwork(_dualLaneStats.value.mode) ?: connectivityManager.activeNetwork
    }

    /**
     * Selects the target [Network] for an outbound stream based on the configured [DualLaneMode]:
     * - [DualLaneMode.SMART_BALANCE]: Weighted by downstream bandwidth & signal strength.
     * - [DualLaneMode.SPEED_BOOST]: Round-robin across both Wi-Fi & Cellular simultaneously.
     * - [DualLaneMode.FAILOVER]: Prefers Wi-Fi and seamlessly falls back to Cellular on drop.
     */
    fun selectNetwork(mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        val wifi = wifiNetwork
        val cell = cellularNetwork
        val dualEnabled = _dualLaneStats.value.enabled

        if (!dualEnabled) {
            return wifi ?: cell ?: connectivityManager.activeNetwork
        }

        if (wifi != null && cell == null) return wifi
        if (cell != null && wifi == null) return cell
        if (wifi == null && cell == null) return connectivityManager.activeNetwork

        return when (mode) {
            DualLaneMode.SPEED_BOOST -> {
                val idx = roundRobinCounter.getAndIncrement()
                if (idx % 2 == 0) wifi else cell
            }

            DualLaneMode.SMART_BALANCE -> {
                val wifiScore = computeLinkWeight(wifiCaps)
                val cellScore = computeLinkWeight(cellularCaps)
                val total = (wifiScore + cellScore).coerceAtLeast(1)
                val pick = Random.nextInt(total)
                if (pick < wifiScore) wifi else cell
            }

            DualLaneMode.FAILOVER -> {
                val wifiHealthy = wifiCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: true
                if (wifiHealthy) wifi else cell
            }
        }
    }

    /**
     * Binds a TCP [Socket] to the selected Wi-Fi or Cellular [Network].
     */
    fun bindSocket(socket: Socket, mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        val target = selectNetwork(mode) ?: return null
        return runCatching {
            target.bindSocket(socket)
            if (target == wifiNetwork) {
                wifiConnections.incrementAndGet()
            } else if (target == cellularNetwork) {
                cellularConnections.incrementAndGet()
            }
            publishInterfaceStats()
            target
        }.onFailure {
            Log.w(TAG, "Failed to bind TCP socket to $target", it)
        }.getOrNull()
    }

    /**
     * Binds a UDP [DatagramSocket] to the selected Wi-Fi or Cellular [Network].
     */
    fun bindDatagramSocket(socket: DatagramSocket, mode: DualLaneMode = _dualLaneStats.value.mode): Network? {
        val target = selectNetwork(mode) ?: return null
        return runCatching {
            target.bindSocket(socket)
            if (target == wifiNetwork) {
                wifiConnections.incrementAndGet()
            } else if (target == cellularNetwork) {
                cellularConnections.incrementAndGet()
            }
            target
        }.onFailure {
            Log.w(TAG, "Failed to bind UDP socket to $target", it)
        }.getOrNull()
    }

    fun releaseSocketTrack(network: Network?) {
        if (network == wifiNetwork) {
            wifiConnections.updateAndGet { (it - 1).coerceAtLeast(0) }
        } else if (network == cellularNetwork) {
            cellularConnections.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    private fun startTrafficSampling() {
        trafficJob?.cancel()
        trafficJob = scope.launch {
            var prevTotalRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            var prevTotalTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            var prevMobileRx = TrafficStats.getMobileRxBytes().coerceAtLeast(0L)
            var prevTime = System.currentTimeMillis()

            while (isActive && isMonitoring) {
                delay(1000)

                val now = System.currentTimeMillis()
                val elapsedSec = ((now - prevTime).coerceAtLeast(200L)) / 1000.0

                val currTotalRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
                val currTotalTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
                val currMobileRx = TrafficStats.getMobileRxBytes().coerceAtLeast(0L)

                val deltaTotalRx = (currTotalRx - prevTotalRx).coerceAtLeast(0L)
                val deltaTotalTx = (currTotalTx - prevTotalTx).coerceAtLeast(0L)
                val deltaMobileRx = (currMobileRx - prevMobileRx).coerceAtLeast(0L)
                val deltaWifiRx = (deltaTotalRx - deltaMobileRx).coerceAtLeast(0L)

                val wifiMbps = round1((deltaWifiRx * 8.0) / (elapsedSec * 1_000_000.0))
                val cellMbps = round1((deltaMobileRx * 8.0) / (elapsedSec * 1_000_000.0))
                val uploadMbps = round1((deltaTotalTx * 8.0) / (elapsedSec * 1_000_000.0))
                val combinedMbps = round1(wifiMbps + cellMbps)

                val totalUsedWifiMb = round1(((currTotalRx - currMobileRx) - (wifiBytesBase.get() - mobileBytesBase.get())).coerceAtLeast(0L) / (1024.0 * 1024.0))
                val totalUsedMobileMb = round1((currMobileRx - mobileBytesBase.get()).coerceAtLeast(0L) / (1024.0 * 1024.0))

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

                prevTotalRx = currTotalRx
                prevTotalTx = currTotalTx
                prevMobileRx = currMobileRx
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

    private fun computeLinkWeight(caps: NetworkCapabilities?): Int {
        if (caps == null) return 1
        val bwMbps = (caps.linkDownstreamBandwidthKbps / 1000).coerceIn(1, 1000)
        val signal = extractSignalPercent(caps).coerceIn(10, 100)
        return ((bwMbps * signal) / 50).coerceAtLeast(1)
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
                // Normalize typical Wi-Fi (-95..-40 dBm) / Cellular (-120..-60 dBm)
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
