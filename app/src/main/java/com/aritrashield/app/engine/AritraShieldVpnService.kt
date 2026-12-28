package com.aritrashield.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.aritrashield.app.AritraShieldApp
import com.aritrashield.app.MainActivity
import com.aritrashield.app.data.model.EngineState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale

/**
 * Unified Dual-Lane Bonding foreground [VpnService] for AritraShield v2.3+.
 *
 * Uses the open-source `net-merge` Go engine (gVisor + tun2socks + `android_setsocknetwork`)
 * directly on the detached TUN descriptor — zero loopback SOCKS5 hop, automatic live
 * speed-based connection weightage, per-family IPv4/IPv6 internet health probes,
 * QUIC (UDP:443) flow balancing, 4 MB TCP `SO_SNDBUF` tuning, and instant IPv6->IPv4
 * Happy Eyeballs fallback when links differ in IPv6 support.
 */
class AritraShieldVpnService : VpnService() {

    companion object {
        private const val TAG = "AritraShieldVpnService"
        const val ACTION_START = "com.aritrashield.app.action.START_VPN"
        const val ACTION_STOP = "com.aritrashield.app.action.STOP_VPN"

        private const val CHANNEL_ID = "aritrashield_vpn_channel"
        private const val NOTIFICATION_ID = 2001

        // 1400 avoids packet fragmentation & MTU black holes across cellular 464XLAT/CLAT and PPPoE Wi-Fi.
        private const val MTU = 1400
        private const val NETWORK_WAIT_MS = 3000L

        private val _engineState = MutableStateFlow(EngineState.STOPPED)
        val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

        private val _sessionStartMs = MutableStateFlow(0L)
        val sessionStartMs: StateFlow<Long> = _sessionStartMs.asStateFlow()
    }

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val powerManager by lazy { getSystemService(android.os.PowerManager::class.java) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    private var tun: ParcelFileDescriptor? = null
    private var notificationJob: Job? = null
    private var prefsObserverJob: Job? = null
    private var establishScheduled = false
    private var lastNotificationKey: String? = null

    @Volatile private var showSpeedInStatusBar: Boolean = true
    @Volatile private var showLiveNotification: Boolean = true

    private val app: AritraShieldApp
        get() = application as AritraShieldApp

    private val socketProtector = object : netmerge.SocketProtector {
        override fun protect(fd: Long): Boolean {
            return runCatching { this@AritraShieldVpnService.protect(fd.toInt()) }.getOrDefault(false)
        }
    }

    /**
     * Tells the Go engine which app owns a flow so parallel connections from the same app
     * (browsers, download managers, Speedtest Multi) spread across both Wi-Fi and Mobile Data.
     */
    private val ownerResolver = object : netmerge.OwnerResolver {
        override fun ownerUid(proto: Long, srcIP: String, srcPort: Long, dstIP: String, dstPort: Long): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
            return try {
                connectivity.getConnectionOwnerUid(
                    proto.toInt(),
                    InetSocketAddress(InetAddress.getByName(srcIP), srcPort.toInt()),
                    InetSocketAddress(InetAddress.getByName(dstIP), dstPort.toInt())
                ).toLong()
            } catch (_: Exception) {
                -1
            }
        }
    }

