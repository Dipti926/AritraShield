package com.aritrashield.app.network

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * High-throughput, pure-Kotlin user-space IPv4/IPv6 TCP and UDP packet forwarder
 * modeled after `net-merge`'s per-flow socket binding and Happy Eyeballs design.
 *
 * Key invariants:
 * - **Per-flow interface binding:** Each 5-tuple flow binds ONE outbound socket to either
 *   Wi-Fi or Cellular via `vpnService.protect(socket)` + `network.bindSocket(socket)` BEFORE
 *   `connect()`/`send()`. Packets of a flow are never split across interfaces.
 * - **Zero `Dispatchers.IO` starvation:** Uses a dedicated daemon thread pool so concurrent
 *   browser/YouTube sockets cannot starve the coroutine pool or main thread.
 * - **Strictly ordered TCP uplink:** `clientNextExpectedSeq` advances synchronously in order
 *   on receipt and payloads are written sequentially via a per-session queue (never raced
 *   across parallel coroutines).
 * - **Happy Eyeballs IPv6 & QUIC fallback:** Rejects IPv6 SYNs with instant `RST` (and IPv6
 *   UDP with ICMPv6 Port Unreachable) whenever not all usable links have global IPv6, and
 *   emits ICMP Port Unreachable when UDP:443 (QUIC) is rejected so apps switch immediately to TCP.
 * - **DNS resilience:** Uses short-lived UDP:53 sockets with automatic failover to the
 *   alternate healthy link if the primary link fails.
 */
