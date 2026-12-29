package com.aritrashield.app.engine

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.aritrashield.app.network.IpPacketParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * **Mode A — Zero-Copy DNS-Only TUN Engine (`10.0.0.53/32`).**
 *
 * When only DNS AdBlocking + Shizuku OS-level Firewall are needed (idle, screen off,
 * single network, or healthy uncongested Wi-Fi), `VpnService.Builder` routes ONLY
 * `10.0.0.53/32` into the TUN fd instead of `0.0.0.0/0`.
 *
 * - 100% of YouTube, Chrome, social media, and download packets bypass userspace completely
 *   at native Linux kernel speed (**0.0% proxy CPU drain**).
 * - Single dedicated blocking reader thread sleeps inside `FileInputStream.read()` at exact
 *   0% CPU in kernel space until a tiny UDP/53 DNS packet arrives.
 * - Zero `WakeLock`s, zero repeating timers, zero polling loops, zero GC churn on data traffic.
 */
class DnsOnlyTunnelEngine(
    private val vpnService: VpnService,
    private val tunFd: ParcelFileDescriptor,
    private val dnsFilterEngine: DnsFilterEngine,
    private val dualLaneManager: DualLaneNetworkManager,
    private val mtu: Int = 1500
) {
    companion object {
        private const val TAG = "DnsOnlyTunnelEngine"
        const val VIRTUAL_DNS_IP = "10.0.0.53"
        const val TUN_CLIENT_IP = "10.0.0.2"
        private const val DNS_PORT = 53
    }

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(8))
    private val writeLock = Any()

    private val inputStream = FileInputStream(tunFd.fileDescriptor)
    private val outputStream = FileOutputStream(tunFd.fileDescriptor)
    private var readerThread: Thread? = null

    // Lock-free atomic counter for diagnostics (never emits StateFlow on packet events).
    val queriesHandled = AtomicLong(0L)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        readerThread = Thread(::readLoop, "aritrashield-dns-only").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "Started Zero-Copy DNS-Only TUN engine (route $VIRTUAL_DNS_IP/32 only)")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { inputStream.close() }
        runCatching { outputStream.close() }
        readerThread?.interrupt()
        readerThread = null
        scope.cancel()
        Log.i(TAG, "Stopped Zero-Copy DNS-Only TUN engine (handled=${queriesHandled.get()} queries)")
    }

    private fun readLoop() {
        // Single reusable read buffer owned solely by the blocking kernel reader thread.
        val readBuf = ByteArray(maxOf(mtu, 2048))
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val len = try {
                inputStream.read(readBuf)
            } catch (_: IOException) {
                break
            }
            if (len <= 0) continue

            val parsed = IpPacketParser.parse(readBuf, len) ?: continue
            // Only UDP/53 queries reach this TUN in Mode A.
            if (!parsed.isUdp || parsed.dstPort != DNS_PORT || parsed.payloadLength <= 0) continue

            queriesHandled.incrementAndGet()
            val queryPayload = readBuf.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLength)
            val ipVersion = parsed.ipVersion
            val srcIp = parsed.srcAddress
            val dstIp = parsed.dstAddress
            val srcPort = parsed.srcPort
            val dstPort = parsed.dstPort

            scope.launch {
                val dnsResp = try {
                    dnsFilterEngine.resolve(
                        queryPayload = queryPayload,
                        vpnService = vpnService,
                        dualLaneManager = dualLaneManager,
                        suppressIpv6 = false
                    )
                } catch (_: Exception) {
                    return@launch
                }

                if (!running.get()) return@launch
                val replyPacket = IpPacketParser.buildUdpPacket(
                    ipVersion = ipVersion,
                    srcIp = dstIp,
                    dstIp = srcIp,
                    srcPort = dstPort,
                    dstPort = srcPort,
                    payload = dnsResp
                )
                synchronized(writeLock) {
                    runCatching { outputStream.write(replyPacket) }
                }
            }
        }
    }
}