    private val establishAnyway = Runnable { establishTunnel() }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpnEngine()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                startVpnEngine()
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN permission revoked by system")
        stopVpnEngine()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnEngine()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpnEngine() {
        if (_engineState.value == EngineState.RUNNING || _engineState.value == EngineState.STARTING) {
            return
        }
        _engineState.value = EngineState.STARTING
        startAsForeground(buildNotification("Starting dual-lane engine…"))

        runCatching {
            netmerge.Netmerge.setSocketProtector(socketProtector)
            netmerge.Netmerge.setOwnerResolver(ownerResolver)
            netmerge.Netmerge.startMonitor()
        }.onFailure {
            Log.e(TAG, "Failed to initialize netmerge engine", it)
            _engineState.value = EngineState.ERROR
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        app.dualLaneNetworkManager.onNetworksChanged = { tracked ->
            main.post {
                val arr = tracked.map { it.network }.toTypedArray()
                runCatching {
                    setUnderlyingNetworks(if (arr.isEmpty()) null else arr)
                }
                if (_engineState.value == EngineState.STARTING && tun == null && tracked.isNotEmpty()) {
                    establishTunnel()
                }
            }
        }

        app.dualLaneNetworkManager.startMonitoring()
        app.dualLaneNetworkManager.applyEngineMode()

        // Wait briefly for the first usable network before establishing the TUN so Android never
        // marks the brand-new VPN as "Network has no internet access".
        if (!establishScheduled) {
            establishScheduled = true
            main.postDelayed(establishAnyway, NETWORK_WAIT_MS)
        }
    }

    private fun establishTunnel() {
        main.removeCallbacks(establishAnyway)
        establishScheduled = false
        if (_engineState.value != EngineState.STARTING || tun != null) return

        val tracked = app.dualLaneNetworkManager.currentTracked()
        val builder = Builder()
            .setSession("AritraShield Dual-Lane")
            .setMtu(MTU)
            .addAddress("198.18.0.1", 24)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
            .addDisallowedApplication(packageName)
            .setConfigureIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )

        // Apply per-app VPN bypass exclusions (e.g., MicroG, banking apps, local LAN apps).
        val bypassed = runCatching {
            kotlinx.coroutines.runBlocking {
                app.preferences.bypassedPackages.let { flow ->
                    var out: Set<String> = emptySet()
                    kotlinx.coroutines.withTimeoutOrNull(500L) {
                        flow.collect {
                            out = it
                            throw kotlinx.coroutines.CancellationException()
                        }
                    }
                    out
                }
            }
        }.getOrDefault(emptySet())
        for (pkg in bypassed) {
            if (pkg.isNotBlank() && pkg != packageName) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                builder.excludeRoute(IpPrefix(InetAddress.getByName("224.0.0.0"), 4))
                builder.excludeRoute(IpPrefix(InetAddress.getByName("255.255.255.255"), 32))
            }
        }

        if (tracked.isNotEmpty()) {
            builder.setUnderlyingNetworks(tracked.map { it.network }.toTypedArray())
        }

