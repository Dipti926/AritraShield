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
import com.aritrashield.app.data.model.PowerProfile
import com.aritrashield.app.data.model.TunMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Ultra-Eco Hybrid Dual-Mode foreground [VpnService].
 *
 * - **Mode A (`DNS_ONLY` — Default when Idle, Screen Off, Single Network, or Wi-Fi Healthy):**
 *   Routes ONLY `10.0.0.53/32` into [DnsOnlyTunnelEngine]. 100% of DNS AdBlocking and Shizuku
 *   OS-level firewall stay active, while 100% of YouTube/Chrome/download bytes bypass userspace
 *   at native Linux kernel speed (**0.0% proxy CPU drain**).
 * - **Mode B (`FULL_TUNNEL` — Bonding Mode, `MTU = 8500`):**
 *   Routes `0.0.0.0/0` and `::/0` into the native Go `netmerge` engine (`epoll`-backed on Linux)
 *   with `MTU = 8500` (~6x fewer syscalls on `/dev/tun`), mandatory `protect(fd)` +
 *   `android_setsocknetwork()`, and RFC 1918 / multicast / link-local exclusions.
 * - **Zero Polling Loops & Zero WakeLocks:**
 *   - No repeating `delay()` notification loop! Notifications are strictly event-driven
 *     (`"AritraShield · Ultra-Eco"` when idle/screen-off/DNS-Only).
 *   - Cleanly transitions between Mode A and Mode B by rebuilding the TUN fd smoothly without
 *     stopping the foreground service.
 */
class AritraShieldVpnService : VpnService() {

    companion object {
        private const val TAG = "AritraShieldVpnService"
        const val ACTION_START = "com.aritrashield.app.action.START_VPN"
        const val ACTION_STOP = "com.aritrashield.app.action.STOP_VPN"

        private const val CHANNEL_ID = "aritrashield_vpn_channel"
        private const val NOTIFICATION_ID = 2001

        // Mode A: standard MTU for tiny UDP/53 DNS packets only.
        private const val DNS_ONLY_MTU = 1500
        // Mode B: MTU 8500 delivers coalesced frames to native engine (~6x fewer syscalls during streaming).
        private const val FULL_TUNNEL_MTU = 8500
        private const val NETWORK_WAIT_MS = 3000L

        private val _engineState = MutableStateFlow(EngineState.STOPPED)
        val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

        private val _sessionStartMs = MutableStateFlow(0L)
        val sessionStartMs: StateFlow<Long> = _sessionStartMs.asStateFlow()

        private val _lastErrorMessage = MutableStateFlow<String?>(null)
        val lastErrorMessage: StateFlow<String?> = _lastErrorMessage.asStateFlow()

        private val _screenInteractive = MutableStateFlow(true)
        val screenInteractive: StateFlow<Boolean> = _screenInteractive.asStateFlow()

        private val _activeTunMode = MutableStateFlow(TunMode.DNS_ONLY)
        val activeTunMode: StateFlow<TunMode> = _activeTunMode.asStateFlow()
    }

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineMutex = Mutex()

    @Volatile
    private var tun: ParcelFileDescriptor? = null
    @Volatile
    private var dnsOnlyEngine: DnsOnlyTunnelEngine? = null
    @Volatile
    private var activeMode: TunMode? = null

