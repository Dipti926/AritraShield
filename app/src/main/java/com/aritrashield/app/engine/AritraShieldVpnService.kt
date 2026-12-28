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
 * Pure Dual-Lane Speed Booster foreground [VpnService] for AritraShield v2.2+.
 *
 * Uses a full-tunnel IPv4 VPN (`0.0.0.0/0`) backed by `hev-socks5-tunnel` and our
 * pass-through [LocalSocksServer] with real public DNS (`1.1.1.1`, `8.8.8.8`) and
 * zero DNS/DoT interception so websites, apps, and strict Private DNS (e.g. NextDNS)
 * work seamlessly while traffic is bonded across Wi-Fi and Mobile Data.
 */
class AritraShieldVpnService : VpnService() {

    companion object {
        private const val TAG = "AritraShieldVpnService"
        const val ACTION_START = "com.aritrashield.app.action.START_VPN"
        const val ACTION_STOP = "com.aritrashield.app.action.STOP_VPN"

        private const val CHANNEL_ID = "aritrashield_vpn_channel"
        private const val NOTIFICATION_ID = 2001

        private const val TUN_ADDRESS = "10.111.222.1"
        private const val HEV_GATEWAY_IPV4 = "198.18.0.1"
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
        startAsForeground(buildNotification(combinedMbps = 0.0))

        app.dualLaneNetworkManager.onLanesChanged = { networks ->
            runCatching { setUnderlyingNetworks(networks) }
        }
        app.dualLaneNetworkManager.startMonitoring()

        val server = LocalSocksServer(
            vpnService = this,
            dualLaneManager = app.dualLaneNetworkManager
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
                .addAddress(TUN_ADDRESS, 30)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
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

        _engineState.value = EngineState.RUNNING
        startNotificationUpdater()
        Log.i(TAG, "AritraShield Dual-Lane Engine started (SOCKS5 127.0.0.1:$socksPort, MTU $TUN_MTU)")
    }

    private fun stopVpnEngine() {
        if (_engineState.value == EngineState.STOPPED) return
        _engineState.value = EngineState.STOPPING

        notificationJob?.cancel()
        notificationJob = null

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
        val logFile = File(cacheDir, "hev-tunnel.log")
        val yaml = """
            tunnel:
              name: tun0
              mtu: $TUN_MTU
              multi-queue: false
              ipv4: $HEV_GATEWAY_IPV4
              icmp: 'off'
            socks5:
              port: $socksPort
              address: 127.0.0.1
              udp: 'udp'
            misc:
              task-stack-size: 86016
              tcp-buffer-size: 65536
              connect-timeout: 5000
              tcp-read-write-timeout: 300000
              udp-read-write-timeout: 60000
              log-file: '${logFile.absolutePath}'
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
                manager?.notify(NOTIFICATION_ID, buildNotification(speed))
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

    private fun buildNotification(combinedMbps: Double): Notification {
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
            .setContentText("Dual-Lane Wi-Fi + Mobile Data bonding running")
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
            "AritraShield Dual-Lane Engine",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status for Dual-Lane Wi-Fi + Mobile Data bonding"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }
}
