package com.aritrashield.app.network

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Diagnostic speed test runner comparing single-interface throughput (Wi-Fi alone,
 * Cellular alone) against concurrent dual-link downloads (Combined mode).
 *
 * Every probe socket is explicitly bound via `network.bindSocket(socket)` prior to `connect()`.
 */
class DualSpeedTestRunner(
    private val networkManager: DualNetworkManager
) {
    companion object {
        private const val TEST_HOST = "speed.cloudflare.com"
        private const val TEST_PORT = 443
        private const val CHUNK_BYTES = 2_000_000
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val READ_TIMEOUT_MS = 6_000
        private const val STREAMS_PER_LINK = 2
    }

    suspend fun runComparisonTest(
        onProgress: (SpeedTestResult) -> Unit
    ): SpeedTestResult = withContext(Dispatchers.IO) {
        val wifiNet = networkManager.getWifiNetwork()
        val cellNet = networkManager.getCellularNetwork()

        if (wifiNet == null && cellNet == null) {
            return@withContext SpeedTestResult(
                phase = SpeedTestPhase.ERROR,
                errorMessage = "No active Wi-Fi or Mobile Data network available. Connect VPN or enable networks first.",
                timestampMs = System.currentTimeMillis()
            ).also(onProgress)
        }

        var result = SpeedTestResult(phase = SpeedTestPhase.TESTING_WIFI, progress = 0.1f)
        onProgress(result)

        val wifiMbps = if (wifiNet != null) {
            measureBoundDownloadMbps(List(STREAMS_PER_LINK) { wifiNet })
        } else {
            0.0
        }

        result = result.copy(
            phase = SpeedTestPhase.TESTING_CELLULAR,
            progress = 0.42f,
            wifiOnlyMbps = wifiMbps
        )
        onProgress(result)

        val cellMbps = if (cellNet != null) {
            measureBoundDownloadMbps(List(STREAMS_PER_LINK) { cellNet })
        } else {
            0.0
        }

        result = result.copy(
            phase = SpeedTestPhase.TESTING_COMBINED,
            progress = 0.72f,
            cellularOnlyMbps = cellMbps
        )
        onProgress(result)

        val combinedTargets = buildList {
            if (wifiNet != null) repeat(STREAMS_PER_LINK) { add(wifiNet) }
            if (cellNet != null) repeat(STREAMS_PER_LINK) { add(cellNet) }
        }
        val combinedMbps = measureBoundDownloadMbps(combinedTargets)

        val finalResult = result.copy(
            phase = SpeedTestPhase.COMPLETED,
            progress = 1f,
            combinedMbps = combinedMbps,
            timestampMs = System.currentTimeMillis()
        )
        onProgress(finalResult)
        finalResult
    }

    private suspend fun measureBoundDownloadMbps(targets: List<Network>): Double = coroutineScope {
        if (targets.isEmpty()) return@coroutineScope 0.0
        val totalBytes = AtomicLong(0L)
        val startNs = System.nanoTime()

        targets.map { net ->
            async(Dispatchers.IO) {
                downloadChunkOverNetwork(net, totalBytes)
            }
        }.awaitAll()

        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
        val mbps = (totalBytes.get() * 8.0) / (elapsedSec * 1_000_000.0)
        kotlin.math.round(mbps * 10.0) / 10.0
    }

    private fun downloadChunkOverNetwork(network: Network, totalBytes: AtomicLong) {
        val rawSocket = Socket()
        var sslSocket: SSLSocket? = null
        try {
            network.bindSocket(rawSocket)
            rawSocket.tcpNoDelay = true
            rawSocket.connect(InetSocketAddress(TEST_HOST, TEST_PORT), CONNECT_TIMEOUT_MS)
            rawSocket.soTimeout = READ_TIMEOUT_MS

            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val wrapped = factory.createSocket(rawSocket, TEST_HOST, TEST_PORT, true) as SSLSocket
            sslSocket = wrapped
            wrapped.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(TEST_HOST, wrapped.session)) {
                throw SSLHandshakeException("TLS hostname verification failed for $TEST_HOST")
            }

            val req = "GET /__down?bytes=$CHUNK_BYTES HTTP/1.1\r\n" +
                "Host: $TEST_HOST\r\n" +
                "Connection: close\r\n\r\n"
            wrapped.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
            wrapped.getOutputStream().flush()

            val input: InputStream = wrapped.getInputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                totalBytes.addAndGet(read.toLong())
            }
        } catch (_: Exception) {
            // Individual stream failure should not abort remaining concurrent streams.
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket.close() }
        }
    }
}