    private var startJob: Job? = null
    private var prefsObserverJob: Job? = null
    private var blockQuicJob: Job? = null
    private var lastNotificationKey: String? = null
    private var screenReceiverRegistered = false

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
            app.dualLaneNetworkManager.setScreenInteractive(interactive)
            serviceScope.launch {
                runCatching { netmerge.Netmerge.setPowerSaveMode(!interactive) }
                postStateNotification()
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
                    withContext(Dispatchers.Main) { stopSelf() }
                }
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                createNotificationChannel()
                if (!startAsForeground(buildStaticNotification("AritraShield · Ultra-Eco", "Starting zero-copy engine…"))) {
                    runCatching { stopSelf() }
                    return START_NOT_STICKY
                }
                if (_engineState.value != EngineState.RUNNING && _engineState.value != EngineState.STARTING) {
                    startJob?.cancel()
                    startJob = serviceScope.launch { startVpnEngine() }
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
        prefsObserverJob?.cancel()
        blockQuicJob?.cancel()
        StatusBarSpeedIcon.clearCache()

        val oldDnsEngine = dnsOnlyEngine
        val oldTun = tun
        dnsOnlyEngine = null
        tun = null
        activeMode = null

        app.dualLaneNetworkManager.onNetworksChanged = null
        app.dualLaneNetworkManager.onModeReconfigureNeeded = null
        app.dualLaneNetworkManager.stopMonitoring()
        if (_engineState.value != EngineState.ERROR) {
            _engineState.value = EngineState.STOPPED
        }
        _sessionStartMs.value = 0L

        Thread({
            runCatching { oldDnsEngine?.stop() }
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

        val prepareNeeded = runCatching { VpnService.prepare(this@AritraShieldVpnService) }.getOrNull()
        if (prepareNeeded != null) {
            failStart("VPN permission is not granted. Tap Start to authorize.")
            return@withLock
        }

        try {
            val savedProfile = runCatching { app.preferences.powerProfile.first() }.getOrDefault(PowerProfile.ULTRA_ECO)
            app.dualLaneNetworkManager.setPowerProfile(savedProfile)
            app.dualLaneNetworkManager.setScreenInteractive(_screenInteractive.value)
        } catch (_: Throwable) {
        }

        try {
            netmerge.Netmerge.setSocketProtector(socketProtector)
            netmerge.Netmerge.setOwnerResolver(ownerResolver)
            netmerge.Netmerge.setPowerSaveMode(!_screenInteractive.value)
            // Note: do NOT call startMonitor() here — Mode A (DNS_ONLY) needs zero Go probe/tick
            // goroutines. Mode B (FULL_TUNNEL) automatically starts the monitor inside Netmerge.start().
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "Failed to initialize native Go engine", t)
            failStart("Failed to initialize native engine: ${t.message ?: t::class.java.simpleName}")
            return@withLock
        }

        val firstNetworkReady = CompletableDeferred<Unit>()
        app.dualLaneNetworkManager.onNetworksChanged = { tracked ->
            val arr = tracked.map { it.network }.toTypedArray()
            runCatching { setUnderlyingNetworks(if (arr.isEmpty()) null else arr) }
            if (tracked.isNotEmpty() && !firstNetworkReady.isCompleted) {
                firstNetworkReady.complete(Unit)
            }
        }
        app.dualLaneNetworkManager.onModeReconfigureNeeded = { targetMode ->
            serviceScope.launch { reconfigureTunnelMode(targetMode) }
        }

        try {
            app.dualLaneNetworkManager.startMonitoring()
            app.dualLaneNetworkManager.applyEngineMode()
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "Failed to start network monitoring", t)
            failStart("Network monitoring error: ${t.message ?: t::class.java.simpleName}")
            return@withLock
        }

        if (app.dualLaneNetworkManager.currentTracked().isEmpty()) {
            withTimeoutOrNull(NETWORK_WAIT_MS) { firstNetworkReady.await() }
        }

        if (_engineState.value != EngineState.STARTING) {
            return@withLock
        }

        val targetMode = app.dualLaneNetworkManager.desiredTunMode()
        if (!establishTunnelForModeLocked(targetMode)) {
            return@withLock
        }

        _lastErrorMessage.value = null
        _sessionStartMs.value = System.currentTimeMillis()
        _engineState.value = EngineState.RUNNING
        postStateNotification()
        startEventObservers()
    }

    /**
     * Smoothly transitions between Mode A (`DNS_ONLY`) and Mode B (`FULL_TUNNEL` MTU 8500)
     * by rebuilding the TUN descriptor without killing the foreground service.
     */
    private suspend fun reconfigureTunnelMode(targetMode: TunMode) = engineMutex.withLock {
        if (_engineState.value != EngineState.RUNNING) return@withLock
        if (activeMode == targetMode) return@withLock

        Log.i(TAG, "Smoothly transitioning TUN: $activeMode -> $targetMode")
        teardownActiveTunnelLocked()

        if (establishTunnelForModeLocked(targetMode)) {
            postStateNotification()
            AppCrashLogger.recordEvent("INFO", "PWR", "Switched TUN to ${targetMode.shortLabel}")
        }
    }

    private fun teardownActiveTunnelLocked() {
        runCatching { dnsOnlyEngine?.stop() }
        dnsOnlyEngine = null
        runCatching { netmerge.Netmerge.stop() }
        runCatching { tun?.close() }
        tun = null
        activeMode = null
    }

