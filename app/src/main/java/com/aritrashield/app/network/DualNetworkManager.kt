package com.aritrashield.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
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
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Battery-optimized coordinator that acquires and maintains active [Network] handles for
 * [NetworkCapabilities.TRANSPORT_WIFI] and [NetworkCapabilities.TRANSPORT_CELLULAR]
 * using [ConnectivityManager.requestNetwork].
 *
 * Battery optimizations:
 * - **Eco Idle radio release:** When the screen turns off (after a grace period with no high
 *   throughput) and `keepCellularStandbyScreenOff` is `false` (default), unregisters the
 *   secondary Cellular [ConnectivityManager.NetworkCallback] so the 5G/LTE modem can sleep.
 *   Re-requests Cellular immediately when the screen turns back on or if Wi-Fi drops.
 * - **Zero active background pings:** RTT and throughput are measured **passively** from real
 *   user TCP/UDP traffic (`recordPassiveRtt` / `recordBytes`). No periodic background probes.
 * - **Lifecycle-aware telemetry:** The UI telemetry ticker runs at 2 s only while the screen
 *   is on AND a UI observer is active; it is completely canceled while idle/screen-off.
 */
class DualNetworkManager(
    context: Context,
    val scheduler: WeightedRoundRobinScheduler = WeightedRoundRobinScheduler()
) {
    companion object {
        private const val TAG = "DualNetworkManager"
        private const val CELLULAR_ACQUIRE_TIMEOUT_MS = 8_000L
        private const val TELEMETRY_INTERVAL_MS = 2_000L
        private const val ADAPTIVE_REWEIGHT_INTERVAL_MS = 10_000L

        // Demand-driven Eco Boost spillover thresholds
        private const val WIFI_HEALTHY_RTT_MS = 120
        private const val WIFI_LAG_SPILLOVER_RTT_MS = 150
        private const val SPILLOVER_STREAM_THRESHOLD = 4
        private const val WIFI_SATURATION_BPS = 512L * 1024L // 512 KB/s
        private const val SPILLOVER_COOLDOWN_MS = 20_000L // 20s cool-down before returning 100% to Wi-Fi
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

    @Volatile
    private var isScreenInteractive: Boolean = true
    @Volatile
    private var isUiVisible: Boolean = true
    @Volatile
    private var ecoIdleActive: Boolean = false
    @Volatile
    private var keepCellularStandbyScreenOff: Boolean = false
    @Volatile
    private var boostProfile: BoostProfile = BoostProfile.ECO_BOOST

    // Lock-free spillover tracking (avoids synchronized/Mutex on packet hot path)
    private val spilloverUntilMs = AtomicLong(0L)
    private val lastWifiThroughputBps = AtomicLong(0L)
    private val lastCellThroughputBps = AtomicLong(0L)
    private val spilloverActiveFlag = AtomicBoolean(false)

    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null

    private var telemetryJob: Job? = null
    private var cellularTimeoutJob: Job? = null
    private var lastAdaptiveUpdateMs: Long = 0L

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

    /** Optional hook set by [DualVpnService] so any helper sockets also call `VpnService.protect()`. */
    @Volatile
    var socketProtector: ((Socket) -> Boolean)? = null

    /**
     * Starts network acquisition for Wi-Fi (and Cellular when not in Eco Idle).
     */
    fun start(screenInteractive: Boolean = true) {
        if (!isActiveAcquisition.compareAndSet(false, true)) return
        isScreenInteractive = screenInteractive
        ecoIdleActive = false
        resetCounters()

        requestTransportNetwork(NetworkCapabilities.TRANSPORT_WIFI)
        val systemWifiHealthy = runCatching {
            val active = connectivityManager.activeNetwork
            val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
            caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)

        val needCellularNow = boostProfile == BoostProfile.MAX_SPEED ||
            keepCellularStandbyScreenOff ||
            !systemWifiHealthy

        if (needCellularNow) {
            requestTransportNetwork(NetworkCapabilities.TRANSPORT_CELLULAR)
            startCellularTimeoutWatchdog()
        } else {
            ecoIdleActive = true
            Log.i(TAG, "Strict lazy mode: Cellular NOT requested at startup (Wi-Fi healthy)")
        }
        updateTelemetryLoopState()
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
        cellularTimeoutJob?.cancel()
        cellularTimeoutJob = null

        unregisterWifiCallback()
        unregisterCellularCallback()

        wifiNetwork = null
        cellularNetwork = null
        wifiValidated = false
        cellularValidated = false
        wifiHasIpv6 = false
        cellularHasIpv6 = false
        wifiSignalDbm = null
        cellularSignalDbm = null
        ecoIdleActive = false
        wifiActiveFlows.set(0)
        cellActiveFlows.set(0)
        onUnderlyingNetworksChanged?.invoke(null)
        publishState()
    }

    /**
     * Releases the secondary Cellular network callback when the screen is off and Wi-Fi is healthy,
     * allowing the 5G/LTE radio to enter sleep / Doze mode.
     */
    fun enterEcoIdle() {
        if (!isActiveAcquisition.get()) return
        if (keepCellularStandbyScreenOff) return
        if (ecoIdleActive) return

        // Only release Cellular if Wi-Fi is connected and validated as the single primary link.
        if (wifiNetwork != null && wifiValidated) {
            ecoIdleActive = true
            cellularTimeoutJob?.cancel()
            cellularTimeoutJob = null
            unregisterCellularCallback()
            cellularNetwork = null
            cellularValidated = false
            cellularHasIpv6 = false
            cellularSignalDbm = null
            cellLatencyMs.set(-1)
            Log.i(TAG, "Entered Eco Idle — released secondary Cellular radio callback")
            onUnderlyingNetworksChanged?.invoke(getUnderlyingNetworks())
        }
        updateTelemetryLoopState()
        publishState()
    }

    /**
     * Re-requests the secondary Cellular network when the screen wakes up or primary Wi-Fi drops.
     */
    fun exitEcoIdle() {
        if (!isActiveAcquisition.get()) return
        val wasEco = ecoIdleActive
        ecoIdleActive = false
        if (cellularCallback == null) {
            requestTransportNetwork(NetworkCapabilities.TRANSPORT_CELLULAR)
            startCellularTimeoutWatchdog()
            Log.i(TAG, "Exited Eco Idle — re-requested Cellular radio")
        } else if (wasEco) {
            Log.i(TAG, "Exited Eco Idle")
        }
        updateTelemetryLoopState()
        publishState()
    }

    fun setScreenInteractive(interactive: Boolean) {
        isScreenInteractive = interactive
        updateTelemetryLoopState()
    }

    fun setUiVisible(visible: Boolean) {
        isUiVisible = visible
        updateTelemetryLoopState()
        if (visible && isActiveAcquisition.get()) {
            publishState()
        }
    }

    fun setKeepCellularStandbyScreenOff(enabled: Boolean) {
        keepCellularStandbyScreenOff = enabled
        if (enabled && ecoIdleActive && isActiveAcquisition.get()) {
            exitEcoIdle()
        }
        publishState()
    }

    fun isEcoIdle(): Boolean = ecoIdleActive

    fun isHighThroughputActive(): Boolean {
        val cur = _state.value
        val combinedBps = cur.combinedDownloadBps + cur.combinedUploadBps
        // Treat >128 KB/s sustained transfer as active foreground download.
        return combinedBps > 128L * 1024L
    }

    fun hasAnyActiveFlows(): Boolean = (wifiActiveFlows.get() + cellActiveFlows.get()) > 0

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
     * browsers and YouTube move immediately to IPv4 across both Wi-Fi and Mobile Data.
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

    /**
     * Records passive TCP handshake RTT measured directly from real user traffic.
     */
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
     * Auto-Pause merging: returns `true` whenever fewer than two networks have verified
     * connectivity, allowing scheduling and adaptive weight calculations to sleep.
     */
    fun isMergingAutoPaused(): Boolean =
        !(isLinkUsable(LinkType.WIFI) && isLinkUsable(LinkType.CELLULAR))

    fun setBoostProfile(profile: BoostProfile) {
        boostProfile = profile
        if (profile == BoostProfile.ECO_BOOST) {
            spilloverUntilMs.set(0L)
            spilloverActiveFlag.set(false)
        } else {
            spilloverActiveFlag.set(true)
        }
        publishState()
    }

    fun getBoostProfile(): BoostProfile = boostProfile

    /**
     * Marks a Wi-Fi timeout or connection error so [BoostProfile.ECO_BOOST] immediately spills
     * new connections over to Cellular and holds spillover for the 18 s cool-down window.
     */
    fun recordWifiFailure() {
        val now = System.currentTimeMillis()
        spilloverUntilMs.set(now + SPILLOVER_COOLDOWN_MS)
        spilloverActiveFlag.set(true)
    }

    fun isSpilloverActive(): Boolean = shouldSpilloverToCellular(System.currentTimeMillis())

    private fun shouldSpilloverToCellular(nowMs: Long): Boolean {
        if (boostProfile == BoostProfile.MAX_SPEED) {
            spilloverActiveFlag.set(true)
            return true
        }
        val wifiRtt = wifiLatencyMs.get()
        val totalFlows = wifiActiveFlows.get() + cellActiveFlows.get()
        val wifiBps = lastWifiThroughputBps.get()

        val highLatency = wifiRtt > WIFI_LAG_SPILLOVER_RTT_MS
        val saturated = totalFlows >= SPILLOVER_STREAM_THRESHOLD && wifiBps >= WIFI_SATURATION_BPS

        if (highLatency || saturated) {
            spilloverUntilMs.set(nowMs + SPILLOVER_COOLDOWN_MS)
            spilloverActiveFlag.set(true)
            return true
        }

        val until = spilloverUntilMs.get()
        val active = nowMs < until && (wifiRtt !in 1 until WIFI_HEALTHY_RTT_MS || totalFlows >= 2)
        spilloverActiveFlag.set(active)
        return active
    }

    /**
     * Selects the next outbound [LinkType] using demand-driven **Eco Boost spillover** (default)
     * or always-on **Max Speed** dual-link splitting. Lock-free on the hot path.
     */
    fun selectOutboundLink(
        appPolicy: AppRoutingPolicy = AppRoutingPolicy.COMBINED,
        isLightweight: Boolean = false
    ): Pair<LinkType, Network>? {
        val wifiReady = isLinkUsable(LinkType.WIFI)
        val cellReady = isLinkUsable(LinkType.CELLULAR)

        // Auto-Pause: with fewer than 2 usable networks, skip weighted scheduling entirely.
        if (appPolicy == AppRoutingPolicy.COMBINED && (!wifiReady || !cellReady)) {
            return when {
                wifiReady -> getNetwork(LinkType.WIFI)?.let { LinkType.WIFI to it }
                cellReady -> getNetwork(LinkType.CELLULAR)?.let { LinkType.CELLULAR to it }
                else -> null
            }
        }

        // Eco Boost (Default): route 100% of flows through Wi-Fi while healthy & below saturation
        // so the 5G/LTE modem remains asleep in RRC_IDLE.
        if (appPolicy == AppRoutingPolicy.COMBINED &&
            wifiReady &&
            boostProfile == BoostProfile.ECO_BOOST &&
            (isLightweight || !shouldSpilloverToCellular(System.currentTimeMillis()))
        ) {
            val wifiNet = getNetwork(LinkType.WIFI)
            if (wifiNet != null) return LinkType.WIFI to wifiNet
        }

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

    private fun unregisterWifiCallback() {
        wifiCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
                .onFailure { Log.w(TAG, "Failed to unregister Wi-Fi callback", it) }
        }
        wifiCallback = null
    }

    private fun unregisterCellularCallback() {
        cellularCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
                .onFailure { Log.w(TAG, "Failed to unregister Cellular callback", it) }
        }
        cellularCallback = null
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
                val lp = connectivityManager.getLinkProperties(network)
                val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                val signal = extractSignalDbm(caps)
                val hasV6 = hasGlobalIpv6(lp)

                if (transport == NetworkCapabilities.TRANSPORT_WIFI) {
                    wifiNetwork = network
                    wifiValidated = validated
                    wifiHasIpv6 = hasV6
                    wifiSignalDbm = signal
                    Log.i(TAG, "Wi-Fi available (validated=$validated, ipv6=$hasV6)")
                } else {
                    cellularNetwork = network
                    cellularValidated = validated
                    cellularHasIpv6 = hasV6
                    cellularSignalDbm = signal
                    cellularTimeoutJob?.cancel()
                    _state.update {
                        it.copy(cellularSleepWarning = CellularSleepWarning(isVisible = false))
                    }
                    Log.i(TAG, "Cellular available (validated=$validated, ipv6=$hasV6)")
                }

                onUnderlyingNetworksChanged?.invoke(getUnderlyingNetworks())
                publishState()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val hasV6 = hasGlobalIpv6(linkProperties)
                if (transport == NetworkCapabilities.TRANSPORT_WIFI && wifiNetwork == network) {
                    wifiHasIpv6 = hasV6
                } else if (transport == NetworkCapabilities.TRANSPORT_CELLULAR && cellularNetwork == network) {
                    cellularHasIpv6 = hasV6
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val signal = extractSignalDbm(networkCapabilities)
                if (transport == NetworkCapabilities.TRANSPORT_WIFI) {
                    val prevValidated = wifiValidated
                    wifiValidated = validated
                    wifiSignalDbm = signal
                    if (prevValidated && !validated) {
                        Log.w(TAG, "Wi-Fi lost internet validation — resuming Cellular immediately")
                        exitEcoIdle()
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
                    wifiHasIpv6 = false
                    wifiSignalDbm = null
                    wifiLatencyMs.set(-1)
                    Log.w(TAG, "Wi-Fi lost — exiting Eco Idle to route immediately on Cellular")
                    exitEcoIdle()
                } else if (transport == NetworkCapabilities.TRANSPORT_CELLULAR && cellularNetwork == network) {
                    cellularNetwork = null
                    cellularValidated = false
                    cellularHasIpv6 = false
                    cellularSignalDbm = null
                    cellLatencyMs.set(-1)
                    Log.w(TAG, "Cellular lost")
                    if (!ecoIdleActive) {
                        startCellularTimeoutWatchdog()
                    }
                }
                onUnderlyingNetworksChanged?.invoke(getUnderlyingNetworks())
                publishState()
            }

            override fun onUnavailable() {
                if (transport == NetworkCapabilities.TRANSPORT_CELLULAR && !ecoIdleActive) {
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
            if (isActiveAcquisition.get() && !ecoIdleActive && wifiNetwork != null && cellularNetwork == null) {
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

    /**
     * Runs the telemetry ticker ONLY when acquisition is active, the screen is interactive,
     * and the UI is visible — completely canceling it during screen-off / idle Doze.
     */
    private fun updateTelemetryLoopState() {
        val shouldRun = isActiveAcquisition.get() && isScreenInteractive && isUiVisible && !ecoIdleActive
        if (!shouldRun) {
            telemetryJob?.cancel()
            telemetryJob = null
            return
        }
        if (telemetryJob?.isActive == true) return
        prevSampleTimeMs = System.currentTimeMillis()
        telemetryJob = scope.launch {
            while (isActive && isActiveAcquisition.get() && isScreenInteractive && isUiVisible && !ecoIdleActive) {
                delay(TELEMETRY_INTERVAL_MS)
                publishState()
            }
        }
    }

    private fun hasGlobalIpv6(lp: LinkProperties?): Boolean {
        if (lp == null) return false
        return lp.linkAddresses.any { la ->
            val addr = la.address
            addr is Inet6Address &&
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

        lastWifiThroughputBps.set(wifiDownBps + wifiUpBps)
        lastCellThroughputBps.set(cellDownBps + cellUpBps)

        val wifiUsable = isLinkUsable(LinkType.WIFI)
        val cellUsable = isLinkUsable(LinkType.CELLULAR)
        val spilloverActive = !ecoIdleActive && shouldSpilloverToCellular(nowMs)

        // Update auto-adaptive weights passively from real traffic every 10 s when active.
        if (scheduler.getMode() == RoutingMode.AUTO_ADAPTIVE &&
            !ecoIdleActive &&
            !isMergingAutoPaused() &&
            (nowMs - lastAdaptiveUpdateMs) >= ADAPTIVE_REWEIGHT_INTERVAL_MS &&
            (wifiDownBps + wifiUpBps + cellDownBps + cellUpBps) > 0L
        ) {
            lastAdaptiveUpdateMs = nowMs
            scheduler.updateAdaptiveMetrics(
                wifiAvailable = wifiUsable,
                wifiLatencyMs = wifiLatencyMs.get(),
                wifiThroughputBps = wifiDownBps + wifiUpBps,
                cellularAvailable = cellUsable,
                cellularLatencyMs = cellLatencyMs.get(),
                cellularThroughputBps = cellDownBps + cellUpBps
            )
        }

        val effectiveWifiWeight = if (boostProfile == BoostProfile.ECO_BOOST && !spilloverActive && wifiUsable) {
            100
        } else {
            scheduler.getEffectiveWifiWeightPercent(wifiUsable, cellUsable)
        }
        val effectiveCellWeight = (100 - effectiveWifiWeight).coerceIn(0, 100)
        val powerMode = if (ecoIdleActive) PowerMode.ECO_IDLE else PowerMode.ACTIVE_DUAL_LINK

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
                boostProfile = boostProfile,
                isSpilloverActive = spilloverActive,
                powerMode = powerMode,
                keepCellularStandbyScreenOff = keepCellularStandbyScreenOff,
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
        lastAdaptiveUpdateMs = 0L
        prevSampleTimeMs = System.currentTimeMillis()
    }
}
