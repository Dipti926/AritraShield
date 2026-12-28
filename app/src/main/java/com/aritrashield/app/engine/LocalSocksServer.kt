package com.aritrashield.app.engine

import android.net.VpnService
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local in-process SOCKS5 server (no-auth, TCP CONNECT + UDP ASSOCIATE) paired with
 * `hev-socks5-tunnel`.
 *
 * Every outbound connection is protected via [VpnService.protect] and bound directly
 * to the Wi-Fi or Mobile Data [android.net.Network] chosen by [DualLaneNetworkManager].
 */
class LocalSocksServer(
    private val vpnService: VpnService,
    private val dualLaneManager: DualLaneNetworkManager,
    private val dnsFilterEngine: DnsFilterEngine,
    private val virtualDnsIp: String = "10.111.222.2"
) {
    companion object {
        private const val TAG = "LocalSocksServer"
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val UDP_IDLE_TIMEOUT_MS = 30_000
        private const val COPY_BUFFER_SIZE = 32 * 1024
        private const val DNS_PORT = 53
        private const val DOT_PORT = 853
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "aritrashield-socks").apply { isDaemon = true }
    }
    private val dnsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var port: Int = 0
        private set

    fun start(): Int {
        if (running.getAndSet(true)) return port
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 128)
        serverSocket = server
        port = server.localPort

        executor.execute {
            Log.i(TAG, "Local SOCKS5 server listening on 127.0.0.1:$port")
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                } catch (ex: Exception) {
                    if (running.get()) Log.w(TAG, "Accept error: ${ex.message}")
                    continue
                }
                executor.execute { handleClient(client) }
            }
            Log.i(TAG, "Local SOCKS5 server stopped")
        }
        return port
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        dnsScope.cancel()
        executor.shutdownNow()
    }

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), 8192))
            val output = client.getOutputStream()

            // SOCKS5 greeting
            val ver = input.readUnsignedByte()
            if (ver != 0x05) return
            val nMethods = input.readUnsignedByte()
            input.skipBytes(nMethods)
            output.write(byteArrayOf(0x05, 0x00)) // NO AUTH
            output.flush()

            // SOCKS5 request
            val reqVer = input.readUnsignedByte()
            if (reqVer != 0x05) return
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val atyp = input.readUnsignedByte()
            val targetHost = readAddress(input, atyp) ?: run {
                sendReply(output, 0x08) // Address type not supported
                return
            }
            val targetPort = input.readUnsignedShort()

            client.soTimeout = 0 // Long-lived tunnel

            when (cmd) {
                0x01 -> handleTcpConnect(client, input, output, targetHost, targetPort)
                0x03 -> handleUdpAssociate(client, input, output)
                else -> sendReply(output, 0x07) // Command not supported
            }
        } catch (_: EOFException) {
            // Client closed cleanly
        } catch (_: SocketException) {
            // Connection reset
        } catch (ex: Exception) {
            Log.d(TAG, "SOCKS5 client error: ${ex.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleTcpConnect(
        client: Socket,
        clientIn: DataInputStream,
        clientOut: OutputStream,
        targetHost: String,
        targetPort: Int
    ) {
        // Fast-reject Private DNS (DoT :853) probes to our virtual DNS IP so opportunistic mode falls back cleanly
        if (targetHost == virtualDnsIp && targetPort == DOT_PORT) {
            sendReply(clientOut, 0x05)
            return
        }
        if (targetHost == virtualDnsIp && targetPort != DNS_PORT) {
            sendReply(clientOut, 0x05)
            return
        }

        // Intercept TCP DNS queries locally
        if (targetPort == DNS_PORT) {
            sendReply(clientOut, 0x00)
            handleTcpDns(clientIn, clientOut)
            return
        }

        val candidates = dualLaneManager.selectLaneCandidates()
        var remoteSocket: Socket? = null
        var activeLane = LaneType.DEFAULT

        for (candidate in candidates) {
            val sock = Socket()
            try {
                vpnService.protect(sock)
                candidate.network?.bindSocket(sock)
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS)
                remoteSocket = sock
                activeLane = candidate.type
                dualLaneManager.recordLaneSuccess(activeLane)
                break
            } catch (ex: Exception) {
                runCatching { sock.close() }
                dualLaneManager.recordLaneFailure(candidate.type)
                Log.d(TAG, "TCP connect $targetHost:$targetPort via ${candidate.type} failed: ${ex.message}")
            }
        }

        if (remoteSocket == null) {
            sendReply(clientOut, 0x04) // Host unreachable
            return
        }

        dualLaneManager.recordConnectionStart(activeLane)
        try {
            sendReply(clientOut, 0x00)
            val remoteIn = remoteSocket.getInputStream()
            val remoteOut = remoteSocket.getOutputStream()

            val lane = activeLane
            val upFuture = executor.submit {
                pipeStream(
                    src = clientIn,
                    dst = remoteOut,
                    onBytes = { n -> dualLaneManager.recordBytes(lane, rxBytes = 0L, txBytes = n) }
                )
                runCatching { remoteSocket.shutdownOutput() }
            }

            pipeStream(
                src = remoteIn,
                dst = clientOut,
                onBytes = { n -> dualLaneManager.recordBytes(lane, rxBytes = n, txBytes = 0L) }
            )
            runCatching { client.shutdownOutput() }

            runCatching { upFuture.get() }
        } finally {
            dualLaneManager.recordConnectionEnd(activeLane)
            runCatching { remoteSocket.close() }
        }
    }

    private fun handleTcpDns(clientIn: DataInputStream, clientOut: OutputStream) {
        try {
            while (running.get()) {
                val queryLen = clientIn.readUnsignedShort()
                if (queryLen <= 0 || queryLen > 4096) break
                val query = ByteArray(queryLen)
                clientIn.readFully(query)

                val response = kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                    dnsFilterEngine.resolve(query, vpnService, dualLaneManager)
                }
                synchronized(clientOut) {
                    clientOut.write((response.size ushr 8) and 0xFF)
                    clientOut.write(response.size and 0xFF)
                    clientOut.write(response)
                    clientOut.flush()
                }
            }
        } catch (_: EOFException) {
            // Normal end of TCP DNS stream
        } catch (_: SocketException) {
            // Closed
        }
    }

    private fun handleUdpAssociate(
        controlSocket: Socket,
        controlIn: InputStream,
        controlOut: OutputStream
    ) {
        val relaySocket = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val relayPort = relaySocket.localPort
        val reply = byteArrayOf(
            0x05, 0x00, 0x00, 0x01,
            127, 0, 0, 1,
            ((relayPort ushr 8) and 0xFF).toByte(),
            (relayPort and 0xFF).toByte()
        )
        controlOut.write(reply)
        controlOut.flush()

        val associationAlive = AtomicBoolean(true)
        val upstreams = ConcurrentHashMap<String, UdpUpstream>()

        val relayTask = executor.submit {
            val buf = ByteArray(65_535)
            var lastClientAddr: InetSocketAddress? = null
            try {
                while (running.get() && associationAlive.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    relaySocket.receive(pkt)
                    val clientAddr = InetSocketAddress(pkt.address, pkt.port)
                    lastClientAddr = clientAddr

                    val parsed = parseSocksUdpHeader(pkt.data, pkt.length) ?: continue
                    val dstHost = parsed.host
                    val dstPort = parsed.port
                    val payload = parsed.payload

                    // Drop DoT/QUIC probes to virtual DNS
                    if (dstHost == virtualDnsIp && dstPort == DOT_PORT) continue

                    // Handle DNS asynchronously so slow queries never stall other datagrams
                    if (dstPort == DNS_PORT) {
                        val headerCopy = parsed.headerBytes
                        dnsScope.launch {
                            val dnsResp = dnsFilterEngine.resolve(payload, vpnService, dualLaneManager)
                            val outBytes = ByteArray(headerCopy.size + dnsResp.size)
                            System.arraycopy(headerCopy, 0, outBytes, 0, headerCopy.size)
                            System.arraycopy(dnsResp, 0, outBytes, headerCopy.size, dnsResp.size)
                            runCatching {
                                synchronized(relaySocket) {
                                    relaySocket.send(DatagramPacket(outBytes, outBytes.size, clientAddr))
                                }
                            }
                        }
                        continue
                    }

                    val key = "${clientAddr.port}|$dstHost|$dstPort"
                    val upstream = upstreams[key] ?: run {
                        val created = createUdpUpstream(
                            key = key,
                            dstHost = dstHost,
                            dstPort = dstPort,
                            clientAddr = clientAddr,
                            headerBytes = parsed.headerBytes,
                            relaySocket = relaySocket,
                            upstreams = upstreams,
                            alive = associationAlive
                        ) ?: return@run null
                        val existing = upstreams.putIfAbsent(key, created)
                        if (existing != null) {
                            runCatching { created.socket.close() }
                            existing
                        } else {
                            created
                        }
                    } ?: continue

                    runCatching {
                        upstream.socket.send(
                            DatagramPacket(payload, payload.size, upstream.remoteAddr)
                        )
                        dualLaneManager.recordBytes(upstream.lane, rxBytes = 0L, txBytes = payload.size.toLong())
                    }
                }
            } catch (_: SocketException) {
                // Relay closed
            } catch (ex: Exception) {
                if (associationAlive.get()) Log.d(TAG, "UDP relay error: ${ex.message}")
            } finally {
                lastClientAddr = null
            }
        }

        // Block until the control TCP connection closes
        try {
            val sink = ByteArray(64)
            while (running.get() && controlIn.read(sink) != -1) {
                // Keep alive
            }
        } catch (_: Exception) {
            // Control socket closed
        } finally {
            associationAlive.set(false)
            runCatching { relaySocket.close() }
            upstreams.values.forEach { runCatching { it.socket.close() } }
            upstreams.clear()
            relayTask.cancel(true)
        }
    }

    private data class UdpUpstream(
        val socket: DatagramSocket,
        val remoteAddr: InetSocketAddress,
        val lane: LaneType
    )

    private fun createUdpUpstream(
        key: String,
        dstHost: String,
        dstPort: Int,
        clientAddr: InetSocketAddress,
        headerBytes: ByteArray,
        relaySocket: DatagramSocket,
        upstreams: ConcurrentHashMap<String, UdpUpstream>,
        alive: AtomicBoolean
    ): UdpUpstream? {
        val candidate = dualLaneManager.selectLaneCandidates().firstOrNull() ?: return null
        val sock = DatagramSocket()
        return try {
            vpnService.protect(sock)
            candidate.network?.bindSocket(sock)
            sock.soTimeout = UDP_IDLE_TIMEOUT_MS
            val remoteAddr = InetSocketAddress(InetAddress.getByName(dstHost), dstPort)
            val lane = candidate.type
            val upstream = UdpUpstream(sock, remoteAddr, lane)

            executor.execute {
                val recvBuf = ByteArray(65_535)
                try {
                    while (running.get() && alive.get() && !sock.isClosed) {
                        val resp = DatagramPacket(recvBuf, recvBuf.size)
                        sock.receive(resp)
                        dualLaneManager.recordBytes(lane, rxBytes = resp.length.toLong(), txBytes = 0L)

                        val outBytes = ByteArray(headerBytes.size + resp.length)
                        System.arraycopy(headerBytes, 0, outBytes, 0, headerBytes.size)
                        System.arraycopy(resp.data, resp.offset, outBytes, headerBytes.size, resp.length)

                        synchronized(relaySocket) {
                            if (!relaySocket.isClosed) {
                                relaySocket.send(DatagramPacket(outBytes, outBytes.size, clientAddr))
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Idle timeout or closed
                } finally {
                    upstreams.remove(key, upstream)
                    runCatching { sock.close() }
                }
            }
            upstream
        } catch (ex: Exception) {
            runCatching { sock.close() }
            Log.d(TAG, "UDP upstream create failed for $dstHost:$dstPort: ${ex.message}")
            null
        }
    }

    private data class ParsedSocksUdp(
        val host: String,
        val port: Int,
        val headerBytes: ByteArray,
        val payload: ByteArray
    )

    private fun parseSocksUdpHeader(data: ByteArray, length: Int): ParsedSocksUdp? {
        if (length < 10) return null
        val frag = data[2].toInt() and 0xFF
        if (frag != 0) return null
        val atyp = data[3].toInt() and 0xFF
        var pos = 4
        val host = when (atyp) {
            0x01 -> {
                if (length < pos + 4 + 2) return null
                val ip = "${data[pos].toInt() and 0xFF}.${data[pos + 1].toInt() and 0xFF}.${data[pos + 2].toInt() and 0xFF}.${data[pos + 3].toInt() and 0xFF}"
                pos += 4
                ip
            }
            0x03 -> {
                if (length < pos + 1) return null
                val dLen = data[pos].toInt() and 0xFF
                pos++
                if (length < pos + dLen + 2) return null
                val domain = String(data, pos, dLen, Charsets.US_ASCII)
                pos += dLen
                domain
            }
            0x04 -> {
                if (length < pos + 16 + 2) return null
                val bytes = data.copyOfRange(pos, pos + 16)
                pos += 16
                InetAddress.getByAddress(bytes).hostAddress ?: return null
            }
            else -> return null
        }
        val port = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
        pos += 2
        val header = data.copyOfRange(0, pos)
        val payload = data.copyOfRange(pos, length)
        return ParsedSocksUdp(host, port, header, payload)
    }

    private fun readAddress(input: DataInputStream, atyp: Int): String? {
        return when (atyp) {
            0x01 -> {
                val b = ByteArray(4)
                input.readFully(b)
                "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}.${b[3].toInt() and 0xFF}"
            }
            0x03 -> {
                val len = input.readUnsignedByte()
                val b = ByteArray(len)
                input.readFully(b)
                String(b, Charsets.US_ASCII)
            }
            0x04 -> {
                val b = ByteArray(16)
                input.readFully(b)
                InetAddress.getByAddress(b).hostAddress
            }
            else -> null
        }
    }

    private fun sendReply(output: OutputStream, rep: Int) {
        val reply = byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        output.write(reply)
        output.flush()
    }

    private fun pipeStream(src: InputStream, dst: OutputStream, onBytes: (Long) -> Unit) {
        val buf = ByteArray(COPY_BUFFER_SIZE)
        try {
            while (true) {
                val read = src.read(buf)
                if (read <= 0) break
                dst.write(buf, 0, read)
                dst.flush()
                onBytes(read.toLong())
            }
        } catch (_: Exception) {
            // Stream closed or reset
        }
    }
}