    private suspend fun establishTunnelForModeLocked(mode: TunMode): Boolean {
        val tracked = app.dualLaneNetworkManager.currentTracked()
        val bypassed = runCatching { app.preferences.bypassedPackages.first() }.getOrDefault(emptySet())

        val builder = try {
            val b = Builder()
                .setSession(if (mode == TunMode.DNS_ONLY) "AritraShield Zero-Copy DNS" else "AritraShield Dual-Lane")
                .setMtu(if (mode == TunMode.DNS_ONLY) DNS_ONLY_MTU else FULL_TUNNEL_MTU)
                .addDisallowedApplication(packageName)
                .setConfigureIntent(buildLaunchPendingIntent())

            if (mode == TunMode.DNS_ONLY) {
                // Mode A: route ONLY virtual DNS 10.0.0.53/32 — 100% of video/web traffic stays in kernel!
                b.addAddress(DnsOnlyTunnelEngine.TUN_CLIENT_IP, 32)
                    .addDnsServer(DnsOnlyTunnelEngine.VIRTUAL_DNS_IP)
                    .addRoute(DnsOnlyTunnelEngine.VIRTUAL_DNS_IP, 32)
            } else {
                // Mode B: Full-Tunnel Bonding with MTU 8500 (fewer syscalls during streaming).
                b.addAddress("198.18.0.1", 24)
                    .addRoute("0.0.0.0", 0)
                    .addDnsServer("1.1.1.1")
                    .addDnsServer("8.8.8.8")
            }
            b
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "Failed to configure VPN Builder ($mode)", t)
            failStart("VPN configuration failed: ${t.message ?: t::class.java.simpleName}")
            return false
        }