class TunPacketForwarder(
    private val vpnService: VpnService,
    private val tunFd: ParcelFileDescriptor,
    private val networkManager: DualNetworkManager,
    private val appPolicyResolver: (uid: Int) -> AppRoutingPolicy,
    private val mtu: Int = 1400,
    private val blockQuic: Boolean = false
) {
    companion object {
        private const val TAG = "TunPacketForwarder"
        private const val DNS_PORT = 53
        private const val QUIC_PORT = 443

        private const val DNS_IDLE_TIMEOUT_MS = 10_000L
        private const val UDP_IDLE_TIMEOUT_MS = 45_000L
        private const val TCP_IDLE_TIMEOUT_MS = 120_000L
        private const val TCP_HALF_CLOSE_TIMEOUT_MS = 60_000L
        private const val SWEEP_INTERVAL_SECONDS = 180L // 3-minute low-frequency sweep only if packets moved
        private const val LAZY_CLEANUP_MIN_INTERVAL_MS = 60_000L

        private const val TCP_CONNECT_TIMEOUT_MS = 8_000
        private const val UDP_SO_TIMEOUT_MS = 2_000
        private const val TCP_SO_TIMEOUT_MS = 2_000
        private const val SOCKET_BUFFER_BYTES = 256 * 1024
        private const val MAX_POOLED_BUFFERS = 64

        // Clamp segment payloads safely below MTU 1400 (IPv4 header 20 + TCP 20 = 40; IPv6 40 + 20 = 60)
        private const val MAX_TCP_MSS_IPV4 = 1360
        private const val MAX_TCP_MSS_IPV6 = 1340
    }

    private val running = AtomicBoolean(false)
    private val packetsProcessedSinceSweep = AtomicBoolean(false)
    private val lastLazyCleanupMs = AtomicLong(0L)
    private val tunWriteLock = Any()

    private val inputStream = FileInputStream(tunFd.fileDescriptor)
    private val outputStream = FileOutputStream(tunFd.fileDescriptor)

    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpSession>()
    private val udpSessions = ConcurrentHashMap<FlowKey, UdpSession>()

    // Reusable ByteArray pool to eliminate per-packet GC churn on active transfers.
    private val bufferPoolLock = Any()
    private val bufferPool = ArrayDeque<ByteArray>(MAX_POOLED_BUFFERS)
    private val poolBufferSize = maxOf(mtu, 2048)

    private fun borrowBuffer(): ByteArray = synchronized(bufferPoolLock) {
        bufferPool.pollFirst()
    } ?: ByteArray(poolBufferSize)

    private fun recycleBuffer(buf: ByteArray) {
        if (buf.size != poolBufferSize) return
        synchronized(bufferPoolLock) {
            if (bufferPool.size < MAX_POOLED_BUFFERS) {
                bufferPool.addLast(buf)
            }
        }
    }

    // Bounded IO pool with core thread timeout so idle threads exit to 0 during device sleep.
    private val ioExecutor = java.util.concurrent.ThreadPoolExecutor(
        4,
        64,
        30L,
        TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
        { runnable -> Thread(runnable, "dual-tun-io").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()
    ).apply { allowCoreThreadTimeOut(true) }
    private val reaperExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "dual-tun-reaper").apply { isDaemon = true }
    }
    private var readerThread: Thread? = null

    private val maxTcpPayloadIpv4 = (mtu - IpPacketParser.IPV4_HEADER_MIN_LEN - IpPacketParser.TCP_HEADER_MIN_LEN)
        .coerceIn(536, MAX_TCP_MSS_IPV4)
    private val maxTcpPayloadIpv6 = (mtu - IpPacketParser.IPV6_HEADER_LEN - IpPacketParser.TCP_HEADER_MIN_LEN)
        .coerceIn(536, MAX_TCP_MSS_IPV6)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        readerThread = Thread(::readLoop, "dual-tun-reader").apply {
            isDaemon = true
            start()
        }
        reaperExecutor.scheduleWithFixedDelay(
            ::reapIdleSessions,
            SWEEP_INTERVAL_SECONDS,
            SWEEP_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        )
        Log.i(TAG, "Started net-merge-style TUN forwarder (MTU=$mtu, mssV4=$maxTcpPayloadIpv4, mssV6=$maxTcpPayloadIpv6)")
    }

    /**
     * Stops reading, closes all active TCP/UDP sockets, shuts down executors, and releases streams.
     */
    fun stop() {
        if (!running.compareAndSet(true, false)) return

        runCatching { inputStream.close() }
        runCatching { outputStream.close() }

        readerThread?.interrupt()
        readerThread = null

        tcpSessions.values.forEach { it.close() }
        tcpSessions.clear()

        udpSessions.values.forEach { it.close() }
        udpSessions.clear()

        reaperExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        synchronized(bufferPoolLock) { bufferPool.clear() }
        Log.i(TAG, "Stopped TUN forwarder")
    }

    private fun readLoop() {
        val buffer = ByteArray(maxOf(mtu, 4096))
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val length = try {
                inputStream.read(buffer)
            } catch (e: IOException) {
                if (running.get()) Log.w(TAG, "TUN read ended: ${e.message}")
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
                parsed.isUdp -> handleUdpPacket(parsed, payloadCopy, buffer, length)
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

    private fun sendIcmpPortUnreachable(rawPacket: ByteArray, rawLen: Int, parsed: ParsedPacket) {
        val icmp = IpPacketParser.buildIcmpPortUnreachable(
            originalPacket = rawPacket,
            originalLength = rawLen,
            ipVersion = parsed.ipVersion,
            srcIp = parsed.dstAddress,
            dstIp = parsed.srcAddress
        )
        writeToTun(icmp)
    }

    private fun resolvePolicyForFlow(packet: ParsedPacket): AppRoutingPolicy {
        val src = InetSocketAddress(packet.srcInetAddress(), packet.srcPort)
        val dst = InetSocketAddress(packet.dstInetAddress(), packet.dstPort)
        val uid = networkManager.resolveOwnerUid(packet.protocol, src, dst)
        return if (uid >= 0) appPolicyResolver(uid) else AppRoutingPolicy.COMBINED
    }

    // -------------------------------------------------------------------------
    // UDP Forwarding (with DNS failover & immediate QUIC/IPv6 fallback)
    // -------------------------------------------------------------------------

    private fun handleUdpPacket(
        packet: ParsedPacket,
        payload: ByteArray,
        rawPacket: ByteArray,
        rawLen: Int
    ) {
        // Happy Eyeballs: if not all usable links support IPv6, answer ICMPv6 Port Unreachable
        // immediately so QUIC and DNS fall back to IPv4 without hanging.
        if (packet.ipVersion == 6 && !networkManager.isIpv6Allowed()) {
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }

        // Optional QUIC (UDP:443) drop with ICMP Port Unreachable so browsers/YouTube switch
        // immediately to TCP/HTTP2 instead of timing out.
        if (packet.dstPort == QUIC_PORT && blockQuic) {
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }

        val key = packet.flowKey
        val existing = udpSessions[key]
        if (existing != null) {
            existing.lastActiveMs.set(System.currentTimeMillis())
            existing.enqueueSend(payload)
            return
        }

        val isDns = packet.dstPort == DNS_PORT
        packetsProcessedSinceSweep.set(true)
        lazyCleanupIfDue()
        val policy = resolvePolicyForFlow(packet)
        val selected = networkManager.selectOutboundLink(policy, isLightweight = isDns)
        if (selected == null) {
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }

        val (linkType, network) = selected
        val socket = try {
            createBoundUdpSocket(network)
        } catch (e: IOException) {
            // For DNS, immediately try the alternate link if primary fails to bind.
            val alt = if (isDns) networkManager.getAlternateNetwork(linkType) else null
            if (alt != null) {
                runCatching { createBoundUdpSocket(alt.second) }.getOrNull()?.let { altSock ->
                    startUdpSession(key, packet, payload, alt.first, altSock, isDns)
                    return
                }
            }
            Log.d(TAG, "Failed to bind UDP socket on $linkType ($key): ${e.message}")
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }

        startUdpSession(key, packet, payload, linkType, socket, isDns)
    }

    private fun createBoundUdpSocket(network: android.net.Network): DatagramSocket {
        val sock = DatagramSocket()
        try {
            networkManager.bindAndProtectDatagramSocket(vpnService, sock, network)
            sock.soTimeout = UDP_SO_TIMEOUT_MS
            sock.receiveBufferSize = SOCKET_BUFFER_BYTES
            sock.sendBufferSize = SOCKET_BUFFER_BYTES
            return sock
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw if (e is IOException) e else IOException(e)
        }
    }

    private fun startUdpSession(
        key: FlowKey,
        packet: ParsedPacket,
        initialPayload: ByteArray,
        linkType: LinkType,
        socket: DatagramSocket,
        isDns: Boolean
    ) {
        val session = UdpSession(
            key = key,
            ipVersion = packet.ipVersion,
            clientIp = packet.srcAddress.copyOf(),
            clientPort = packet.srcPort,
            remoteIp = packet.dstAddress.copyOf(),
            remotePort = packet.dstPort,
            linkType = linkType,
            socket = socket,
            idleTimeoutMs = if (isDns) DNS_IDLE_TIMEOUT_MS else UDP_IDLE_TIMEOUT_MS,
            allowDnsFailover = isDns
        )

        if (udpSessions.putIfAbsent(key, session) != null) {
            runCatching { socket.close() }
            udpSessions[key]?.enqueueSend(initialPayload)
            return
        }

        networkManager.incrementActiveFlow(linkType)
        session.enqueueSend(initialPayload)
        ioExecutor.execute {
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
        @Volatile var linkType: LinkType,
        @Volatile var socket: DatagramSocket,
        val idleTimeoutMs: Long,
        val allowDnsFailover: Boolean
    ) {
        private val closed = AtomicBoolean(false)
        private val failoverAttempted = AtomicBoolean(false)
        val lastActiveMs = AtomicLong(System.currentTimeMillis())
        private val remoteInet: InetAddress = InetAddress.getByAddress(remoteIp)

        fun enqueueSend(payload: ByteArray) {
            if (closed.get() || payload.isEmpty()) return
            ioExecutor.execute { send(payload) }
        }

        private fun send(payload: ByteArray) {
            if (closed.get()) return
            try {
                val dp = DatagramPacket(payload, payload.size, remoteInet, remotePort)
                socket.send(dp)
                lastActiveMs.set(System.currentTimeMillis())
                networkManager.recordBytes(linkType, txBytes = payload.size.toLong())
            } catch (_: IOException) {
                if (allowDnsFailover && failoverAttempted.compareAndSet(false, true)) {
                    val alt = networkManager.getAlternateNetwork(linkType)
                    if (alt != null) {
                        val altSock = runCatching { createBoundUdpSocket(alt.second) }.getOrNull()
                        if (altSock != null) {
                            val oldSock = socket
                            val oldType = linkType
                            socket = altSock
                            linkType = alt.first
                            networkManager.decrementActiveFlow(oldType)
                            networkManager.incrementActiveFlow(alt.first)
                            runCatching { oldSock.close() }
                            runCatching {
                                altSock.send(DatagramPacket(payload, payload.size, remoteInet, remotePort))
                                lastActiveMs.set(System.currentTimeMillis())
                                networkManager.recordBytes(alt.first, txBytes = payload.size.toLong())
                            }.onFailure { close() }
                            return
                        }
                    }
                }
                close()
            }
        }

        fun receiveLoop() {
            val recvBuf = borrowBuffer()
            val dp = DatagramPacket(recvBuf, recvBuf.size)
            try {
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
                        if (System.currentTimeMillis() - lastActiveMs.get() > idleTimeoutMs) {
                            break
                        }
                    } catch (_: IOException) {
                        // If socket was swapped during DNS failover, continue on the new socket.
                        if (closed.get()) break
                        if (failoverAttempted.get()) continue
                        break
                    }
                }
            } finally {
                recycleBuffer(recvBuf)
                close()
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            udpSessions.remove(key, this)
            networkManager.decrementActiveFlow(linkType)
            runCatching { socket.close() }
        }
    }

    // -------------------------------------------------------------------------
    // TCP Forwarding (strictly ordered uplink + MSS clamping + Happy Eyeballs)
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
                // Happy Eyeballs: refuse IPv6 SYN immediately with RST when not every usable link
                // supports global IPv6 so browsers/YouTube fall back to IPv4 instantly.
                if (packet.ipVersion == 6 && !networkManager.isIpv6Allowed()) {
                    sendTcpRst(packet)
                    return
                }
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
        ioExecutor.execute {
            val socket = Socket()
            val startNs = System.nanoTime()
            try {
                // Critical: protect() and bindSocket() MUST run before connect().
                networkManager.bindAndProtectSocket(vpnService, socket, network)
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.soTimeout = TCP_SO_TIMEOUT_MS
                socket.receiveBufferSize = SOCKET_BUFFER_BYTES
                socket.sendBufferSize = SOCKET_BUFFER_BYTES
                socket.connect(
                    InetSocketAddress(synPacket.dstInetAddress(), synPacket.dstPort),
                    TCP_CONNECT_TIMEOUT_MS
                )
                val handshakeRttMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                networkManager.recordPassiveRtt(linkType, handshakeRttMs)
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
        private val uplinkWriteQueue = ArrayDeque<ByteArray>()
        private val uplinkWriterActive = AtomicBoolean(false)

        val lastActiveMs = AtomicLong(System.currentTimeMillis())

        @Volatile
        private var socket: Socket? = null
        @Volatile
        private var remoteOut: OutputStream? = null

        private var serverSeq: Long = Random.nextLong(1000L, 0x7FFFFFFFL)
        private var clientNextExpectedSeq: Long = (initialClientSeq + 1L) and 0xFFFFFFFFL
        private var synAckSent = false
        private var clientFinReceived = false
        private val maxPayload = if (ipVersion == 6) maxTcpPayloadIpv6 else maxTcpPayloadIpv4

        fun attachSocketAndRelay(connectedSocket: Socket) {
            if (closed.get()) {
                runCatching { connectedSocket.close() }
                return
            }

            val synAckPacket: ByteArray
            synchronized(stateLock) {
                socket = connectedSocket
                remoteOut = connectedSocket.getOutputStream()
                // Complete 3-way handshake with the TUN client including MSS clamping option.
                synAckPacket = IpPacketParser.buildTcpPacket(
                    ipVersion = ipVersion,
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seqNum = serverSeq,
                    ackNum = clientNextExpectedSeq,
                    flags = IpPacketParser.TCP_FLAG_SYN or IpPacketParser.TCP_FLAG_ACK,
                    mss = maxPayload
                )
                serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
                synAckSent = true
            }
            writeToTun(synAckPacket)

            val remoteIn = try {
                connectedSocket.getInputStream()
            } catch (_: IOException) {
                sendRstAndClose()
                return
            }

            val buf = borrowBuffer()
            try {
                while (running.get() && !closed.get()) {
                    val read = try {
                        remoteIn.read(buf, 0, maxPayload)
                    } catch (_: SocketTimeoutException) {
                        val timeout = if (clientFinReceived) TCP_HALF_CLOSE_TIMEOUT_MS else TCP_IDLE_TIMEOUT_MS
                        if (System.currentTimeMillis() - lastActiveMs.get() > timeout) break
                        continue
                    } catch (_: IOException) {
                        break
                    }

                    if (read < 0) {
                        sendFinAck()
                        break
                    }
                    if (read > 0) {
                        lastActiveMs.set(System.currentTimeMillis())
                        networkManager.recordBytes(linkType, rxBytes = read.toLong())
                        val dataPkt = synchronized(stateLock) {
                            val seq = serverSeq
                            val ack = clientNextExpectedSeq
                            serverSeq = (serverSeq + read.toLong()) and 0xFFFFFFFFL
                            IpPacketParser.buildTcpPacket(
                                ipVersion = ipVersion,
                                srcIp = remoteIp,
                                dstIp = clientIp,
                                srcPort = remotePort,
                                dstPort = clientPort,
                                seqNum = seq,
                                ackNum = ack,
                                flags = IpPacketParser.TCP_FLAG_PSH or IpPacketParser.TCP_FLAG_ACK,
                                payload = buf,
                                payloadOffset = 0,
                                payloadLength = read
                            )
                        }
                        writeToTun(dataPkt)
                    }
                }
            } finally {
                recycleBuffer(buf)
                close()
            }
        }

        fun handleClientPacket(packet: ParsedPacket, payload: ByteArray) {
            if (closed.get() || !synAckSent) return

            var packetToAck: ByteArray? = null
            var shouldDrainUplink = false

            synchronized(stateLock) {
                if (payload.isNotEmpty()) {
                    val diff = IpPacketParser.seqDiff(packet.tcpSeq, clientNextExpectedSeq)
                    when {
                        diff == 0 -> {
                            // Exact in-order segment: advance expected seq synchronously BEFORE async write
                            // so back-to-back packets (TLS ClientHello, HTTP/2 frames) are never dropped!
                            clientNextExpectedSeq = (clientNextExpectedSeq + payload.size.toLong()) and 0xFFFFFFFFL
                            uplinkWriteQueue.addLast(payload)
                            shouldDrainUplink = true
                            packetToAck = buildAckLocked()
                        }
                        diff < 0 -> {
                            // Partial overlap or duplicate retransmission.
                            val alreadyReceived = -diff
                            if (alreadyReceived < payload.size) {
                                val fresh = payload.copyOfRange(alreadyReceived, payload.size)
                                clientNextExpectedSeq = (clientNextExpectedSeq + fresh.size.toLong()) and 0xFFFFFFFFL
                                uplinkWriteQueue.addLast(fresh)
                                shouldDrainUplink = true
                            }
                            packetToAck = buildAckLocked()
                        }
                        else -> {
                            // Future out-of-order segment: send duplicate ACK so client retransmits cleanly.
                            packetToAck = buildAckLocked()
                        }
                    }
                }

                if (packet.isFin && !clientFinReceived) {
                    val finSeq = (packet.tcpSeq + payload.size.toLong()) and 0xFFFFFFFFL
                    if (IpPacketParser.seqDiff(finSeq, clientNextExpectedSeq) == 0) {
                        clientFinReceived = true
                        clientNextExpectedSeq = (clientNextExpectedSeq + 1L) and 0xFFFFFFFFL
                        // Enqueue empty sentinel so remote shutdownOutput() happens AFTER all payload bytes.
                        uplinkWriteQueue.addLast(IpPacketParser.EMPTY_BYTES)
                        shouldDrainUplink = true
                        packetToAck = buildAckLocked()
                    }
                }
            }

            packetToAck?.let(::writeToTun)
            if (shouldDrainUplink) {
                scheduleUplinkDrain()
            }
        }

        private fun scheduleUplinkDrain() {
            if (!uplinkWriterActive.compareAndSet(false, true)) return
            ioExecutor.execute {
                try {
                    while (!closed.get()) {
                        val chunk = synchronized(stateLock) {
                            uplinkWriteQueue.pollFirst()
                        } ?: break

                        if (chunk.isEmpty()) {
                            // Client FIN sentinel: half-close outbound direction so downloads can finish.
                            runCatching { socket?.shutdownOutput() }
                            continue
                        }

                        val out = remoteOut ?: break
                        try {
                            out.write(chunk)
                            out.flush()
                            networkManager.recordBytes(linkType, txBytes = chunk.size.toLong())
                        } catch (_: IOException) {
                            sendRstAndClose()
                            return@execute
                        }
                    }
                } finally {
                    uplinkWriterActive.set(false)
                    // Re-check if another chunk arrived while releasing the active flag.
                    val hasMore = synchronized(stateLock) { uplinkWriteQueue.isNotEmpty() }
                    if (hasMore && !closed.get()) {
                        scheduleUplinkDrain()
                    }
                }
            }
        }

        private fun buildAckLocked(): ByteArray = IpPacketParser.buildTcpPacket(
            ipVersion = ipVersion,
            srcIp = remoteIp,
            dstIp = clientIp,
            srcPort = remotePort,
            dstPort = clientPort,
            seqNum = serverSeq,
            ackNum = clientNextExpectedSeq,
            flags = IpPacketParser.TCP_FLAG_ACK
        )

        private fun sendFinAck() {
            val fin = synchronized(stateLock) {
                val seq = serverSeq
                val ack = clientNextExpectedSeq
                serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
                IpPacketParser.buildTcpPacket(
                    ipVersion = ipVersion,
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seqNum = seq,
                    ackNum = ack,
                    flags = IpPacketParser.TCP_FLAG_FIN or IpPacketParser.TCP_FLAG_ACK
                )
            }
            writeToTun(fin)
        }

        fun sendRstAndClose() {
            if (!closed.get()) {
                val rst = synchronized(stateLock) {
                    IpPacketParser.buildTcpPacket(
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
                }
                writeToTun(rst)
            }
            close()
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            tcpSessions.remove(key, this)
            synchronized(stateLock) {
                uplinkWriteQueue.clear()
            }
            networkManager.decrementActiveFlow(linkType)
            runCatching { socket?.close() }
            socket = null
            remoteOut = null
        }
    }

    private fun lazyCleanupIfDue() {
        val now = System.currentTimeMillis()
        val last = lastLazyCleanupMs.get()
        if (now - last < LAZY_CLEANUP_MIN_INTERVAL_MS) return
        if (!lastLazyCleanupMs.compareAndSet(last, now)) return
        sweepExpiredSessions(now)
    }

    private fun reapIdleSessions() {
        if (!running.get()) return
        // Only sweep if packets were actually processed since the last sweep.
        if (!packetsProcessedSinceSweep.compareAndSet(true, false)) return
        if (udpSessions.isEmpty() && tcpSessions.isEmpty()) return
        val now = System.currentTimeMillis()
        lastLazyCleanupMs.set(now)
        sweepExpiredSessions(now)
    }

    private fun sweepExpiredSessions(now: Long) {
        udpSessions.values.forEach { session ->
            if (now - session.lastActiveMs.get() > session.idleTimeoutMs) {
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
