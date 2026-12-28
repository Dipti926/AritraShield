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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale

/**
 * Unified foreground [VpnService] for AritraShield Stage 2.
 *
 * Hosts both:
 * 1. [DualLaneNetworkManager] (Wi-Fi + Cellular bonding/aggregation & socket binding)
 * 2. [DnsFilterEngine] (local UDP:53 DNS interception, O(1) HashSet/Bloom ad-blocking)
 *
 * Shizuku continues to enforce per-app firewall policies independently, avoiding any
 * single-VPN conflict on Android.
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
        private const val TUN_MTU = 1500

        private val _engineState = MutableStateFlow(EngineState.STOPPED)
        val engineState: StateFlow<EngineState> = _engineState.asStateFlow()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunInterface: ParcelFileDescriptor? = null
    private var packetLoopJob: Job? = null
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

        val descriptor = runCatching {
            Builder()
                .setSession("AritraShield Unified Engine")
                .setMtu(TUN_MTU)
                .addAddress(TUN_ADDRESS, 24)
                .addDnsServer(TUN_DNS_SERVER)
                // Route only our virtual DNS server into the TUN interface so allowed TCP/UDP traffic
                // flows freely over native Wi-Fi/Cellular while all DNS queries pass through DnsFilterEngine.
                .addRoute(TUN_DNS_SERVER, 32)
                .setBlocking(true)
                .apply {
                    runCatching { addDisallowedApplication(packageName) }
                }
                .establish()
        }.onFailure {
            Log.e(TAG, "Failed to establish TUN interface", it)
        }.getOrNull()

        if (descriptor == null) {
            Log.e(TAG, "TUN descriptor returned null; stopping service")
            _engineState.value = EngineState.ERROR
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        tunInterface = descriptor
        app.dualLaneNetworkManager.startMonitoring()

        serviceScope.launch {
            app.dnsFilterEngine.loadCachedBlocklists()
        }

        _engineState.value = EngineState.RUNNING
        startPacketLoop(descriptor)
        startNotificationUpdater()
        Log.i(TAG, "AritraShield Unified Engine started")
    }

    private fun stopVpnEngine() {
        if (_engineState.value == EngineState.STOPPED) return
        _engineState.value = EngineState.STOPPING

        packetLoopJob?.cancel()
        packetLoopJob = null

        notificationJob?.cancel()
        notificationJob = null

        runCatching { tunInterface?.close() }
        tunInterface = null

        app.dualLaneNetworkManager.stopMonitoring()
        stopForeground(STOP_FOREGROUND_REMOVE)
        _engineState.value = EngineState.STOPPED
        Log.i(TAG, "AritraShield Unified Engine stopped")
    }

    private fun startPacketLoop(descriptor: ParcelFileDescriptor) {
        packetLoopJob?.cancel()
        packetLoopJob = serviceScope.launch {
            val input = FileInputStream(descriptor.fileDescriptor)
            val output = FileOutputStream(descriptor.fileDescriptor)
            val buffer = ByteArray(TUN_MTU)

            try {
                while (isActive && _engineState.value == EngineState.RUNNING) {
                    val readLen = input.read(buffer)
                    if (readLen <= 0) {
                        delay(10)
                        continue
                    }

                    val response = app.dnsFilterEngine.processTunPacket(
                        rawPacket = buffer,
                        length = readLen,
                        vpnService = this@AritraShieldVpnService,
                        dualLaneManager = app.dualLaneNetworkManager
                    )

                    if (response != null) {
                        synchronized(output) {
                            output.write(response)
                            output.flush()
                        }
                    }
                }
            } catch (ex: Exception) {
                if (isActive && _engineState.value == EngineState.RUNNING) {
                    Log.w(TAG, "TUN packet loop ended: ${ex.message}")
                }
            }
        }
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