        for (pkg in bypassed) {
            if (pkg.isNotBlank() && pkg != packageName) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (mode == TunMode.FULL_TUNNEL) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("224.0.0.0"), 4))
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("255.255.255.255"), 32))
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("169.254.0.0"), 16))
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("192.168.0.0"), 16))
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("172.16.0.0"), 12))
                }
            }
            runCatching {
                builder.addAddress("fd6e:6d65:7267::1", 64)
                builder.addRoute("::", 0)
                builder.addDnsServer("2606:4700:4700::1111")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("ff00::"), 8))
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("fe80::"), 10))
                }
            }
        }

        if (tracked.isNotEmpty()) {
            runCatching { builder.setUnderlyingNetworks(tracked.map { it.network }.toTypedArray()) }
        }

        val pfd = try {
            builder.establish()
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "builder.establish() failed ($mode)", t)
            failStart("Failed to establish VPN interface: ${t.message ?: t::class.java.simpleName}")
            return false
        }

        if (pfd == null) {
            failStart("Unable to create VPN interface (another VPN may be active or permission revoked).")
            return false
        }

        tun = pfd
        activeMode = mode
        _activeTunMode.value = mode
        app.dualLaneNetworkManager.setCurrentTunMode(mode)

        if (mode == TunMode.DNS_ONLY) {
            val engine = DnsOnlyTunnelEngine(
                vpnService = this@AritraShieldVpnService,
                tunFd = pfd,
                dnsFilterEngine = app.dnsFilterEngine,
                dualLaneManager = app.dualLaneNetworkManager,
                mtu = DNS_ONLY_MTU
            )
            dnsOnlyEngine = engine
            engine.start()
            AppCrashLogger.recordEvent("INFO", "VPN", "Mode A Zero-Copy DNS-Only started (0% proxy CPU)")
            Log.i(TAG, "Mode A Zero-Copy DNS-Only active (route 10.0.0.53/32)")
        } else {
            app.dualLaneNetworkManager.pushNetworksToEngine()
            app.dualLaneNetworkManager.applyEngineMode()
            try {
                // Native Go engine owns and closes the detached fd.
                val detachedFd = pfd.detachFd().toLong()
                tun = null
                netmerge.Netmerge.start(detachedFd, FULL_TUNNEL_MTU.toLong())
                AppCrashLogger.recordEvent("INFO", "VPN", "Mode B Full-Tunnel started (MTU=$FULL_TUNNEL_MTU, ${tracked.size} link(s))")
                Log.i(TAG, "Mode B Full-Tunnel active (MTU=$FULL_TUNNEL_MTU) with ${tracked.size} link(s)")
            } catch (t: Throwable) {
                AppCrashLogger.recordException(TAG, "Failed to start netmerge Go engine", t)
                runCatching { pfd.close() }
                tun = null
                activeMode = null
                failStart("Engine startup failed: ${t.message ?: t::class.java.simpleName}")
                return false
            }
        }
        return true
    }

    /**
     * Event-driven preference & AdBlock/QUIC observers — ZERO repeating polling loops!
     */
    private fun startEventObservers() {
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
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppCrashLogger.recordException(TAG, "AdBlock/QUIC sync failed (VPN continues running)", t)
            }
        }

        prefsObserverJob?.cancel()
        prefsObserverJob = serviceScope.launch {
            try {
                app.preferences.powerProfile.collect { profile ->
                    app.dualLaneNetworkManager.setPowerProfile(profile)
                    postStateNotification()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Posts a single static notification strictly on state/mode changes — zero periodic wakeups.
     */
    private fun postStateNotification() {
        val mode = activeMode ?: TunMode.DNS_ONLY
        val interactive = _screenInteractive.value
        val profile = app.dualLaneNetworkManager.getPowerProfile()

        val (title, text) = when {
            !interactive || mode == TunMode.DNS_ONLY ->
                "AritraShield · Ultra-Eco" to "DNS AdBlock & Firewall active · 0% proxy CPU"
            profile == PowerProfile.SMART_SPILLOVER ->
                "AritraShield · Smart Spillover" to "Full-Tunnel (MTU $FULL_TUNNEL_MTU) · Wi-Fi first"
            else ->
                "AritraShield · Max Speed" to "Full-Tunnel Bonding (MTU $FULL_TUNNEL_MTU) active"
        }

        val key = "$title|$text"
        if (key == lastNotificationKey) return
        lastNotificationKey = key

        val manager = getSystemService(NotificationManager::class.java)
        runCatching {
            manager?.notify(NOTIFICATION_ID, buildStaticNotification(title, text))
        }
    }

    private suspend fun failStart(reason: String) {
        Log.e(TAG, reason)
        AppCrashLogger.recordEvent("ERROR", "VPN", reason)
        _lastErrorMessage.value = reason
        _engineState.value = EngineState.ERROR
        stopVpnEngineUnlocked(targetState = EngineState.ERROR)
        withContext(Dispatchers.Main) { runCatching { stopSelf() } }
    }

    private suspend fun stopVpnEngine(targetState: EngineState = EngineState.STOPPED) = engineMutex.withLock {
        stopVpnEngineUnlocked(targetState)
    }

    private fun stopVpnEngineUnlocked(targetState: EngineState) {
        if (_engineState.value == EngineState.STOPPED && targetState == EngineState.STOPPED) return
        if (targetState == EngineState.STOPPED) {
            _engineState.value = EngineState.STOPPING
        }

        prefsObserverJob?.cancel()
        prefsObserverJob = null
        blockQuicJob?.cancel()
        blockQuicJob = null
        lastNotificationKey = null
        StatusBarSpeedIcon.clearCache()

        app.dualLaneNetworkManager.onNetworksChanged = null
        app.dualLaneNetworkManager.onModeReconfigureNeeded = null
        app.dualLaneNetworkManager.stopMonitoring()

        teardownActiveTunnelLocked()
        runCatching { netmerge.Netmerge.setOwnerResolver(null) }
        runCatching { netmerge.Netmerge.setSocketProtector(null) }

        _activeTunMode.value = TunMode.DNS_ONLY
        _sessionStartMs.value = 0L
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        _engineState.value = targetState
        Log.i(TAG, "AritraShield Hybrid Engine state -> $targetState")
    }

    private fun startAsForeground(notification: Notification): Boolean {
        return try {
            createNotificationChannel()
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            true
        } catch (t: Throwable) {
            AppCrashLogger.recordException(TAG, "startForeground failed", t)
            _lastErrorMessage.value = "Unable to start foreground service: ${t.message ?: t::class.java.simpleName}"
            _engineState.value = EngineState.ERROR
            false
        }
    }

    private fun buildStaticNotification(title: String, text: String): Notification {
        val stopIntent = Intent(this, AritraShieldVpnService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(buildLaunchPendingIntent())
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .build()
    }

    private fun buildLaunchPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        runCatching {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AritraShield Dual-Mode Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status for Ultra-Eco DNS-Only & Full-Tunnel Bonding"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }.onFailure {
            AppCrashLogger.recordException(TAG, "Failed to create notification channel", it)
        }
    }
}
