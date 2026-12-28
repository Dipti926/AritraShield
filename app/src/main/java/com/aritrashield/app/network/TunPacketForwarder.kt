package com.aritrashield.app.network

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Pure-Kotlin user-space IPv4/IPv6 TCP and UDP packet forwarder for [DualVpnService].
 *
 * Reads raw IP packets from the TUN [ParcelFileDescriptor], parses IPv4/IPv6 headers,
 * selects the outbound interface (Wi-Fi or Cellular) using [DualNetworkManager] and per-app
 * [AppRoutingPolicy], explicitly calls [VpnService.protect] and `network.bindSocket()`
 * before every `connect()`/`send()`, and writes crafted response packets back to the TUN fd.
 */
class TunPacketForwarder(
    private val vpnService: VpnService,
    private val tunFd: ParcelFileDescriptor,
    private val networkManager: DualNetworkManager,
    private val appPolicyResolver: (uid: Int) -> AppRoutingPolicy,
    private val mtu: Int = 1500
) {
    companion object {
        private const val TAG = "TunPacketForwarder"
        private const val UDP_IDLE_TIMEOUT_MS = 60_000L
        private const val TCP_IDLE_TIMEOUT_MS = 120_000L
        private const val SWEEP_INTERVAL_MS = 15_000L
        private const val TCP_CONNECT_TIMEOUT_MS = 8_000
        private const val UDP_SO_TIMEOUT_MS = 2_000
        private const val TCP_SO_TIMEOUT_MS = 2_000
        private const val MAX_TCP_PAYLOAD_IPV4 = 1400
        private const val MAX_TCP_PAYLOAD_IPV6 = 1380
    }

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunWriteLock = Any()

    private val inputStream = FileInputStream(tunFd.fileDescriptor)
    private val outputStream = FileOutputStream(tunFd.fileDescriptor)

    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpSession>()
    private val udpSessions = ConcurrentHashMap<FlowKey, UdpSession>()

    private var readerJob: Job? = null
    private var reaperJob: Job? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        readerJob = scope.launch { readLoop() }
        reaperJob = scope.launch { reapIdleSessionsLoop() }
        Log.i(TAG, "Started user-space TUN packet forwarder (MTU=$mtu)")
    }

    /**
     * Stops reading, closes all active TCP/UDP sockets, and releases resources cleanly.
     */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        readerJob?.cancel()
        reaperJob?.cancel()

        tcpSessions.values.forEach { it.close() }
        tcpSessions.clear()

        udpSessions.values.forEach { it.close() }
        udpSessions.clear()

        runCatching { inputStream.close() }
        runCatching { outputStream.close() }
        scope.cancel()
        Log.i(TAG, "Stopped user-space TUN packet forwarder")
    }

    private fun readLoop() {
        val buffer = ByteArray(maxOf(mtu, 4096))
        while (running.get() && scope.isActive) {
            val length = try {
                inputStream.read(buffer)
            } catch (e: IOException) {
                if (running.get()) Log.w(TAG, "TUN read failed: ${e.message}")
                break
            }
            if (length <= 0) continue

            val parsed = IpPacketParser.parse(buffer, length) ?: continue
            val payloadCopy = if (parsed.payloadLength > 0) {
                buffer.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLength)
            } else {
                IpPacketParser.EMPTY_BYTES
            }

            when {
                parsed.isUdp -> handleUdpPacket(parsed, payloadCopy)
                parsed.isTcp -> handleTcpPacket(parsed, payloadCopy)
            }
        }
    }

    private fun writeToTun(packet: ByteArray) {
        if (!running.get()) return
        synchronized(tunWriteLock) {
            runCatching {
                outputStream.write(packet)
            }.onFailure {
                if (running.get()) Log.w(TAG, "TUN write failed: ${it.message}")
            }
        }
    }

    private fun resolvePolicyForFlow(packet: ParsedPacket): AppRoutingPolicy {
        val src = InetSocketAddress(packet.srcInetAddress(), packet.srcPort)
        val dst = InetSocketAddress(packet.dstInetAddress(), packet.dstPort)
        val uid = networkManager.resolveOwnerUid(packet.protocol, src, dst)
        return if (uid >= 0) appPolicyResolver(uid) else AppRoutingPolicy.COMBINED
    }

    // -------------------------------------------------------------------------
    // UDP Forwarding
    // -------------------------------------------------------------------------

    private fun handleUdpPacket(packet: ParsedPacket, payload: ByteArray) {
        val key = packet.flowKey
        val existing = udpSessions[key]
        if (existing != null) {
            existing.lastActiveMs.set(System.currentTimeMillis())
            scope.launch { existing.send(payload) }
            return
        }

        val policy = resolvePolicyForFlow(packet)
        val selected = networkManager.selectOutboundLink(policy) ?: return
        val (linkType, network) = selected

        val socket = try {
            DatagramSocket().also { sock ->
                networkManager.bindAndProtectDatagramSocket(vpnService, sock, network)
                sock.soTimeout = UDP_SO_TIMEOUT_MS
            }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to create/bind UDP socket on $linkType: ${e.message}")
            return
        }

        val session = UdpSession(
            key = key,
            ipVersion = packet.ipVersion,
            clientIp = packet.srcAddress.copyOf(),
            clientPort = packet.srcPort,
            remoteIp = packet.dstAddress.copyOf(),
            remotePort = packet.dstPort,
            linkType = linkType,
            socket = socket
        )

        if (udpSessions.putIfAbsent(key, session) != null) {
            runCatching { socket.close() }
            udpSessions[key]?.sendAsync(payload)
            return
        }

        networkManager.incrementActiveFlow(linkType)
        scope.launch {
            session.send(payload)
            session.receiveLoop()
        }
    }

    private inner class UdpSession(
        val key: FlowKey,
        val ipVersion: Int,
        val clientIp: ByteArray,
        val clientPort: Int,
        val remoteIp: ByteArray,
        val remotePort: Int,
        val linkType: LinkType,
        val socket: DatagramSocket
    ) {
        private val closed = AtomicBoolean(false)
        val lastActiveMs = AtomicLong(System.currentTimeMillis())
        private val remoteInet = java.net.InetAddress.getByAddress(remoteIp)

        fun sendAsync(payload: ByteArray) {
            scope.launch { send(payload) }
        }

        fun send(payload: ByteArray) {
            if (closed.get()) return
            try {
                val dp = DatagramPacket(payload, payload.size, remoteInet, remotePort)
                socket.send(dp)
                lastActiveMs.set(System.currentTimeMillis())
                networkManager.recordBytes(linkType, txBytes = payload.size.toLong())
            } catch (_: IOException) {
                close()
            }
        }

        fun receiveLoop() {
            val recvBuf = ByteArray(2048)
            val dp = DatagramPacket(recvBuf, recvBuf.size)
            while (running.get() && !closed.get()) {
                try {
                    socket.receive(dp)
                    val len = dp.length
                    if (len > 0) {
                        lastActiveMs.set(System.currentTimeMillis())
                        networkManager.recordBytes(linkType, rxBytes = len.toLong())
                        val responsePacket = IpPacketParser.buildUdpPacket(
                            ipVersion = ipVersion,
                            srcIp = remoteIp,
                            dstIp = clientIp,
                            srcPort = remotePort,
                            dstPort = clientPort,
                            payload = recvBuf,
                            payloadOffset = 0,
                            payloadLength = len
                        )
                        writeToTun(responsePacket)
                    }
                } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActiveMs.get() > UDP_IDLE_TIMEOUT_MS) {
                        break
                    }
                } catch (_: IOException) {
                    break
                }
            }
            close()
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            udpSessions.remove(key, this)
            networkManager.decrementActiveFlow(linkType)
            runCatching { socket.close() }
        }
    }

    // -------------------------------------------------------------------------
    // TCP Forwarding (user-space state machine bridged to protected/bound Socket)
    // -------------------------------------------------------------------------

    private fun handleTcpPacket(packet: ParsedPacket, payload: ByteArray) {
        val key = packet.flowKey

        if (packet.isRst) {
            tcpSessions.remove(key)?.close()
            return
        }

        val existing = tcpSessions[key]
        if (existing == null) {
            // Only open a new TCP session on initial SYN (not SYN-ACK).
            if (packet.isSyn && !packet.isAck) {
                startTcpSession(packet)
            }
            return
        }

        existing.lastActiveMs.set(System.currentTimeMillis())
        existing.handleClientPacket(packet, payload)
    }

    private fun startTcpSession(synPacket: ParsedPacket) {
        val key = synPacket.flowKey
        val policy = resolvePolicyForFlow(synPacket)
        val selected = networkManager.selectOutboundLink(policy)
        if (selected == null) {
            sendTcpRst(synPacket)
            return
        }

        val (linkType, network) = selected
        val session = TcpSession(
            key = key,
            ipVersion = synPacket.ipVersion,
            clientIp = synPacket.srcAddress.copyOf(),
            clientPort = synPacket.srcPort,
            remoteIp = synPacket.dstAddress.copyOf(),
            remotePort = synPacket.dstPort,
            linkType = linkType,
            initialClientSeq = synPacket.tcpSeq
        )

        if (tcpSessions.putIfAbsent(key, session) != null) {
            return
        }

        networkManager.incrementActiveFlow(linkType)
        scope.launch {
            val socket = Socket()
            try {
                // Critical: protect() and bindSocket() MUST run before connect().
                networkManager.bindAndProtectSocket(vpnService, socket, network)
                socket.tcpNoDelay = true
                socket.soTimeout = TCP_SO_TIMEOUT_MS
                socket.connect(
                    InetSocketAddress(synPacket.dstInetAddress(), synPacket.dstPort),
                    TCP_CONNECT_TIMEOUT_MS
                )
                session.attachSocketAndRelay(socket)
            } catch (e: IOException) {
                Log.d(TAG, "TCP connect failed on $linkType ($key): ${e.message}")
                runCatching { socket.close() }
                session.sendRstAndClose()
            }
        }
    }

    private fun sendTcpRst(packet: ParsedPacket) {
        val rst = IpPacketParser.buildTcpPacket(
            ipVersion = packet.ipVersion,
            srcIp = packet.dstAddress,
            dstIp = packet.srcAddress,
            srcPort = packet.dstPort,
            dstPort = packet.srcPort,
            seqNum = packet.tcpAck,
            ackNum = (packet.tcpSeq + 1L) and 0xFFFFFFFFL,
            flags = IpPacketParser.TCP_FLAG_RST or IpPacketParser.TCP_FLAG_ACK,
            windowSize = 0
        )
        writeToTun(rst)
    }

    private inner class TcpSession(
        val key: FlowKey,
        val ipVersion: Int,
        val clientIp: ByteArray,
        val clientPort: Int,
        val remoteIp: ByteArray,
        val remotePort: Int,
        val linkType: LinkType,
        initialClientSeq: Long
    ) {
        private val closed = AtomicBoolean(false)
        private val stateLock = Any()
        val lastActiveMs = AtomicLong(System.currentTimeMillis())

        @Volatile
        private var socket: Socket? = null
        @Volatile
        private var remoteOut: OutputStream? = null

        private var serverSeq: Long = Random.nextLong(1000L, 0x7FFFFFFFL)
        private var clientNextExpectedSeq: Long = (initialClientSeq + 1L) and 0xFFFFFFFFL
        private var synAckSent = false
        private var clientFinReceived = false
        private val maxPayload = if (ipVersion == 6) MAX_TCP_PAYLOAD_IPV6 else MAX_TCP_PAYLOAD_IPV4

        fun attachSocketAndRelay(connectedSocket: Socket) {
            if (closed.get()) {
                runCatching { connectedSocket.close() }
                return
            }

            synchronized(stateLock) {
                socket = connectedSocket
                remoteOut = connectedSocket.getOutputStream()
                // Complete 3-way handshake with the TUN client.
                val synAck = IpPacketParser.buildTcpPacket(
                    ipVersion = ipVersion,
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seqNum = serverSeq,
                    ackNum = clientNextExpectedSeq,
                    flags = IpPacketParser.TCP_FLAG_SYN or IpPacketParser.TCP_FLAG_ACK
                )
                serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
                synAckSent = true
                writeToTun(synAck)
            }

            // Read downstream bytes from the bound remote socket and emit PSH+ACK packets into TUN.
            val remoteIn = try {
                connectedSocket.getInputStream()
            } catch (_: IOException) {
                sendRstAndClose()
                return
            }

            val buf = ByteArray(maxPayload)
            while (running.get() && !closed.get()) {
                val read = try {
                    remoteIn.read(buf)
                } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActiveMs.get() > TCP_IDLE_TIMEOUT_MS) break
                    continue
                } catch (_: IOException) {
                    break
                }

                if (read < 0) {
                    // Remote closed cleanly: send FIN+ACK to client.
                    sendFinAck()
                    break
                }
                if (read > 0) {
                    lastActiveMs.set(System.currentTimeMillis())
                    networkManager.recordBytes(linkType, rxBytes = read.toLong())
                    synchronized(stateLock) {
                        val dataPkt = IpPacketParser.buildTcpPacket(
                            ipVersion = ipVersion,
                            srcIp = remoteIp,
                            dstIp = clientIp,
                            srcPort = remotePort,
                            dstPort = clientPort,
                            seqNum = serverSeq,
                            ackNum = clientNextExpectedSeq,
                            flags = IpPacketParser.TCP_FLAG_PSH or IpPacketParser.TCP_FLAG_ACK,
                            payload = buf,
                            payloadOffset = 0,
                            payloadLength = read
                        )
                        serverSeq = (serverSeq + read.toLong()) and 0xFFFFFFFFL
                        writeToTun(dataPkt)
                    }
                }
            }
            close()
        }

        fun handleClientPacket(packet: ParsedPacket, payload: ByteArray) {
            if (closed.get() || !synAckSent) return

            // Ignore retransmitted bytes we already forwarded.
            if (payload.isNotEmpty() && packet.tcpSeq != clientNextExpectedSeq) {
                sendAck()
                return
            }

            if (payload.isNotEmpty()) {
                val out = remoteOut ?: return
                scope.launch {
                    try {
                        out.write(payload)
                        out.flush()
                        networkManager.recordBytes(linkType, txBytes = payload.size.toLong())
                        synchronized(stateLock) {
                            clientNextExpectedSeq = (clientNextExpectedSeq + payload.size.toLong()) and 0xFFFFFFFFL
                            sendAckLocked()
                        }
                    } catch (_: IOException) {
                        sendRstAndClose()
                    }
                }
            }

            if (packet.isFin && !clientFinReceived) {
                clientFinReceived = true
                synchronized(stateLock) {
                    clientNextExpectedSeq = (clientNextExpectedSeq + 1L) and 0xFFFFFFFFL
                    sendAckLocked()
                }
                sendFinAck()
                close()
            }
        }

        private fun sendAck() {
            synchronized(stateLock) { sendAckLocked() }
        }

        private fun sendAckLocked() {
            val ack = IpPacketParser.buildTcpPacket(
                ipVersion = ipVersion,
                srcIp = remoteIp,
                dstIp = clientIp,
                srcPort = remotePort,
                dstPort = clientPort,
                seqNum = serverSeq,
                ackNum = clientNextExpectedSeq,
                flags = IpPacketParser.TCP_FLAG_ACK
            )
            writeToTun(ack)
        }

        private fun sendFinAck() {
            synchronized(stateLock) {
                val fin = IpPacketParser.buildTcpPacket(
                    ipVersion = ipVersion,
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seqNum = serverSeq,
                    ackNum = clientNextExpectedSeq,
                    flags = IpPacketParser.TCP_FLAG_FIN or IpPacketParser.TCP_FLAG_ACK
                )
                serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
                writeToTun(fin)
            }
        }

        fun sendRstAndClose() {
            if (!closed.get()) {
                synchronized(stateLock) {
                    val rst = IpPacketParser.buildTcpPacket(
                        ipVersion = ipVersion,
                        srcIp = remoteIp,
                        dstIp = clientIp,
                        srcPort = remotePort,
                        dstPort = clientPort,
                        seqNum = serverSeq,
                        ackNum = clientNextExpectedSeq,
                        flags = IpPacketParser.TCP_FLAG_RST or IpPacketParser.TCP_FLAG_ACK,
                        windowSize = 0
                    )
                    writeToTun(rst)
                }
            }
            close()
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            tcpSessions.remove(key, this)
            networkManager.decrementActiveFlow(linkType)
            runCatching { socket?.close() }
            socket = null
            remoteOut = null
        }
    }

    private suspend fun reapIdleSessionsLoop() {
        while (running.get() && scope.isActive) {
            delay(SWEEP_INTERVAL_MS)
            val now = System.currentTimeMillis()
            udpSessions.values.forEach { session ->
                if (now - session.lastActiveMs.get() > UDP_IDLE_TIMEOUT_MS) {
                    session.close()
                }
            }
            tcpSessions.values.forEach { session ->
                if (now - session.lastActiveMs.get() > TCP_IDLE_TIMEOUT_MS) {
                    session.close()
                }
            }
        }
    }
}
