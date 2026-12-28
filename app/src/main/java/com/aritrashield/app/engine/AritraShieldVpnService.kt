package com.aritrashield.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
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
import java.io.File
import java.util.Locale

/**
 * Unified foreground [VpnService] for AritraShield v2.1+.
 *
 * Uses a full-tunnel IPv4 VPN (`0.0.0.0/0`) backed by the native `hev-socks5-tunnel`
 * (lwIP userspace TCP/IP + UDP) feeding an in-process [LocalSocksServer].
 *
 * Every outbound connection is protected and bound directly to either Wi-Fi or Mobile Data
 * by [DualLaneNetworkManager], while all DNS (UDP & TCP port 53) is handled asynchronously
 * by [DnsFilterEngine] with fast AAAA suppression so traffic stays bonded over IPv4/CLAT.
 */
class AritraShieldVpnService : VpnService() {

    companion object {
        private const val TAG = "AritraShieldVpnService"
        const val ACTION_START = "com.aritrashield.app.action.START_VPN"
        const val ACTION_STOP = "com.aritrashield.app.action.STOP_VPN"

        private const val CHANNEL_ID = "aritrashield_vpn_channel"
        private const val NOTIFICATION_ID = 2001

        private const val TUN_ADDRESS = "10.111.222.1"
        private const val TUN_DNS_SERVER = "10.111.222.2"
        private const val TUN_MTU = 8500

        private val _engineState = MutableStateFlow(EngineState.STOPPED)
        val engineState: StateFlow<EngineState> = _engineState.asStateFlow()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunInterface: ParcelFileDescriptor? = null
    private var socksServer: LocalSocksServer? = null
    private var notificationJob: Job? = null

    private val app: AritraShieldApp
        get() = application as AritraShieldApp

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
        startAsForeground(buildNotification(combinedMbps = 0.0, blockedAds = 0L))

        // Start lane monitoring first so underlying networks are known as soon as the tunnel comes up
        app.dualLaneNetworkManager.onLanesChanged = { networks ->
            runCatching { setUnderlyingNetworks(networks) }
        }
        app.dualLaneNetworkManager.startMonitoring()

        val server = LocalSocksServer(
            vpnService = this,
            dualLaneManager = app.dualLaneNetworkManager,
            dnsFilterEngine = app.dnsFilterEngine,
            virtualDnsIp = TUN_DNS_SERVER
        )
        val socksPort = runCatching { server.start() }.getOrElse { ex ->
            Log.e(TAG, "Failed to start local SOCKS5 server", ex)
            app.dualLaneNetworkManager.onLanesChanged = null
            app.dualLaneNetworkManager.stopMonitoring()
            _engineState.value = EngineState.ERROR
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        socksServer = server

        val descriptor = runCatching {
            Builder()
                .setSession("AritraShield Dual-Lane Engine")
                .setMtu(TUN_MTU)
                .addAddress(TUN_ADDRESS, 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(TUN_DNS_SERVER)
                .setBlocking(true)
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setMetered(false)
                    }
                    runCatching { addDisallowedApplication(packageName) }
                    app.dualLaneNetworkManager.getUnderlyingNetworksArray()?.let {
                        runCatching { setUnderlyingNetworks(it) }
                    }
                }
                .establish()
        }.onFailure {
            Log.e(TAG, "Failed to establish TUN interface", it)
        }.getOrNull()

        if (descriptor == null) {
            Log.e(TAG, "TUN descriptor returned null; stopping service")
            socksServer?.stop()
            socksServer = null
            app.dualLaneNetworkManager.onLanesChanged = null
            app.dualLaneNetworkManager.stopMonitoring()
            _engineState.value = EngineState.ERROR
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        tunInterface = descriptor

        val configFile = writeHevConfig(socksPort)
        val started = runCatching {
            TProxyService.TProxyStartService(configFile.absolutePath, descriptor.fd)
        }.onFailure {
            Log.e(TAG, "TProxyStartService threw exception", it)
        }.getOrDefault(false)

        if (!started) {
            Log.e(TAG, "TProxyStartService returned false; aborting")
            runCatching { descriptor.close() }
            tunInterface = null
            socksServer?.stop()
            socksServer = null
            app.dualLaneNetworkManager.onLanesChanged = null
            app.dualLaneNetworkManager.stopMonitoring()
            _engineState.value = EngineState.ERROR
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        serviceScope.launch {
            app.dnsFilterEngine.loadCachedBlocklists()
        }

        _engineState.value = EngineState.RUNNING
        startNotificationUpdater()
        Log.i(TAG, "AritraShield Dual-Lane Engine started (SOCKS5 127.0.0.1:$socksPort, MTU $TUN_MTU)")
    }

    private fun stopVpnEngine() {
        if (_engineState.value == EngineState.STOPPED) return
        _engineState.value = EngineState.STOPPING

        notificationJob?.cancel()
        notificationJob = null

        // Stop native tunnel BEFORE closing tunInterface (hev does not close external fd)
        runCatching {
            if (TProxyService.TProxyIsRunning()) {
                TProxyService.TProxyStopService()
            }
        }.onFailure {
            Log.w(TAG, "Error stopping TProxyService: ${it.message}")
        }

        runCatching { tunInterface?.close() }
        tunInterface = null

        runCatching { socksServer?.stop() }
        socksServer = null

        app.dualLaneNetworkManager.onLanesChanged = null
        app.dualLaneNetworkManager.stopMonitoring()
        stopForeground(STOP_FOREGROUND_REMOVE)
        _engineState.value = EngineState.STOPPED
        Log.i(TAG, "AritraShield Dual-Lane Engine stopped")
    }

    private fun writeHevConfig(socksPort: Int): File {
        val configFile = File(cacheDir, "hev-tunnel.yml")
        val yaml = """
            tunnel:
              name: tun0
              mtu: $TUN_MTU
              multi-queue: false
              ipv4: $TUN_ADDRESS
              icmp: 'off'
            socks5:
              port: $socksPort
              address: 127.0.0.1
              udp: 'udp'
            misc:
              task-stack-size: 86016
              tcp-buffer-size: 65536
              connect-timeout: 5000
              read-write-timeout: 60000
              log-level: warn
        """.trimIndent()
        configFile.writeText(yaml)
        return configFile
    }

    private fun startNotificationUpdater() {
        notificationJob?.cancel()
        val manager = getSystemService(NotificationManager::class.java)
        notificationJob = serviceScope.launch {
            while (isActive && _engineState.value == EngineState.RUNNING) {
                val speed = app.dualLaneNetworkManager.speedMetrics.value.combinedMbps
                val blocked = app.dnsFilterEngine.getSessionBlockedCount()
                manager?.notify(NOTIFICATION_ID, buildNotification(speed, blocked))
                delay(1500)
            }
        }
    }

    private fun startAsForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(combinedMbps: Double, blockedAds: Long): Notification {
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

        val speedText = String.format(Locale.US, "%.1f Mbps", combinedMbps)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("AritraShield Active · $speedText")
            .setContentText("Ads blocked: $blockedAds · Dual-Lane & DNS Protection running")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AritraShield Unified Engine",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status for Dual-Lane Speed Booster and DNS AdBlocker"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }
}
