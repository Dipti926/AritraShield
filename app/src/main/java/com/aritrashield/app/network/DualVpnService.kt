package com.aritrashield.app.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.aritrashield.app.MainActivity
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetAddress

/**
 * Persistent foreground [VpnService] powering the Dual-Network Load Balancer.
 *
 * - Configures a dual-stack local TUN interface (`10.0.0.2/32`, `fd00::2/128`), MTU 1500,
 *   routes `0.0.0.0/0` and `::/0`.
 * - Calls `addDisallowedApplication(packageName)` to prevent routing loops and applies
 *   user-selected [AppRoutingPolicy.BYPASS] apps.
 * - Runs [TunPacketForwarder] over the TUN fd, binding every outbound TCP/UDP socket
 *   to Wi-Fi or Cellular via [DualNetworkManager].
 * - Displays a live foreground notification (Android 14+ `specialUse`) showing active
 *   interfaces and combined download/upload speeds.
 * - Cleanly unregisters NetworkCallbacks, closes all sockets and the [ParcelFileDescriptor],
 *   and stops foreground state on toggle-off, `onRevoke()`, or `onDestroy()`.
 */
class DualVpnService : VpnService() {

    companion object {
        private const val TAG = "DualVpnService"
        const val ACTION_START = "com.aritrashield.app.network.ACTION_START_DUAL_VPN"
        const val ACTION_STOP = "com.aritrashield.app.network.ACTION_STOP_DUAL_VPN"
        const val ACTION_UPDATE_MODE = "com.aritrashield.app.network.ACTION_UPDATE_MODE"
        const val ACTION_UPDATE_WEIGHT = "com.aritrashield.app.network.ACTION_UPDATE_WEIGHT"

        const val EXTRA_ROUTING_MODE = "extra_routing_mode"
        const val EXTRA_WIFI_WEIGHT = "extra_wifi_weight"

        private const val TUN_IPV4 = "10.0.0.2"
        private const val TUN_IPV6 = "fd00::2"
        // 1400 avoids packet fragmentation & MTU black holes across cellular 464XLAT/CLAT and PPPoE Wi-Fi.
        private const val TUN_MTU = 1400

        private const val CHANNEL_ID = "dual_network_lb_channel"
        private const val NOTIFICATION_ID = 3042

        @Volatile
        private var sharedNetworkManager: DualNetworkManager? = null

        @Volatile
        private var sharedAppRoutingRepo: AppRoutingRepository? = null

        private val _serviceRunning = MutableStateFlow(false)
        val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

        private val _activeState = MutableStateFlow(DualNetworkState())
        val activeState: StateFlow<DualNetworkState> = _activeState.asStateFlow()

        fun getOrCreateNetworkManager(context: Context): DualNetworkManager {
            return sharedNetworkManager ?: synchronized(this) {
                sharedNetworkManager ?: DualNetworkManager(context.applicationContext).also {
                    sharedNetworkManager = it
                }
            }
        }

        fun getOrCreateAppRoutingRepository(context: Context): AppRoutingRepository {
            return sharedAppRoutingRepo ?: synchronized(this) {
                sharedAppRoutingRepo ?: AppRoutingRepository(context.applicationContext).also {
                    sharedAppRoutingRepo = it
                }
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, DualVpnService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, DualVpnService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    private lateinit var networkManager: DualNetworkManager
    private lateinit var appRoutingRepo: AppRoutingRepository

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null
    @Volatile
    private var packetForwarder: TunPacketForwarder? = null

    private var stateRelayJob: Job? = null
    private var notificationJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        networkManager = getOrCreateNetworkManager(this)
        appRoutingRepo = getOrCreateAppRoutingRepository(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    stopTunnel()
                    withContext(Dispatchers.Main) { stopSelf() }
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE_MODE -> {
                val modeName = intent.getStringExtra(EXTRA_ROUTING_MODE)
                modeName?.let { name ->
                    runCatching { RoutingMode.valueOf(name) }.getOrNull()?.let { mode ->
                        networkManager.setRoutingMode(mode)
                    }
                }
                return START_STICKY
            }
            ACTION_UPDATE_WEIGHT -> {
                val weight = intent.getIntExtra(EXTRA_WIFI_WEIGHT, 70)
                networkManager.setManualWifiWeight(weight)
                return START_STICKY
            }
            ACTION_START, null -> {
                if (!startForegroundSafe(buildNotification(DualNetworkState(isStarting = true)))) {
                    runCatching { stopSelf() }
                    return START_NOT_STICKY
                }
                serviceScope.launch { startTunnel() }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "DualVpnService revoked by system")
        serviceScope.launch {
            stopTunnel()
            withContext(Dispatchers.Main) { stopSelf() }
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        // Perform non-blocking teardown cleanly so main thread never ANRs.
        stateRelayJob?.cancel()
        notificationJob?.cancel()
        val oldForwarder = packetForwarder
        val oldTun = tunInterface
        packetForwarder = null
        tunInterface = null
        networkManager.onUnderlyingNetworksChanged = null
        networkManager.stop()
        networkManager.setServiceRunning(running = false)
        _serviceRunning.value = false
        _activeState.value = networkManager.state.value

        Thread({
            runCatching { oldForwarder?.stop() }
            runCatching { oldTun?.close() }
        }, "dual-vpn-teardown").apply {
            isDaemon = true
            start()
        }

        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun startTunnel() = lifecycleMutex.withLock {
        if (tunInterface != null) return@withLock

        if (VpnService.prepare(this@DualVpnService) != null) {
            networkManager.setServiceRunning(
                running = false,
                error = "VPN permission not granted."
            )
            _activeState.value = networkManager.state.value
            withContext(Dispatchers.Main) { stopSelf() }
            return@withLock
        }

        networkManager.setServiceRunning(running = false, starting = true)
        networkManager.socketProtector = { sock -> runCatching { protect(sock) }.getOrDefault(false) }
        networkManager.onUnderlyingNetworksChanged = { networks ->
            runCatching { setUnderlyingNetworks(networks) }
        }
        networkManager.start()

        val bypassedPackages = appRoutingRepo.getBypassedPackages()
        val builder = try {
            Builder()
                .setSession("AritraShield Dual-Network Load Balancer")
                .setMtu(TUN_MTU)
                .addAddress(TUN_IPV4, 32)
                .addRoute("0.0.0.0", 0)
                .addAddress(TUN_IPV6, 128)
                .addRoute("::", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .addDnsServer("2606:4700:4700::1111")
                .addDisallowedApplication(packageName)
                .setConfigureIntent(buildLaunchPendingIntent())
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to configure VPN Builder", t)
            networkManager.socketProtector = null
            networkManager.stop()
            networkManager.setServiceRunning(running = false, error = t.message)
            _activeState.value = networkManager.state.value
            withContext(Dispatchers.Main) { stopSelf() }
            return@withLock
        }

        for (pkg in bypassedPackages) {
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
                builder.excludeRoute(IpPrefix(InetAddress.getByName("ff00::"), 8))
            }
        }

        networkManager.getUnderlyingNetworks()?.let { nets ->
            runCatching { builder.setUnderlyingNetworks(nets) }
        }

        val pfd = try {
            builder.establish()
        } catch (t: Throwable) {
            Log.e(TAG, "builder.establish() failed", t)
            networkManager.socketProtector = null
            networkManager.stop()
            networkManager.setServiceRunning(running = false, error = t.message)
            _activeState.value = networkManager.state.value
            withContext(Dispatchers.Main) { stopSelf() }
            return@withLock
        }

        if (pfd == null) {
            networkManager.socketProtector = null
            networkManager.stop()
            networkManager.setServiceRunning(
                running = false,
                error = "Could not establish TUN interface (another VPN may be active)."
            )
            _activeState.value = networkManager.state.value
            withContext(Dispatchers.Main) { stopSelf() }
            return@withLock
        }

        tunInterface = pfd
        val forwarder = TunPacketForwarder(
            vpnService = this@DualVpnService,
            tunFd = pfd,
            networkManager = networkManager,
            appPolicyResolver = { uid -> appRoutingRepo.getPolicyForUid(uid) },
            mtu = TUN_MTU
        )
        packetForwarder = forwarder
        forwarder.start()

        val startedAt = System.currentTimeMillis()
        networkManager.setServiceRunning(running = true, starting = false, sessionStartMs = startedAt)
        _serviceRunning.value = true
        startStateRelayAndNotification()
        Log.i(TAG, "DualVpnService started (MTU=$TUN_MTU, bypassed=${bypassedPackages.size})")
    }

    private suspend fun stopTunnel() = lifecycleMutex.withLock {
        stateRelayJob?.cancel()
        stateRelayJob = null
        notificationJob?.cancel()
        notificationJob = null

        networkManager.socketProtector = null
        networkManager.onUnderlyingNetworksChanged = null
        packetForwarder?.stop()
        packetForwarder = null

        runCatching { tunInterface?.close() }
        tunInterface = null

        networkManager.stop()
        networkManager.setServiceRunning(running = false)
        _serviceRunning.value = false
        _activeState.value = networkManager.state.value
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        Log.i(TAG, "DualVpnService stopped cleanly")
    }

    private fun startStateRelayAndNotification() {
        stateRelayJob?.cancel()
        stateRelayJob = serviceScope.launch {
            networkManager.state.collect { state ->
                _activeState.value = state
            }
        }

        notificationJob?.cancel()
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationJob = serviceScope.launch {
            while (isActive && _serviceRunning.value) {
                val snapshot = networkManager.state.value
                runCatching {
                    notificationManager?.notify(NOTIFICATION_ID, buildNotification(snapshot))
                }
                delay(1_500L)
            }
        }
    }

    private fun startForegroundSafe(notification: Notification): Boolean {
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
            Log.e(TAG, "Failed to start foreground service", t)
            networkManager.setServiceRunning(running = false, error = t.message)
            false
        }
    }

    private fun buildNotification(state: DualNetworkState): Notification {
        val down = TelemetryFormat.formatSpeed(state.combinedDownloadBps)
        val up = TelemetryFormat.formatSpeed(state.combinedUploadBps)
        val wifiPart = "Wi-Fi: ${state.wifi.status.label} (${state.wifi.assignedWeightPercent}%)"
        val cellPart = "Mobile: ${state.cellular.status.label} (${state.cellular.assignedWeightPercent}%)"
        val title = if (state.isStarting) {
            "Dual-Network Load Balancer starting…"
        } else {
            "↓ $down  ↑ $up · ${state.routingMode.label}"
        }
        val text = "$wifiPart · $cellPart"

        val stopIntent = Intent(this, DualVpnService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this,
            10,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(buildLaunchPendingIntent())
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopPending)
            .build()
    }

    private fun buildLaunchPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        runCatching {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Dual-Network Load Balancer",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows live Wi-Fi and Mobile Data load balancing status and speeds"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }
}
