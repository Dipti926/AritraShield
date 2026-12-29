package com.aritrashield.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.aritrashield.app.AritraShieldApp
import com.aritrashield.app.MainActivity
import com.aritrashield.app.data.model.EngineState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale

/**
 * Crash-proof, battery-efficient Dual-Lane Bonding foreground [VpnService].
 *
 * - Runs all JNI, ConnectivityManager, InetAddress, and TUN establishment work strictly
 *   off the main thread on [Dispatchers.IO].
 * - Calls [ServiceCompat.startForeground] with [ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE]
 *   on Android 14+ inside try/catch so FGS restrictions never crash the process.
 * - Uses passive real-traffic RTT tracking, event-driven screen-off suspension,
 *   MTU 1400, mandatory `protect(fd)` + `android_setsocknetwork()`, and [AppCrashLogger].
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

        private val _lastErrorMessage = MutableStateFlow<String?>(null)
        val lastErrorMessage: StateFlow<String?> = _lastErrorMessage.asStateFlow()

        private val _screenInteractive = MutableStateFlow(true)
        val screenInteractive: StateFlow<Boolean> = _screenInteractive.asStateFlow()
    }

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineMutex = Mutex()

    @Volatile
    private var tun: ParcelFileDescriptor? = null

    private var startJob: Job? = null
    private var notificationJob: Job? = null
    private var prefsObserverJob: Job? = null
    private var blockQuicJob: Job? = null
    private var lastNotificationKey: String? = null
    private var screenReceiverRegistered = false

    @Volatile private var showSpeedInStatusBar: Boolean = true
    @Volatile private var showLiveNotification: Boolean = true

    private val app: AritraShieldApp
        get() = application as AritraShieldApp

    private val socketProtector = object : netmerge.SocketProtector {
        override fun protect(fd: Long): Boolean {
            return runCatching { this@AritraShieldVpnService.protect(fd.toInt()) }.getOrDefault(false)
        }
    }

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

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val interactive = when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> false
                Intent.ACTION_SCREEN_ON -> true
                else -> return
            }
            _screenInteractive.value = interactive
            serviceScope.launch {
                runCatching { netmerge.Netmerge.setPowerSaveMode(!interactive) }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        _screenInteractive.value = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }.onFailure {
            AppCrashLogger.recordException(TAG, "Failed to register screen receiver", it)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    stopVpnEngine(targetState = EngineState.STOPPED)
                    withContext(Dispatchers.Main) {
                        stopSelf()
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                createNotificationChannel()
                if (!startAsForeground(buildNotification("Starting dual-lane engine…"))) {
                    runCatching { stopSelf() }
                    return START_NOT_STICKY
                }
                if (_engineState.value != EngineState.RUNNING && _engineState.value != EngineState.STARTING) {
                    startJob?.cancel()
                    startJob = serviceScope.launch {
                        startVpnEngine()
                    }
                }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN permission revoked by system")
        AppCrashLogger.recordEvent("WARN", "VPN", "VPN permission revoked by system")
        serviceScope.launch {
            stopVpnEngine(targetState = EngineState.STOPPED)
            withContext(Dispatchers.Main) { stopSelf() }
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        startJob?.cancel()
        notificationJob?.cancel()
        prefsObserverJob?.cancel()
        blockQuicJob?.cancel()
        StatusBarSpeedIcon.clearCache()

        // Best-effort non-blocking teardown so onDestroy never ANRs on the main thread.
        val oldTun = tun
        tun = null
        app.dualLaneNetworkManager.onNetworksChanged = null
        app.dualLaneNetworkManager.stopMonitoring()
        if (_engineState.value != EngineState.ERROR) {
            _engineState.value = EngineState.STOPPED
        }
        _sessionStartMs.value = 0L

        Thread({
            runCatching { netmerge.Netmerge.stop() }
            runCatching { netmerge.Netmerge.setOwnerResolver(null) }
            runCatching { netmerge.Netmerge.setSocketProtector(null) }
            runCatching { oldTun?.close() }
        }, "aritrashield-cleanup").apply {
            isDaemon = true
            start()
        }

        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun startVpnEngine() = engineMutex.withLock {
        if (_engineState.value == EngineState.RUNNING || _engineState.value == EngineState.STARTING) {
            return@withLock
        }

        _lastErrorMessage.value = null
        _engineState.value = EngineState.STARTING

        // Guard against starting the service without granted VPN permission.
        val prepareNeeded = runCatching { VpnService.prepare(this@AritraShieldVpnService) }.getOrNull()
        if (prepareNeeded != null) {
            failStart("VPN permission is not granted. Tap Start to authorize.")
            return@withLock
        }

        try {
            netmerge.Netmerge.setSocketProtector(socketProtector)
            netmerge.Netmerge.setOwnerResolver(ownerResolver)
            netmerge.Netmerge.setPowerSaveMode(!_screenInteractive.value)
            netmerge.Netmerge.startMonitor()
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "Failed to initialize native Go engine", t)
            failStart("Failed to initialize native engine: ${t.message ?: t::class.java.simpleName}")
            return@withLock
        }

        val firstNetworkReady = CompletableDeferred<Unit>()
        app.dualLaneNetworkManager.onNetworksChanged = { tracked ->
            val arr = tracked.map { it.network }.toTypedArray()
            runCatching {
                setUnderlyingNetworks(if (arr.isEmpty()) null else arr)
            }
            if (tracked.isNotEmpty() && !firstNetworkReady.isCompleted) {
                firstNetworkReady.complete(Unit)
            }
        }

        try {
            app.dualLaneNetworkManager.startMonitoring()
            app.dualLaneNetworkManager.applyEngineMode()
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "Failed to start network monitoring", t)
            failStart("Network monitoring error: ${t.message ?: t::class.java.simpleName}")
            return@withLock
        }

        // Wait briefly for the first usable network before establishing TUN so Android never
        // marks the brand-new VPN as "Network has no internet access".
        if (app.dualLaneNetworkManager.currentTracked().isEmpty()) {
            withTimeoutOrNull(NETWORK_WAIT_MS) {
                firstNetworkReady.await()
            }
        }

        if (_engineState.value != EngineState.STARTING) {
            return@withLock
        }

        establishTunnelLocked()
    }

    private suspend fun establishTunnelLocked() {
        val tracked = app.dualLaneNetworkManager.currentTracked()
        val bypassed = runCatching {
            app.preferences.bypassedPackages.first()
        }.getOrDefault(emptySet())

        val builder = try {
            Builder()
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
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "Failed to configure VPN Builder", t)
            failStart("VPN configuration failed: ${t.message ?: t::class.java.simpleName}")
            return
        }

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
                builder.excludeRoute(IpPrefix(InetAddress.getByName("169.254.0.0"), 16))
                builder.excludeRoute(IpPrefix(InetAddress.getByName("192.168.0.0"), 16))
                builder.excludeRoute(IpPrefix(InetAddress.getByName("172.16.0.0"), 12))
            }
        }

        if (tracked.isNotEmpty()) {
            runCatching {
                builder.setUnderlyingNetworks(tracked.map { it.network }.toTypedArray())
            }
        }

        // Capture IPv6 with a ULA so when links differ in IPv6 support, gVisor rejects IPv6 at
        // SYN (instant RST) and apps move to IPv4 immediately, keeping both lanes active.
        runCatching {
            builder.addAddress("fd6e:6d65:7267::1", 64)
            builder.addRoute("::", 0)
            builder.addDnsServer("2606:4700:4700::1111")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                builder.excludeRoute(IpPrefix(InetAddress.getByName("ff00::"), 8))
                builder.excludeRoute(IpPrefix(InetAddress.getByName("fe80::"), 10))
            }
        }

        val pfd = try {
            builder.establish()
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "builder.establish() threw an exception", t)
            failStart("Failed to establish VPN interface: ${t.message ?: t::class.java.simpleName}")
            return
        }

        if (pfd == null) {
            failStart("Unable to create VPN interface (another VPN may be active or permission was revoked).")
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
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "Failed to start netmerge Go engine", t)
            runCatching { pfd.close() }
            tun = null
            failStart("Engine startup failed: ${t.message ?: t::class.java.simpleName}")
            return
        }

        _lastErrorMessage.value = null
        _sessionStartMs.value = System.currentTimeMillis()
        _engineState.value = EngineState.RUNNING
        AppCrashLogger.recordEvent(
            "INFO",
            "VPN",
            "Started (MTU=$MTU, ${tracked.size} link(s), ${bypassed.size} bypassed)"
        )
        startNotificationUpdater()

        blockQuicJob?.cancel()
        blockQuicJob = serviceScope.launch {
            try {
                app.dnsFilterEngine.loadCachedBlocklists()
                netmerge.Netmerge.setWhitelistDomains(app.dnsFilterEngine.exportWhitelistText())
                netmerge.Netmerge.setBlocklistDomains(app.dnsFilterEngine.exportBlockedDomainsText())
                netmerge.Netmerge.setAdBlockEnabled(app.engineRepository.adBlockStats.value.enabled)
                app.preferences.blockQuic.collect { block ->
                    netmerge.Netmerge.setBlockQUIC(block)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppCrashLogger.recordException(TAG, "AdBlock/QUIC sync failed (VPN continues running)", t)
            }
        }
        Log.i(TAG, "AritraShield Dual-Lane Engine started (MTU=$MTU) with ${tracked.size} network(s), ${bypassed.size} bypassed app(s)")
    }

    private suspend fun failStart(reason: String) {
        Log.e(TAG, reason)
        AppCrashLogger.recordEvent("ERROR", "VPN", reason)
        _lastErrorMessage.value = reason
        _engineState.value = EngineState.ERROR
        stopVpnEngineUnlocked(targetState = EngineState.ERROR)
        withContext(Dispatchers.Main) {
            runCatching { stopSelf() }
        }
    }

    private suspend fun stopVpnEngine(targetState: EngineState = EngineState.STOPPED) = engineMutex.withLock {
        stopVpnEngineUnlocked(targetState)
    }

    private fun stopVpnEngineUnlocked(targetState: EngineState) {
        if (_engineState.value == EngineState.STOPPED && targetState == EngineState.STOPPED) return
        if (targetState == EngineState.STOPPED) {
            _engineState.value = EngineState.STOPPING
        }

        notificationJob?.cancel()
        notificationJob = null
        prefsObserverJob?.cancel()
        prefsObserverJob = null
        blockQuicJob?.cancel()
        blockQuicJob = null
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
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        _engineState.value = targetState
        Log.i(TAG, "AritraShield Dual-Lane Engine state -> $targetState")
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
                // Suspend with zero CPU wakeups while the screen is off.
                if (!_screenInteractive.value) {
                    screenInteractive.first { it }
                    continue
                }

                if (!showLiveNotification) {
                    val key = "minimal|$showSpeedInStatusBar"
                    if (key != lastNotificationKey) {
                        lastNotificationKey = key
                        val speed = if (showSpeedInStatusBar) {
                            app.dualLaneNetworkManager.speedMetrics.value.combinedMbps
                        } else null
                        runCatching {
                            manager?.notify(
                                NOTIFICATION_ID,
                                buildNotification(
                                    text = "Protection & bonding active (quiet mode)",
                                    title = "AritraShield Active",
                                    statusBarMbps = speed
                                )
                            )
                        }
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
                val iconKey = if (showSpeedInStatusBar) {
                    StatusBarSpeedIcon.formatPair(speed).let { "${it.first}${it.second}" }
                } else "lock"
                val key = "$title|$text|$iconKey"

                if (key != lastNotificationKey) {
                    lastNotificationKey = key
                    runCatching {
                        manager?.notify(
                            NOTIFICATION_ID,
                            buildNotification(
                                text = text,
                                title = title,
                                statusBarMbps = if (showSpeedInStatusBar) speed else null
                            )
                        )
                    }
                }
                delay(5000)
            }
        }
    }

    private fun startAsForeground(notification: Notification): Boolean {
        return try {
            createNotificationChannel()
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            true
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "startForeground failed", t)
            _lastErrorMessage.value = "Unable to start foreground service: ${t.message ?: t::class.java.simpleName}"
            _engineState.value = EngineState.ERROR
            false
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
            runCatching {
                builder.setSmallIcon(StatusBarSpeedIcon.getIcon(statusBarMbps))
            }.onFailure {
                builder.setSmallIcon(android.R.drawable.ic_lock_lock)
            }
        } else {
            builder.setSmallIcon(android.R.drawable.ic_lock_lock)
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        runCatching {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AritraShield Dual-Lane Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status for Dual-Lane Wi-Fi + Mobile Data bonding"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }.onFailure {
            AppCrashLogger.recordException(TAG, "Failed to create notification channel", it)
        }
    }
}
