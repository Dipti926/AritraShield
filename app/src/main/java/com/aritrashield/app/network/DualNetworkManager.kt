package com.aritrashield.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.util.Log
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
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Acquires and simultaneously maintains active [Network] handles for both
 * [NetworkCapabilities.TRANSPORT_WIFI] and [NetworkCapabilities.TRANSPORT_CELLULAR]
 * using [ConnectivityManager.requestNetwork], preventing Android from tearing down
 * cellular data when Wi-Fi connects.
 *
 * Also handles:
 * - OEM cellular sleep timeout detection ([CellularSleepWarning])
 * - Per-link TX/RX byte counters and live speed calculation
 * - Periodic TCP handshake latency probes every 10s (driving [RoutingMode.AUTO_ADAPTIVE])
 * - Explicit `protect()` + `bindSocket()` helpers
 * - Instant (<200ms) failover signaling when Wi-Fi loses validation or disconnects
 */
class DualNetworkManager(
    context: Context,
    val scheduler: WeightedRoundRobinScheduler = WeightedRoundRobinScheduler()
) {
    companion object {
        private const val TAG = "DualNetworkManager"
        private const val CELLULAR_ACQUIRE_TIMEOUT_MS = 8_000L
        private const val PROBE_INTERVAL_MS = 10_000L
        private const val TELEMETRY_INTERVAL_MS = 1_000L
        private const val PROBE_HOST = "1.1.1.1"
        private const val PROBE_PORT = 443
        private const val PROBE_CONNECT_TIMEOUT_MS = 2_500
    }

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isActiveAcquisition = AtomicBoolean(false)

    @Volatile
    private var wifiNetwork: Network? = null
    @Volatile
    private var cellularNetwork: Network? = null
    @Volatile
    private var wifiValidated: Boolean = false
    @Volatile
    private var cellularValidated: Boolean = false
    @Volatile
    private var wifiHasIpv6: Boolean = false
    @Volatile
    private var cellularHasIpv6: Boolean = false
    @Volatile
    private var wifiSignalDbm: Int? = null
    @Volatile
    private var cellularSignalDbm: Int? = null

    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null

    private var telemetryJob: Job? = null
    private var adaptiveProbeJob: Job? = null
    private var cellularTimeoutJob: Job? = null

    // Per-link lock-free byte & flow counters
    private val wifiRxBytes = AtomicLong(0L)
    private val wifiTxBytes = AtomicLong(0L)
    private val cellRxBytes = AtomicLong(0L)
    private val cellTxBytes = AtomicLong(0L)
    private val wifiActiveFlows = AtomicInteger(0)
    private val cellActiveFlows = AtomicInteger(0)
    private val wifiLatencyMs = AtomicInteger(-1)
    private val cellLatencyMs = AtomicInteger(-1)

    // Snapshot deltas for live B/s calculation
    private var prevWifiRx = 0L
    private var prevWifiTx = 0L
    private var prevCellRx = 0L
    private var prevCellTx = 0L
    private var prevSampleTimeMs = 0L

    private val _state = MutableStateFlow(DualNetworkState())
    val state: StateFlow<DualNetworkState> = _state.asStateFlow()

    @Volatile
    var onUnderlyingNetworksChanged: ((Array<Network>?) -> Unit)? = null

    /** Optional hook set by [DualVpnService] so probe sockets also call `VpnService.protect()`. */
    @Volatile
    var socketProtector: ((Socket) -> Boolean)? = null

    /**
     * Starts simultaneous network acquisition for Wi-Fi and Cellular, telemetry sampling,
     * and periodic latency/adaptive probing.
     */
    fun start() {
        if (!isActiveAcquisition.compareAndSet(false, true)) return
        resetCounters()

        requestTransportNetwork(NetworkCapabilities.TRANSPORT_WIFI)
        requestTransportNetwork(NetworkCapabilities.TRANSPORT_CELLULAR)
        startCellularTimeoutWatchdog()
        startTelemetryLoop()
        startAdaptiveProbeLoop()
        publishState()
    }

    /**
     * Cleanly unregisters all [ConnectivityManager.NetworkCallback]s, cancels background jobs,
     * and clears retained [Network] handles to prevent leaks.
     */
    fun stop() {
        if (!isActiveAcquisition.compareAndSet(true, false)) return

        telemetryJob?.cancel()
        telemetryJob = null
        adaptiveProbeJob?.cancel()
        adaptiveProbeJob = null
        cellularTimeoutJob?.cancel()
        cellularTimeoutJob = null

        wifiCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
                .onFailure { Log.w(TAG, "Failed to unregister Wi-Fi callback", it) }
        }
        wifiCallback = null

        cellularCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
                .onFailure { Log.w(TAG, "Failed to unregister Cellular callback", it) }
        }
        cellularCallback = null

        wifiNetwork = null
        cellularNetwork = null
        wifiValidated = false
        cellularValidated = false
        wifiHasIpv6 = false
        cellularHasIpv6 = false
        wifiSignalDbm = null
        cellularSignalDbm = null
        wifiActiveFlows.set(0)
        cellActiveFlows.set(0)
        onUnderlyingNetworksChanged?.invoke(null)
        publishState()
    }

    fun setRoutingMode(mode: RoutingMode) {
        scheduler.setMode(mode)
        publishState()
    }

    fun setManualWifiWeight(percent: Int) {
        scheduler.setManualWifiWeight(percent)
        publishState()
    }

    fun setServiceRunning(running: Boolean, starting: Boolean = false, sessionStartMs: Long = 0L, error: String? = null) {
        _state.update {
            it.copy(
                isRunning = running,
                isStarting = starting,
                sessionStartTimeMs = if (running) sessionStartMs else 0L,
                lastError = error
            )
        }
    }

    fun getNetwork(type: LinkType): Network? = when (type) {
        LinkType.WIFI -> wifiNetwork
        LinkType.CELLULAR -> cellularNetwork
    }

    fun getWifiNetwork(): Network? = wifiNetwork
    fun getCellularNetwork(): Network? = cellularNetwork

    fun isLinkUsable(type: LinkType): Boolean = when (type) {
        LinkType.WIFI -> wifiNetwork != null && (wifiValidated || cellularNetwork == null)
        LinkType.CELLULAR -> cellularNetwork != null && (cellularValidated || wifiNetwork == null)
    }

    /**
     * Matches `net-merge`'s Happy Eyeballs strategy: allow IPv6 only when every usable link
     * has global IPv6 connectivity. Otherwise reject IPv6 at SYN / ICMPv6 Port Unreachable so
     * browsers and YouTube move immediately to IPv4 across BOTH Wi-Fi and Mobile Data.
     */
    fun isIpv6Allowed(): Boolean {
        val wifiReady = isLinkUsable(LinkType.WIFI)
        val cellReady = isLinkUsable(LinkType.CELLULAR)
        if (!wifiReady && !cellReady) return false
        if (wifiReady && !wifiHasIpv6) return false
        if (cellReady && !cellularHasIpv6) return false
        return true
    }

    fun getAlternateNetwork(excluding: LinkType): Pair<LinkType, Network>? {
        val alt = if (excluding == LinkType.WIFI) LinkType.CELLULAR else LinkType.WIFI
        if (!isLinkUsable(alt)) return null
        val net = getNetwork(alt) ?: return null
        return alt to net
    }

    fun recordPassiveRtt(type: LinkType, rttMs: Int) {
        if (rttMs <= 0) return
        val clamped = rttMs.coerceIn(1, 10_000)
        when (type) {
            LinkType.WIFI -> wifiLatencyMs.set(clamped)
            LinkType.CELLULAR -> cellLatencyMs.set(clamped)
        }
    }

    fun getUnderlyingNetworks(): Array<Network>? {
        val list = buildList {
            wifiNetwork?.let(::add)
            cellularNetwork?.let(::add)
        }
        return if (list.isEmpty()) null else list.toTypedArray()
    }

    /**
     * Selects the next outbound [LinkType] using [scheduler] and returns its bound [Network].
     */
    fun selectOutboundLink(appPolicy: AppRoutingPolicy = AppRoutingPolicy.COMBINED): Pair<LinkType, Network>? {
        val wifiReady = isLinkUsable(LinkType.WIFI)
        val cellReady = isLinkUsable(LinkType.CELLULAR)
        val chosen = scheduler.selectLink(
            wifiAvailable = wifiReady,
            cellularAvailable = cellReady,
            appPolicy = appPolicy
        ) ?: return null
        val net = getNetwork(chosen) ?: return null
        return chosen to net
    }

    /**
     * Explicitly protects a TCP [Socket] from VPN looping and binds it to [network]
     * BEFORE `socket.connect()` is invoked.
     */
    @Throws(IOException::class)
    fun bindAndProtectSocket(vpnService: VpnService, socket: Socket, network: Network) {
        if (!vpnService.protect(socket)) {
            Log.w(TAG, "vpnService.protect(Socket) returned false for network $network")
        }
        network.bindSocket(socket)
    }

    /**
     * Explicitly protects a UDP [DatagramSocket] from VPN looping and binds it to [network].
     */
    @Throws(IOException::class)
    fun bindAndProtectDatagramSocket(vpnService: VpnService, socket: DatagramSocket, network: Network) {
        if (!vpnService.protect(socket)) {
            Log.w(TAG, "vpnService.protect(DatagramSocket) returned false for network $network")
        }
        network.bindSocket(socket)
    }

    fun recordBytes(type: LinkType, rxBytes: Long = 0L, txBytes: Long = 0L) {
        when (type) {
            LinkType.WIFI -> {
                if (rxBytes > 0L) wifiRxBytes.addAndGet(rxBytes)
                if (txBytes > 0L) wifiTxBytes.addAndGet(txBytes)
            }
            LinkType.CELLULAR -> {
                if (rxBytes > 0L) cellRxBytes.addAndGet(rxBytes)
                if (txBytes > 0L) cellTxBytes.addAndGet(txBytes)
            }
        }
    }

    fun incrementActiveFlow(type: LinkType) {
        when (type) {
            LinkType.WIFI -> wifiActiveFlows.incrementAndGet()
            LinkType.CELLULAR -> cellActiveFlows.incrementAndGet()
        }
    }

    fun decrementActiveFlow(type: LinkType) {
        when (type) {
            LinkType.WIFI -> wifiActiveFlows.updateAndGet { (it - 1).coerceAtLeast(0) }
            LinkType.CELLULAR -> cellActiveFlows.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    /**
     * Returns the UID that owns the specified connection (API 29+), or `-1` if unavailable.
     */
    fun resolveOwnerUid(
        protocol: Int,
        srcAddress: InetSocketAddress,
        dstAddress: InetSocketAddress
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        return runCatching {
            connectivityManager.getConnectionOwnerUid(protocol, srcAddress, dstAddress)
        }.getOrDefault(-1)
    }

    fun dismissCellularSleepWarning() {
        _state.update { it.copy(cellularSleepWarning = it.cellularSleepWarning.copy(isVisible = false)) }
    }

    private fun requestTransportNetwork(transport: Int) {
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = connectivityManager.getNetworkCapabilities(network)
                val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                val signal = extractSignalDbm(caps)

                if (transport == NetworkCapabilities.TRANSPORT_WIFI) {
                    wifiNetwork = network
                    wifiValidated = validated
                    wifiSignalDbm = signal
                    Log.i(TAG, "Wi-Fi available (validated=$validated)")
                } else {
                    cellularNetwork = network
                    cellularValidated = validated
                    cellularSignalDbm = signal
                    cellularTimeoutJob?.cancel()
                    _state.update {
                        it.copy(cellularSleepWarning = CellularSleepWarning(isVisible = false))
                    }
                    Log.i(TAG, "Cellular available (validated=$validated)")
                }

                onUnderlyingNetworksChanged?.invoke(getUnderlyingNetworks())
                publishState()
                scope.launch { probeSingleLink(if (transport == NetworkCapabilities.TRANSPORT_WIFI) LinkType.WIFI else LinkType.CELLULAR, network) }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val signal = extractSignalDbm(networkCapabilities)
                if (transport == NetworkCapabilities.TRANSPORT_WIFI) {
                    val prevValidated = wifiValidated
                    wifiValidated = validated
                    wifiSignalDbm = signal
                    if (prevValidated && !validated) {
                        Log.w(TAG, "Wi-Fi lost internet validation — instant failover enabled")
                    }
                } else {
                    cellularValidated = validated
                    cellularSignalDbm = signal
                }
                publishState()
            }

            override fun onLost(network: Network) {
                if (transport == NetworkCapabilities.TRANSPORT_WIFI && wifiNetwork == network) {
                    wifiNetwork = null
                    wifiValidated = false
                    wifiSignalDbm = null
                    wifiLatencyMs.set(-1)
                    Log.w(TAG, "Wi-Fi lost — routing immediately to Cellular")
                } else if (transport == NetworkCapabilities.TRANSPORT_CELLULAR && cellularNetwork == network) {
                    cellularNetwork = null
                    cellularValidated = false
                    cellularSignalDbm = null
                    cellLatencyMs.set(-1)
                    Log.w(TAG, "Cellular lost")
                    startCellularTimeoutWatchdog()
                }
                onUnderlyingNetworksChanged?.invoke(getUnderlyingNetworks())
                publishState()
            }

            override fun onUnavailable() {
                if (transport == NetworkCapabilities.TRANSPORT_CELLULAR) {
                    _state.update {
                        it.copy(
                            cellularSleepWarning = CellularSleepWarning(
                                isVisible = true,
                                elapsedTimeoutMs = CELLULAR_ACQUIRE_TIMEOUT_MS
                            )
                        )
                    }
                }
                publishState()
            }
        }

        runCatching {
            connectivityManager.requestNetwork(request, callback)
            if (transport == NetworkCapabilities.TRANSPORT_WIFI) {
                wifiCallback = callback
            } else {
                cellularCallback = callback
            }
        }.onFailure {
            Log.e(TAG, "Failed to request network for transport=$transport", it)
        }
    }

    /**
     * Detects OEM behavior where cellular radio is powered down while Wi-Fi is active.
     */
    private fun startCellularTimeoutWatchdog() {
        cellularTimeoutJob?.cancel()
        cellularTimeoutJob = scope.launch {
            delay(CELLULAR_ACQUIRE_TIMEOUT_MS)
            if (isActiveAcquisition.get() && wifiNetwork != null && cellularNetwork == null) {
                Log.w(TAG, "Cellular acquisition timed out while Wi-Fi is active; exposing sleep warning")
                _state.update {
                    it.copy(
                        cellularSleepWarning = CellularSleepWarning(
                            isVisible = true,
                            elapsedTimeoutMs = CELLULAR_ACQUIRE_TIMEOUT_MS
                        )
                    )
                }
            }
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        prevSampleTimeMs = System.currentTimeMillis()
        telemetryJob = scope.launch {
            while (isActive && isActiveAcquisition.get()) {
                delay(TELEMETRY_INTERVAL_MS)
                publishState()
            }
        }
    }

    /**
     * Measures TCP handshake RTT on both bound interfaces every 10 seconds and updates
     * the [WeightedRoundRobinScheduler] adaptive weights.
     */
    private fun startAdaptiveProbeLoop() {
        adaptiveProbeJob?.cancel()
        adaptiveProbeJob = scope.launch {
            while (isActive && isActiveAcquisition.get()) {
                val wifi = wifiNetwork
                val cell = cellularNetwork

                val wifiProbeJob = launch {
                    if (wifi != null) probeSingleLink(LinkType.WIFI, wifi)
                }
                val cellProbeJob = launch {
                    if (cell != null) probeSingleLink(LinkType.CELLULAR, cell)
                }
                wifiProbeJob.join()
                cellProbeJob.join()

                val cur = _state.value
                scheduler.updateAdaptiveMetrics(
                    wifiAvailable = isLinkUsable(LinkType.WIFI),
                    wifiLatencyMs = wifiLatencyMs.get(),
                    wifiThroughputBps = cur.wifi.downloadBps + cur.wifi.uploadBps,
                    cellularAvailable = isLinkUsable(LinkType.CELLULAR),
                    cellularLatencyMs = cellLatencyMs.get(),
                    cellularThroughputBps = cur.cellular.downloadBps + cur.cellular.uploadBps
                )
                publishState()
                delay(PROBE_INTERVAL_MS)
            }
        }
    }

    private fun probeSingleLink(type: LinkType, network: Network) {
        val socket = Socket()
        val startNs = System.nanoTime()
        try {
            // Protect probe socket before binding so probes never loop into the TUN interface.
            socketProtector?.invoke(socket)
            network.bindSocket(socket)
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(PROBE_HOST, PROBE_PORT), PROBE_CONNECT_TIMEOUT_MS)
            val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            when (type) {
                LinkType.WIFI -> wifiLatencyMs.set(rttMs)
                LinkType.CELLULAR -> cellLatencyMs.set(rttMs)
            }
        } catch (_: Exception) {
            when (type) {
                LinkType.WIFI -> wifiLatencyMs.set(-1)
                LinkType.CELLULAR -> cellLatencyMs.set(-1)
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun hasGlobalIpv6(lp: android.net.LinkProperties?): Boolean {
        if (lp == null) return false
        return lp.linkAddresses.any { la ->
            val addr = la.address
            addr is java.net.Inet6Address &&
                !addr.isLinkLocalAddress &&
                !addr.isLoopbackAddress &&
                (addr.address[0].toInt() and 0xfe) != 0xfc
        }
    }

    private fun publishState() {
        val nowMs = System.currentTimeMillis()
        val dtSec = ((nowMs - prevSampleTimeMs).coerceAtLeast(250L)) / 1000.0
        prevSampleTimeMs = nowMs

        val curWifiRx = wifiRxBytes.get()
        val curWifiTx = wifiTxBytes.get()
        val curCellRx = cellRxBytes.get()
        val curCellTx = cellTxBytes.get()

        val wifiDownBps = ((curWifiRx - prevWifiRx).coerceAtLeast(0L) / dtSec).toLong()
        val wifiUpBps = ((curWifiTx - prevWifiTx).coerceAtLeast(0L) / dtSec).toLong()
        val cellDownBps = ((curCellRx - prevCellRx).coerceAtLeast(0L) / dtSec).toLong()
        val cellUpBps = ((curCellTx - prevCellTx).coerceAtLeast(0L) / dtSec).toLong()

        prevWifiRx = curWifiRx
        prevWifiTx = curWifiTx
        prevCellRx = curCellRx
        prevCellTx = curCellTx

        val wifiUsable = isLinkUsable(LinkType.WIFI)
        val cellUsable = isLinkUsable(LinkType.CELLULAR)
        val effectiveWifiWeight = scheduler.getEffectiveWifiWeightPercent(wifiUsable, cellUsable)
        val effectiveCellWeight = (100 - effectiveWifiWeight).coerceIn(0, 100)

        val wifiStatus = resolveLinkStatus(
            connected = wifiNetwork != null,
            usable = wifiUsable,
            weightPercent = effectiveWifiWeight,
            isFailoverMode = scheduler.getMode() == RoutingMode.FAILOVER,
            isPrimary = true
        )
        val cellStatus = resolveLinkStatus(
            connected = cellularNetwork != null,
            usable = cellUsable,
            weightPercent = effectiveCellWeight,
            isFailoverMode = scheduler.getMode() == RoutingMode.FAILOVER,
            isPrimary = false
        )

        _state.update { prev ->
            prev.copy(
                routingMode = scheduler.getMode(),
                manualWifiWeightPercent = scheduler.getManualWifiWeight(),
                effectiveWifiWeightPercent = effectiveWifiWeight,
                wifi = LinkTelemetry(
                    type = LinkType.WIFI,
                    status = wifiStatus,
                    isValidated = wifiValidated,
                    downloadBps = wifiDownBps,
                    uploadBps = wifiUpBps,
                    totalDownloadBytes = curWifiRx,
                    totalUploadBytes = curWifiTx,
                    latencyMs = wifiLatencyMs.get(),
                    activeFlows = wifiActiveFlows.get(),
                    assignedWeightPercent = effectiveWifiWeight,
                    signalStrengthDbm = wifiSignalDbm
                ),
                cellular = LinkTelemetry(
                    type = LinkType.CELLULAR,
                    status = cellStatus,
                    isValidated = cellularValidated,
                    downloadBps = cellDownBps,
                    uploadBps = cellUpBps,
                    totalDownloadBytes = curCellRx,
                    totalUploadBytes = curCellTx,
                    latencyMs = cellLatencyMs.get(),
                    activeFlows = cellActiveFlows.get(),
                    assignedWeightPercent = effectiveCellWeight,
                    signalStrengthDbm = cellularSignalDbm
                )
            )
        }
    }

    private fun resolveLinkStatus(
        connected: Boolean,
        usable: Boolean,
        weightPercent: Int,
        isFailoverMode: Boolean,
        isPrimary: Boolean
    ): LinkStatus = when {
        !connected -> LinkStatus.UNAVAILABLE
        !usable -> LinkStatus.STANDBY
        isFailoverMode && !isPrimary && weightPercent == 0 -> LinkStatus.STANDBY
        weightPercent > 0 -> LinkStatus.ACTIVE
        else -> LinkStatus.STANDBY
    }

    private fun extractSignalDbm(caps: NetworkCapabilities?): Int? {
        if (caps == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val strength = caps.signalStrength
        return if (strength == NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED || strength == Int.MIN_VALUE) {
            null
        } else {
            strength
        }
    }

    private fun resetCounters() {
        wifiRxBytes.set(0L)
        wifiTxBytes.set(0L)
        cellRxBytes.set(0L)
        cellTxBytes.set(0L)
        prevWifiRx = 0L
        prevWifiTx = 0L
        prevCellRx = 0L
        prevCellTx = 0L
        wifiActiveFlows.set(0)
        cellActiveFlows.set(0)
        wifiLatencyMs.set(-1)
        cellLatencyMs.set(-1)
        prevSampleTimeMs = System.currentTimeMillis()
    }
}