        // Capture IPv6 with a ULA so when links differ in IPv6 support, gVisor rejects IPv6 at
        // SYN (instant RST) and apps move to IPv4 immediately, keeping both lanes active.
        runCatching {
            builder.addAddress("fd6e:6d65:7267::1", 64)
            builder.addRoute("::", 0)
            builder.addDnsServer("2606:4700:4700::1111")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                builder.excludeRoute(IpPrefix(InetAddress.getByName("ff00::"), 8))
            }
        }

        val pfd = runCatching { builder.establish() }.onFailure {
            Log.e(TAG, "Failed to establish TUN", it)
        }.getOrNull()

        if (pfd == null) {
            Log.e(TAG, "TUN descriptor returned null; stopping")
            stopVpnEngine()
            stopSelf()
            return
        }

        tun = pfd
        app.dualLaneNetworkManager.pushNetworksToEngine()
        app.dualLaneNetworkManager.applyEngineMode()

        try {
            // Go engine owns and closes the detached fd.
            val detachedFd = pfd.detachFd().toLong()
            tun = null
            netmerge.Netmerge.start(detachedFd, MTU.toLong())
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to start netmerge Go engine", ex)
            runCatching { pfd.close() }
            tun = null
            stopVpnEngine()
            stopSelf()
            return
        }

        _sessionStartMs.value = System.currentTimeMillis()
        _engineState.value = EngineState.RUNNING
        startNotificationUpdater()
        serviceScope.launch {
            runCatching {
                app.dnsFilterEngine.loadCachedBlocklists()
                netmerge.Netmerge.setWhitelistDomains(app.dnsFilterEngine.exportWhitelistText())
                netmerge.Netmerge.setBlocklistDomains(app.dnsFilterEngine.exportBlockedDomainsText())
                netmerge.Netmerge.setAdBlockEnabled(app.engineRepository.adBlockStats.value.enabled)
                app.preferences.blockQuic.collect { block ->
                    netmerge.Netmerge.setBlockQUIC(block)
                }
            }
        }
        Log.i(TAG, "AritraShield Dual-Lane Engine started (MTU=$MTU) with ${tracked.size} network(s), ${bypassed.size} bypassed app(s)")
    }

    private fun stopVpnEngine() {
        main.removeCallbacks(establishAnyway)
        establishScheduled = false

        if (_engineState.value == EngineState.STOPPED) return
        _engineState.value = EngineState.STOPPING

        notificationJob?.cancel()
        notificationJob = null
        prefsObserverJob?.cancel()
        prefsObserverJob = null
        lastNotificationKey = null
        StatusBarSpeedIcon.clearCache()

        app.dualLaneNetworkManager.onNetworksChanged = null
        app.dualLaneNetworkManager.stopMonitoring()

        runCatching { netmerge.Netmerge.stop() }
        runCatching { netmerge.Netmerge.setOwnerResolver(null) }
        runCatching { netmerge.Netmerge.setSocketProtector(null) }
        runCatching { tun?.close() }
        tun = null

        _sessionStartMs.value = 0L
        stopForeground(STOP_FOREGROUND_REMOVE)
        _engineState.value = EngineState.STOPPED
        Log.i(TAG, "AritraShield Dual-Lane Engine stopped")
    }

    private fun startNotificationUpdater() {
        notificationJob?.cancel()
        prefsObserverJob?.cancel()

        prefsObserverJob = serviceScope.launch {
            launch {
                app.preferences.showSpeedInStatusBar.collect { showSpeedInStatusBar = it }
            }
            launch {
                app.preferences.showLiveNotification.collect {
                    showLiveNotification = it
                    lastNotificationKey = null
                }
            }
        }

        val manager = getSystemService(NotificationManager::class.java)
        notificationJob = serviceScope.launch {
            while (isActive && _engineState.value == EngineState.RUNNING) {
                val interactive = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)
                if (!interactive) {
                    // Screen is off: skip IPC notification churn & bitmap rendering to save battery.
                    delay(4000)
                    continue
                }

                if (!showLiveNotification) {
                    val key = "minimal|${showSpeedInStatusBar}"
                    if (key != lastNotificationKey) {
                        lastNotificationKey = key
                        val speed = if (showSpeedInStatusBar) {
                            app.dualLaneNetworkManager.speedMetrics.value.combinedMbps
                        } else null
                        manager?.notify(
                            NOTIFICATION_ID,
                            buildNotification(
                                text = "Protection & bonding active (quiet mode)",
                                title = "AritraShield Active",
                                statusBarMbps = speed
                            )
                        )
                    }
                    delay(3000)
                    continue
                }

                val dl = app.dualLaneNetworkManager.dualLaneStats.value
                val metrics = app.dualLaneNetworkManager.speedMetrics.value
                val speed = metrics.combinedMbps
                val speedText = String.format(Locale.US, "%.1f Mbps", speed)
                val boostPart = if (metrics.bindingBoostMbps >= 0.2) {
                    String.format(Locale.US, " (+%.1f boost)", metrics.bindingBoostMbps)
                } else ""
                val blocked = app.engineRepository.adBlockStats.value.blockedLast24h
                val wifiPart = if (dl.wifi.isConnected) "Wi-Fi ${dl.wifi.weightPercent}%" else "Wi-Fi off"
                val cellPart = if (dl.cellular.isConnected) "5G/4G ${dl.cellular.weightPercent}%" else "Mobile off"
                val title = "AritraShield · $speedText$boostPart"
                val text = "$wifiPart · $cellPart · $blocked ads blocked (24h)"
                val iconKey = if (showSpeedInStatusBar) StatusBarSpeedIcon.formatPair(speed).let { "${it.first}${it.second}" } else "lock"
                val key = "$title|$text|$iconKey"

                if (key != lastNotificationKey) {
                    lastNotificationKey = key
                    manager?.notify(
                        NOTIFICATION_ID,
                        buildNotification(
                            text = text,
                            title = title,
                            statusBarMbps = if (showSpeedInStatusBar) speed else null
                        )
                    )
                }
                delay(2000)
            }
        }
    }

    private fun startAsForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                )
            } catch (_: SecurityException) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        text: String,
        title: String = "AritraShield Dual-Lane",
        statusBarMbps: Double? = null
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AritraShieldVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)

        if (statusBarMbps != null) {
            builder.setSmallIcon(StatusBarSpeedIcon.getIcon(statusBarMbps))
        } else {
            builder.setSmallIcon(android.R.drawable.ic_lock_lock)
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AritraShield Dual-Lane Engine",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status for Dual-Lane Wi-Fi + Mobile Data bonding"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }
}
