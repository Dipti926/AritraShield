package com.aritrashield.app.network

import android.net.Network
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Ultra-lean, 2-thread Java NIO packet forwarder for [DualVpnService]:
 *
 * - **Thread 1 (`dual-tun-reader`):** Blocking `FileInputStream.read()` on the TUN fd — sleeps
 *   at 0% CPU in the OS kernel when no packets arrive.
 * - **Thread 2 (`dual-tun-selector`):** Single non-blocking [Selector] multiplexing ALL active
 *   TCP [SocketChannel] and UDP [DatagramChannel] instances (`OP_CONNECT`, `OP_READ`, `OP_WRITE`).
 *   Always calls `iterator.remove()` on processed keys so `selector.select()` never busy-spins.
 * - **Off-heap direct buffer pool:** Reuses `ByteBuffer.allocateDirect()` buffers to eliminate
 *   per-packet JVM heap allocations and GC CPU spikes during video streaming.
 * - **Zero coroutines / zero per-packet thread launches.**
 * - **Pure TCP ACK discard:** Drops bare ACKs (no payload, no SYN/FIN/RST) early on the hot path.
 * - **Lock-free counters:** Records bytes/RTT via atomics inside [DualNetworkManager].
 */
class TunPacketForwarder(
    private val vpnService: VpnService,
    private val tunFd: ParcelFileDescriptor,
    private val networkManager: DualNetworkManager,
    private val appPolicyResolver: (uid: Int) -> AppRoutingPolicy,
    private val mtu: Int = 8500,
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
        private const val LAZY_CLEANUP_INTERVAL_MS = 180_000L

        private const val MAX_POOLED_DIRECT_BUFFERS = 32
        private const val SOCKET_BUFFER_BYTES = 256 * 1024
        private const val MAX_TCP_MSS_IPV4 = 1380
        private const val MAX_TCP_MSS_IPV6 = 1360
    }

    private val running = AtomicBoolean(false)
    private val tunWriteLock = Any()

    private val inputStream = FileInputStream(tunFd.fileDescriptor)
    private val outputStream = FileOutputStream(tunFd.fileDescriptor)

    private val selector: Selector = Selector.open()
    private val pendingCommands = ConcurrentLinkedQueue<() -> Unit>()

    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpNioSession>()
    private val udpSessions = ConcurrentHashMap<FlowKey, UdpNioSession>()

    private val packetsSinceCleanup = AtomicBoolean(false)
    private val lastCleanupMs = AtomicLong(0L)

    // Reusable pool of off-heap direct ByteBuffers to avoid GC spikes during video streaming.
    private val directPool = ArrayDeque<ByteBuffer>(MAX_POOLED_DIRECT_BUFFERS)
    private val directBufSize = maxOf(mtu, 2048)

    private var readerThread: Thread? = null
    private var selectorThread: Thread? = null

    private val maxTcpPayloadIpv4 = (mtu - IpPacketParser.IPV4_HEADER_MIN_LEN - IpPacketParser.TCP_HEADER_MIN_LEN)
        .coerceIn(536, MAX_TCP_MSS_IPV4)
    private val maxTcpPayloadIpv6 = (mtu - IpPacketParser.IPV6_HEADER_LEN - IpPacketParser.TCP_HEADER_MIN_LEN)
        .coerceIn(536, MAX_TCP_MSS_IPV6)

    // Single reusable scratch arrays owned exclusively by the single selector thread.
    private val selectorReadArray = ByteArray(directBufSize)
    private val selectorReadBuffer: ByteBuffer = ByteBuffer.allocateDirect(directBufSize)

    private fun borrowDirectBuffer(): ByteBuffer {
        val buf = directPool.pollFirst() ?: ByteBuffer.allocateDirect(directBufSize)
        buf.clear()
        return buf
    }

    private fun recycleDirectBuffer(buf: ByteBuffer) {
        if (!buf.isDirect || buf.capacity() != directBufSize) return
        if (directPool.size < MAX_POOLED_DIRECT_BUFFERS) {
            buf.clear()
            directPool.addLast(buf)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        selectorThread = Thread(::selectorLoop, "dual-tun-selector").apply {
            isDaemon = true
            start()
        }
        readerThread = Thread(::readLoop, "dual-tun-reader").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "Started 2-thread NIO Selector TUN forwarder (MTU=$mtu)")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        runCatching { inputStream.close() }
        runCatching { outputStream.close() }
        readerThread?.interrupt()
        readerThread = null

        pendingCommands.clear()
        runCatching { selector.wakeup() }
        selectorThread?.join(500L)
        selectorThread = null

        tcpSessions.values.forEach { it.closeOnSelector() }
        tcpSessions.clear()
        udpSessions.values.forEach { it.closeOnSelector() }
        udpSessions.clear()

        runCatching { selector.close() }
        directPool.clear()
        Log.i(TAG, "Stopped NIO Selector TUN forwarder")
    }

    private fun enqueueSelectorCommand(command: () -> Unit) {
        if (!running.get()) return
        pendingCommands.add(command)
        selector.wakeup()
    }

    // -------------------------------------------------------------------------
    // Thread 1: Blocking TUN Reader (0% CPU when idle in OS kernel)
    // -------------------------------------------------------------------------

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

            // Fast path: discard pure TCP ACK packets with no payload and no control flags.
            if (parsed.isTcp && parsed.payloadLength == 0 && !parsed.isSyn && !parsed.isFin && !parsed.isRst) {
                continue
            }

            packetsSinceCleanup.set(true)
            val payloadCopy = if (parsed.payloadLength > 0) {
                buffer.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLength)
            } else {
                IpPacketParser.EMPTY_BYTES
            }

            when {
                parsed.isUdp -> {
                    val rawCopy = if (parsed.ipVersion == 6 || parsed.dstPort == QUIC_PORT) {
                        buffer.copyOfRange(0, length)
                    } else {
                        IpPacketParser.EMPTY_BYTES
                    }
                    enqueueSelectorCommand { handleUdpPacket(parsed, payloadCopy, rawCopy, length) }
                }
                parsed.isTcp -> {
                    enqueueSelectorCommand { handleTcpPacket(parsed, payloadCopy) }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Thread 2: Single Non-Blocking NIO Selector (no busy-spin, iterator.remove())
    // -------------------------------------------------------------------------

    private fun selectorLoop() {
        while (running.get()) {
            drainPendingCommands()
            lazyCleanupIfDue()

            val readyCount = try {
                selector.select()
            } catch (_: IOException) {
                if (!running.get()) break
                continue
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }

            if (readyCount <= 0) continue

            val iterator = selector.selectedKeys().iterator()
            while (iterator.hasNext()) {
                val key = iterator.next()
                // Always remove processed key to prevent Selector busy-spinning.
                iterator.remove()

                if (!key.isValid) continue
                val attachment = key.attachment()
                when (attachment) {
                    is TcpNioSession -> handleTcpSelectionKey(key, attachment)
                    is UdpNioSession -> handleUdpSelectionKey(key, attachment)
                }
            }
        }
    }

    private fun drainPendingCommands() {
        while (true) {
            val cmd = pendingCommands.poll() ?: break
            runCatching { cmd() }.onFailure {
                Log.d(TAG, "Selector command error: ${it.message}")
            }
        }
    }

    private fun writeToTun(packet: ByteArray) {
        if (!running.get()) return
        synchronized(tunWriteLock) {
            runCatching { outputStream.write(packet) }
                .onFailure { if (running.get()) Log.w(TAG, "TUN write failed: ${it.message}") }
        }
    }

    private fun sendIcmpPortUnreachable(rawPacket: ByteArray, rawLen: Int, parsed: ParsedPacket) {
        if (rawPacket.isEmpty()) return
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
    // UDP (Non-Blocking DatagramChannel on single Selector)
    // -------------------------------------------------------------------------

    private fun handleUdpPacket(
        packet: ParsedPacket,
        payload: ByteArray,
        rawPacket: ByteArray,
        rawLen: Int
    ) {
        if (packet.ipVersion == 6 && !networkManager.isIpv6Allowed()) {
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }
        if (packet.dstPort == QUIC_PORT && blockQuic) {
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }

        val key = packet.flowKey
        val existing = udpSessions[key]
        if (existing != null) {
            existing.lastActiveMs = System.currentTimeMillis()
            existing.queueWrite(payload)
            return
        }

        val isDns = packet.dstPort == DNS_PORT
        val policy = resolvePolicyForFlow(packet)
        val selected = networkManager.selectOutboundLink(policy, isLightweight = isDns)
        if (selected == null) {
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }

        val (linkType, network) = selected
        val channel = try {
            createBoundUdpChannel(network, InetSocketAddress(packet.dstInetAddress(), packet.dstPort))
        } catch (e: IOException) {
            if (linkType == LinkType.WIFI) networkManager.recordWifiFailure()
            val alt = if (isDns) networkManager.getAlternateNetwork(linkType) else null
            if (alt != null) {
                runCatching {
                    createBoundUdpChannel(alt.second, InetSocketAddress(packet.dstInetAddress(), packet.dstPort))
                }.getOrNull()?.let { altCh ->
                    registerUdpSession(key, packet, payload, alt.first, altCh, isDns)
                    return
                }
            }
            sendIcmpPortUnreachable(rawPacket, rawLen, packet)
            return
        }

        registerUdpSession(key, packet, payload, linkType, channel, isDns)
    }

    private fun createBoundUdpChannel(network: Network, remoteAddr: InetSocketAddress): DatagramChannel {
        val ch = DatagramChannel.open()
        try {
            ch.configureBlocking(false)
            val sock = ch.socket()
            sock.receiveBufferSize = SOCKET_BUFFER_BYTES
            sock.sendBufferSize = SOCKET_BUFFER_BYTES
            networkManager.bindAndProtectDatagramSocket(vpnService, sock, network)
            ch.connect(remoteAddr)
            return ch
        } catch (e: Exception) {
            runCatching { ch.close() }
            throw if (e is IOException) e else IOException(e)
        }
    }

    private fun registerUdpSession(
        key: FlowKey,
        packet: ParsedPacket,
        initialPayload: ByteArray,
        linkType: LinkType,
        channel: DatagramChannel,
        isDns: Boolean
    ) {
        val selectionKey = try {
            channel.register(selector, SelectionKey.OP_READ)
        } catch (e: IOException) {
            runCatching { channel.close() }
            return
        }

        val session = UdpNioSession(
            key = key,
            ipVersion = packet.ipVersion,
            clientIp = packet.srcAddress.copyOf(),
            clientPort = packet.srcPort,
            remoteIp = packet.dstAddress.copyOf(),
            remotePort = packet.dstPort,
            linkType = linkType,
            channel = channel,
            selectionKey = selectionKey,
            idleTimeoutMs = if (isDns) DNS_IDLE_TIMEOUT_MS else UDP_IDLE_TIMEOUT_MS
        )
        selectionKey.attach(session)
        udpSessions[key] = session
        networkManager.incrementActiveFlow(linkType)
        session.queueWrite(initialPayload)
    }

    private fun handleUdpSelectionKey(key: SelectionKey, session: UdpNioSession) {
        try {
            if (key.isReadable) {
                selectorReadBuffer.clear()
                val read = session.channel.read(selectorReadBuffer)
                if (read > 0) {
                    session.lastActiveMs = System.currentTimeMillis()
                    networkManager.recordBytes(session.linkType, rxBytes = read.toLong())
                    selectorReadBuffer.flip()
                    selectorReadBuffer.get(selectorReadArray, 0, read)
                    val response = IpPacketParser.buildUdpPacket(
                        ipVersion = session.ipVersion,
                        srcIp = session.remoteIp,
                        dstIp = session.clientIp,
                        srcPort = session.remotePort,
                        dstPort = session.clientPort,
                        payload = selectorReadArray,
                        payloadOffset = 0,
                        payloadLength = read
                    )
                    writeToTun(response)
                }
            }
            if (key.isValid && key.isWritable) {
                session.flushWrites()
            }
        } catch (_: IOException) {
            if (session.linkType == LinkType.WIFI) networkManager.recordWifiFailure()
            session.closeOnSelector()
        }
    }

    private inner class UdpNioSession(
        val key: FlowKey,
        val ipVersion: Int,
        val clientIp: ByteArray,
        val clientPort: Int,
        val remoteIp: ByteArray,
        val remotePort: Int,
        val linkType: LinkType,
        val channel: DatagramChannel,
        val selectionKey: SelectionKey,
        val idleTimeoutMs: Long
    ) {
        var lastActiveMs: Long = System.currentTimeMillis()
        private var closed = false
        private val writeQueue = ArrayDeque<ByteBuffer>()

        fun queueWrite(payload: ByteArray) {
            if (closed || payload.isEmpty()) return
            val buf = borrowDirectBuffer()
            val len = payload.size.coerceAtMost(buf.remaining())
            buf.put(payload, 0, len)
            buf.flip()
            writeQueue.addLast(buf)
            flushWrites()
        }

        fun flushWrites() {
            if (closed) return
            try {
                while (true) {
                    val buf = writeQueue.peekFirst() ?: break
                    val written = channel.write(buf)
                    if (written > 0) {
                        networkManager.recordBytes(linkType, txBytes = written.toLong())
                        lastActiveMs = System.currentTimeMillis()
                    }
                    if (buf.hasRemaining()) {
                        selectionKey.interestOps(SelectionKey.OP_READ or SelectionKey.OP_WRITE)
                        return
                    }
                    writeQueue.pollFirst()
                    recycleDirectBuffer(buf)
                }
                if (selectionKey.isValid) {
                    selectionKey.interestOps(SelectionKey.OP_READ)
                }
            } catch (_: IOException) {
                if (linkType == LinkType.WIFI) networkManager.recordWifiFailure()
                closeOnSelector()
            }
        }

        fun closeOnSelector() {
            if (closed) return
            closed = true
            udpSessions.remove(key, this)
            networkManager.decrementActiveFlow(linkType)
            while (true) {
                val buf = writeQueue.pollFirst() ?: break
                recycleDirectBuffer(buf)
            }
            runCatching { selectionKey.cancel() }
            runCatching { channel.close() }
        }
    }

    // -------------------------------------------------------------------------
    // TCP (Non-Blocking SocketChannel on single Selector)
    // -------------------------------------------------------------------------

    private fun handleTcpPacket(packet: ParsedPacket, payload: ByteArray) {
        val key = packet.flowKey

        if (packet.isRst) {
            tcpSessions.remove(key)?.closeOnSelector()
            return
        }

        val existing = tcpSessions[key]
        if (existing == null) {
            if (packet.isSyn && !packet.isAck) {
                if (packet.ipVersion == 6 && !networkManager.isIpv6Allowed()) {
                    sendTcpRst(packet)
                    return
                }
                startTcpSession(packet)
            }
            return
        }

        existing.lastActiveMs = System.currentTimeMillis()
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
        val remoteAddr = InetSocketAddress(synPacket.dstInetAddress(), synPacket.dstPort)
        val channel = try {
            SocketChannel.open().also { ch ->
                ch.configureBlocking(false)
                val sock = ch.socket()
                sock.tcpNoDelay = true
                sock.keepAlive = true
                sock.receiveBufferSize = SOCKET_BUFFER_BYTES
                sock.sendBufferSize = SOCKET_BUFFER_BYTES
                // Critical: protect() and bindSocket() MUST run before connect().
                networkManager.bindAndProtectSocket(vpnService, sock, network)
            }
        } catch (e: IOException) {
            if (linkType == LinkType.WIFI) networkManager.recordWifiFailure()
            sendTcpRst(synPacket)
            return
        }

        val connectStartNs = System.nanoTime()
        val connectedImmediately = try {
            channel.connect(remoteAddr)
        } catch (e: IOException) {
            runCatching { channel.close() }
            if (linkType == LinkType.WIFI) networkManager.recordWifiFailure()
            sendTcpRst(synPacket)
            return
        }

        val ops = if (connectedImmediately) SelectionKey.OP_READ else SelectionKey.OP_CONNECT
        val selectionKey = try {
            channel.register(selector, ops)
        } catch (e: IOException) {
            runCatching { channel.close() }
            sendTcpRst(synPacket)
            return
        }

        val session = TcpNioSession(
            key = key,
            ipVersion = synPacket.ipVersion,
            clientIp = synPacket.srcAddress.copyOf(),
            clientPort = synPacket.srcPort,
            remoteIp = synPacket.dstAddress.copyOf(),
            remotePort = synPacket.dstPort,
            linkType = linkType,
            initialClientSeq = synPacket.tcpSeq,
            channel = channel,
            selectionKey = selectionKey,
            connectStartNs = connectStartNs
        )
        selectionKey.attach(session)
        tcpSessions[key] = session
        networkManager.incrementActiveFlow(linkType)

        if (connectedImmediately) {
            session.onConnected()
        }
    }

    private fun handleTcpSelectionKey(key: SelectionKey, session: TcpNioSession) {
        try {
            if (key.isConnectable) {
                if (session.channel.finishConnect()) {
                    session.onConnected()
                }
            }
            if (key.isValid && key.isReadable) {
                session.readFromRemote()
            }
            if (key.isValid && key.isWritable) {
                session.flushWrites()
            }
        } catch (_: IOException) {
            if (session.linkType == LinkType.WIFI) networkManager.recordWifiFailure()
            session.sendRstAndClose()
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

    private inner class TcpNioSession(
        val key: FlowKey,
        val ipVersion: Int,
        val clientIp: ByteArray,
        val clientPort: Int,
        val remoteIp: ByteArray,
        val remotePort: Int,
        val linkType: LinkType,
        initialClientSeq: Long,
        val channel: SocketChannel,
        val selectionKey: SelectionKey,
        val connectStartNs: Long
    ) {
        var lastActiveMs: Long = System.currentTimeMillis()
        private var closed = false
        private var connected = false
        private var clientFinReceived = false
        private var clientFinPendingShutdown = false

        private var serverSeq: Long = Random.nextLong(1000L, 0x7FFFFFFFL)
        private var clientNextExpectedSeq: Long = (initialClientSeq + 1L) and 0xFFFFFFFFL
        private val maxPayload = if (ipVersion == 6) maxTcpPayloadIpv6 else maxTcpPayloadIpv4
        private val writeQueue = ArrayDeque<ByteBuffer>()

        fun onConnected() {
            if (closed || connected) return
            connected = true
            val rttMs = ((System.nanoTime() - connectStartNs) / 1_000_000L).toInt().coerceAtLeast(1)
            networkManager.recordPassiveRtt(linkType, rttMs)

            val synAck = IpPacketParser.buildTcpPacket(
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
            writeToTun(synAck)
            updateInterestOps()
        }

        fun readFromRemote() {
            if (closed || !connected) return
            selectorReadBuffer.clear()
            selectorReadBuffer.limit(maxPayload)
            val read = channel.read(selectorReadBuffer)
            if (read < 0) {
                sendFinAck()
                closeOnSelector()
                return
            }
            if (read == 0) return

            lastActiveMs = System.currentTimeMillis()
            networkManager.recordBytes(linkType, rxBytes = read.toLong())
            selectorReadBuffer.flip()
            selectorReadBuffer.get(selectorReadArray, 0, read)

            val dataPkt = IpPacketParser.buildTcpPacket(
                ipVersion = ipVersion,
                srcIp = remoteIp,
                dstIp = clientIp,
                srcPort = remotePort,
                dstPort = clientPort,
                seqNum = serverSeq,
                ackNum = clientNextExpectedSeq,
                flags = IpPacketParser.TCP_FLAG_PSH or IpPacketParser.TCP_FLAG_ACK,
                payload = selectorReadArray,
                payloadOffset = 0,
                payloadLength = read
            )
            serverSeq = (serverSeq + read.toLong()) and 0xFFFFFFFFL
            writeToTun(dataPkt)
        }

        fun handleClientPacket(packet: ParsedPacket, payload: ByteArray) {
            if (closed || !connected) return

            var shouldAck = false
            if (payload.isNotEmpty()) {
                val diff = IpPacketParser.seqDiff(packet.tcpSeq, clientNextExpectedSeq)
                when {
                    diff == 0 -> {
                        clientNextExpectedSeq = (clientNextExpectedSeq + payload.size.toLong()) and 0xFFFFFFFFL
                        queuePayload(payload, 0, payload.size)
                        shouldAck = true
                    }
                    diff < 0 -> {
                        val alreadyReceived = -diff
                        if (alreadyReceived < payload.size) {
                            clientNextExpectedSeq = (clientNextExpectedSeq + (payload.size - alreadyReceived).toLong()) and 0xFFFFFFFFL
                            queuePayload(payload, alreadyReceived, payload.size - alreadyReceived)
                        }
                        shouldAck = true
                    }
                    else -> {
                        shouldAck = true
                    }
                }
            }

            if (packet.isFin && !clientFinReceived) {
                val finSeq = (packet.tcpSeq + payload.size.toLong()) and 0xFFFFFFFFL
                if (IpPacketParser.seqDiff(finSeq, clientNextExpectedSeq) == 0) {
                    clientFinReceived = true
                    clientNextExpectedSeq = (clientNextExpectedSeq + 1L) and 0xFFFFFFFFL
                    clientFinPendingShutdown = true
                    shouldAck = true
                }
            }

            if (shouldAck) {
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

            flushWrites()
        }

        private fun queuePayload(payload: ByteArray, offset: Int, length: Int) {
            var remaining = length
            var pos = offset
            while (remaining > 0) {
                val buf = borrowDirectBuffer()
                val chunk = remaining.coerceAtMost(buf.remaining())
                buf.put(payload, pos, chunk)
                buf.flip()
                writeQueue.addLast(buf)
                pos += chunk
                remaining -= chunk
            }
        }

        fun flushWrites() {
            if (closed || !connected) return
            while (true) {
                val buf = writeQueue.peekFirst() ?: break
                val written = channel.write(buf)
                if (written > 0) {
                    networkManager.recordBytes(linkType, txBytes = written.toLong())
                    lastActiveMs = System.currentTimeMillis()
                }
                if (buf.hasRemaining()) {
                    updateInterestOps()
                    return
                }
                writeQueue.pollFirst()
                recycleDirectBuffer(buf)
            }
            if (clientFinPendingShutdown) {
                clientFinPendingShutdown = false
                runCatching { channel.shutdownOutput() }
            }
            updateInterestOps()
        }

        private fun updateInterestOps() {
            if (!selectionKey.isValid) return
            var ops = SelectionKey.OP_READ
            if (writeQueue.isNotEmpty()) {
                ops = ops or SelectionKey.OP_WRITE
            }
            selectionKey.interestOps(ops)
        }

        private fun sendFinAck() {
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

        fun sendRstAndClose() {
            if (!closed) {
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
            closeOnSelector()
        }

        fun isExpired(nowMs: Long): Boolean {
            val timeout = if (clientFinReceived) TCP_HALF_CLOSE_TIMEOUT_MS else TCP_IDLE_TIMEOUT_MS
            return (nowMs - lastActiveMs) > timeout
        }

        fun closeOnSelector() {
            if (closed) return
            closed = true
            tcpSessions.remove(key, this)
            networkManager.decrementActiveFlow(linkType)
            while (true) {
                val buf = writeQueue.pollFirst() ?: break
                recycleDirectBuffer(buf)
            }
            runCatching { selectionKey.cancel() }
            runCatching { channel.close() }
        }
    }

    // -------------------------------------------------------------------------
    // Lazy NAT Cleanup (zero background timer threads)
    // -------------------------------------------------------------------------

    private fun lazyCleanupIfDue() {
        if (!packetsSinceCleanup.get()) return
        val now = System.currentTimeMillis()
        val last = lastCleanupMs.get()
        if (now - last < LAZY_CLEANUP_INTERVAL_MS) return
        if (!packetsSinceCleanup.compareAndSet(true, false)) return
        lastCleanupMs.set(now)

        udpSessions.values.forEach { session ->
            if ((now - session.lastActiveMs) > session.idleTimeoutMs) {
                session.closeOnSelector()
            }
        }
        tcpSessions.values.forEach { session ->
            if (session.isExpired(now)) {
                session.closeOnSelector()
            }
        }
    }
}
