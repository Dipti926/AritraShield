package com.aritrashield.app.network

import java.net.InetAddress

/**
 * Parsed IPv4/IPv6 + TCP/UDP packet metadata extracted from the TUN interface.
 */
data class ParsedPacket(
    val ipVersion: Int,
    val protocol: Int,
    val ipHeaderLength: Int,
    val totalLength: Int,
    val srcAddress: ByteArray,
    val dstAddress: ByteArray,
    val srcPort: Int,
    val dstPort: Int,
    val transportHeaderLength: Int,
    val tcpSeq: Long = 0L,
    val tcpAck: Long = 0L,
    val tcpFlags: Int = 0,
    val tcpWindow: Int = 0,
    val payloadOffset: Int,
    val payloadLength: Int
) {
    val isTcp: Boolean get() = protocol == IpPacketParser.PROTO_TCP
    val isUdp: Boolean get() = protocol == IpPacketParser.PROTO_UDP
    val isSyn: Boolean get() = isTcp && (tcpFlags and IpPacketParser.TCP_FLAG_SYN) != 0
    val isAck: Boolean get() = isTcp && (tcpFlags and IpPacketParser.TCP_FLAG_ACK) != 0
    val isFin: Boolean get() = isTcp && (tcpFlags and IpPacketParser.TCP_FLAG_FIN) != 0
    val isRst: Boolean get() = isTcp && (tcpFlags and IpPacketParser.TCP_FLAG_RST) != 0
    val isPsh: Boolean get() = isTcp && (tcpFlags and IpPacketParser.TCP_FLAG_PSH) != 0

    val flowKey: FlowKey
        get() = FlowKey(
            ipVersion = ipVersion,
            protocol = protocol,
            srcIp = srcAddress.copyOf(),
            srcPort = srcPort,
            dstIp = dstAddress.copyOf(),
            dstPort = dstPort
        )

    fun srcInetAddress(): InetAddress = InetAddress.getByAddress(srcAddress)
    fun dstInetAddress(): InetAddress = InetAddress.getByAddress(dstAddress)
}

/**
 * Immutable 5-tuple uniquely identifying a TCP or UDP flow.
 */
class FlowKey(
    val ipVersion: Int,
    val protocol: Int,
    val srcIp: ByteArray,
    val srcPort: Int,
    val dstIp: ByteArray,
    val dstPort: Int
) {
    private val cachedHash: Int = run {
        var result = ipVersion
        result = 31 * result + protocol
        result = 31 * result + srcIp.contentHashCode()
        result = 31 * result + srcPort
        result = 31 * result + dstIp.contentHashCode()
        result = 31 * result + dstPort
        result
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FlowKey) return false
        return ipVersion == other.ipVersion &&
            protocol == other.protocol &&
            srcPort == other.srcPort &&
            dstPort == other.dstPort &&
            srcIp.contentEquals(other.srcIp) &&
            dstIp.contentEquals(other.dstIp)
    }

    override fun hashCode(): Int = cachedHash

    override fun toString(): String {
        val protoName = when (protocol) {
            IpPacketParser.PROTO_TCP -> "TCP"
            IpPacketParser.PROTO_UDP -> "UDP"
            else -> "P$protocol"
        }
        val sIp = runCatching { InetAddress.getByAddress(srcIp).hostAddress }.getOrDefault("?")
        val dIp = runCatching { InetAddress.getByAddress(dstIp).hostAddress }.getOrDefault("?")
        return "$protoName $sIp:$srcPort -> $dIp:$dstPort"
    }
}

/**
 * Pure-Kotlin IPv4/IPv6 packet parser, checksum calculator, and response packet builder
 * for the user-space TUN TCP/UDP forwarder.
 */
object IpPacketParser {

    const val IPV4_HEADER_MIN_LEN = 20
    const val IPV6_HEADER_LEN = 40
    const val TCP_HEADER_MIN_LEN = 20
    const val UDP_HEADER_LEN = 8

    const val PROTO_TCP = 6
    const val PROTO_UDP = 17
    const val PROTO_ICMP = 1
    const val PROTO_ICMPV6 = 58
    const val PROTO_NO_NEXT_HEADER = 59

    const val TCP_FLAG_FIN = 0x01
    const val TCP_FLAG_SYN = 0x02
    const val TCP_FLAG_RST = 0x04
    const val TCP_FLAG_PSH = 0x08
    const val TCP_FLAG_ACK = 0x10

    // IPv6 extension headers skipped to locate the upper-layer TCP/UDP header.
    private val IPV6_EXT_HEADERS = setOf(0, 43, 44, 60)

    /**
     * Parses an IPv4 or IPv6 packet buffer. Returns `null` if malformed, truncated,
     * or carrying a transport protocol other than TCP/UDP.
     */
    fun parse(buffer: ByteArray, length: Int = buffer.size): ParsedPacket? {
        if (length < 1 || length > buffer.size) return null
        val version = (buffer[0].toInt() ushr 4) and 0x0F
        return when (version) {
            4 -> parseIpv4(buffer, length)
            6 -> parseIpv6(buffer, length)
            else -> null
        }
    }

    private fun parseIpv4(buffer: ByteArray, length: Int): ParsedPacket? {
        if (length < IPV4_HEADER_MIN_LEN) return null
        val ihl = (buffer[0].toInt() and 0x0F) * 4
        if (ihl < IPV4_HEADER_MIN_LEN || length < ihl) return null

        val declaredTotal = readU16(buffer, 2)
        val totalLen = if (declaredTotal in ihl..length) declaredTotal else length
        val protocol = buffer[9].toInt() and 0xFF
        val src = buffer.copyOfRange(12, 16)
        val dst = buffer.copyOfRange(16, 20)

        return parseTransport(
            buffer = buffer,
            ipVersion = 4,
            protocol = protocol,
            ipHeaderLen = ihl,
            totalLen = totalLen,
            srcAddr = src,
            dstAddr = dst
        )
    }

    private fun parseIpv6(buffer: ByteArray, length: Int): ParsedPacket? {
        if (length < IPV6_HEADER_LEN) return null
        val payloadLen = readU16(buffer, 4)
        var nextHeader = buffer[6].toInt() and 0xFF
        val src = buffer.copyOfRange(8, 24)
        val dst = buffer.copyOfRange(24, 40)

        var offset = IPV6_HEADER_LEN
        val maxEnd = (IPV6_HEADER_LEN + payloadLen).coerceAtMost(length)

        var extGuard = 0
        while (nextHeader in IPV6_EXT_HEADERS && extGuard < 6) {
            if (offset + 2 > maxEnd) return null
            val currentNext = buffer[offset].toInt() and 0xFF
            val extLen = if (nextHeader == 44) 8 else ((buffer[offset + 1].toInt() and 0xFF) + 1) * 8
            if (offset + extLen > maxEnd) return null
            offset += extLen
            nextHeader = currentNext
            extGuard++
        }

        return parseTransport(
            buffer = buffer,
            ipVersion = 6,
            protocol = nextHeader,
            ipHeaderLen = offset,
            totalLen = maxEnd,
            srcAddr = src,
            dstAddr = dst
        )
    }

    private fun parseTransport(
        buffer: ByteArray,
        ipVersion: Int,
        protocol: Int,
        ipHeaderLen: Int,
        totalLen: Int,
        srcAddr: ByteArray,
        dstAddr: ByteArray
    ): ParsedPacket? {
        return when (protocol) {
            PROTO_TCP -> {
                if (totalLen < ipHeaderLen + TCP_HEADER_MIN_LEN) return null
                val srcPort = readU16(buffer, ipHeaderLen)
                val dstPort = readU16(buffer, ipHeaderLen + 2)
                val seq = readU32(buffer, ipHeaderLen + 4)
                val ack = readU32(buffer, ipHeaderLen + 8)
                val dataOffsetBytes = ((buffer[ipHeaderLen + 12].toInt() ushr 4) and 0x0F) * 4
                if (dataOffsetBytes < TCP_HEADER_MIN_LEN || totalLen < ipHeaderLen + dataOffsetBytes) {
                    return null
                }
                val flags = buffer[ipHeaderLen + 13].toInt() and 0xFF
                val window = readU16(buffer, ipHeaderLen + 14)
                val pOffset = ipHeaderLen + dataOffsetBytes
                val pLen = (totalLen - pOffset).coerceAtLeast(0)
                ParsedPacket(
                    ipVersion = ipVersion,
                    protocol = PROTO_TCP,
                    ipHeaderLength = ipHeaderLen,
                    totalLength = totalLen,
                    srcAddress = srcAddr,
                    dstAddress = dstAddr,
                    srcPort = srcPort,
                    dstPort = dstPort,
                    transportHeaderLength = dataOffsetBytes,
                    tcpSeq = seq,
                    tcpAck = ack,
                    tcpFlags = flags,
                    tcpWindow = window,
                    payloadOffset = pOffset,
                    payloadLength = pLen
                )
            }
            PROTO_UDP -> {
                if (totalLen < ipHeaderLen + UDP_HEADER_LEN) return null
                val srcPort = readU16(buffer, ipHeaderLen)
                val dstPort = readU16(buffer, ipHeaderLen + 2)
                val udpLen = readU16(buffer, ipHeaderLen + 4)
                val effectiveUdpLen = if (udpLen >= UDP_HEADER_LEN && ipHeaderLen + udpLen <= totalLen) {
                    udpLen
                } else {
                    totalLen - ipHeaderLen
                }
                val pOffset = ipHeaderLen + UDP_HEADER_LEN
                val pLen = (effectiveUdpLen - UDP_HEADER_LEN).coerceAtLeast(0)
                ParsedPacket(
                    ipVersion = ipVersion,
                    protocol = PROTO_UDP,
                    ipHeaderLength = ipHeaderLen,
                    totalLength = totalLen,
                    srcAddress = srcAddr,
                    dstAddress = dstAddr,
                    srcPort = srcPort,
                    dstPort = dstPort,
                    transportHeaderLength = UDP_HEADER_LEN,
                    payloadOffset = pOffset,
                    payloadLength = pLen
                )
            }
            else -> null
        }
    }

    /**
     * Builds a complete IPv4 or IPv6 UDP response packet ready to write into the TUN fd.
     */
    fun buildUdpPacket(
        ipVersion: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size - payloadOffset
    ): ByteArray {
        val ipHeaderLen = if (ipVersion == 6) IPV6_HEADER_LEN else IPV4_HEADER_MIN_LEN
        val udpLen = UDP_HEADER_LEN + payloadLength
        val totalLen = ipHeaderLen + udpLen
        val packet = ByteArray(totalLen)

        if (ipVersion == 6) {
            writeIpv6Header(packet, udpLen, PROTO_UDP, srcIp, dstIp)
        } else {
            writeIpv4Header(packet, totalLen, PROTO_UDP, srcIp, dstIp)
        }

        writeU16(packet, ipHeaderLen, srcPort)
        writeU16(packet, ipHeaderLen + 2, dstPort)
        writeU16(packet, ipHeaderLen + 4, udpLen)
        writeU16(packet, ipHeaderLen + 6, 0)
        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, packet, ipHeaderLen + UDP_HEADER_LEN, payloadLength)
        }

        val csum = computeTransportChecksum(
            ipVersion = ipVersion,
            protocol = PROTO_UDP,
            srcIp = srcIp,
            dstIp = dstIp,
            packet = packet,
            transportOffset = ipHeaderLen,
            transportLength = udpLen
        )
        // RFC 768: UDP checksum of 0 must be transmitted as 0xFFFF.
        writeU16(packet, ipHeaderLen + 6, if (csum == 0) 0xFFFF else csum)
        return packet
    }

    /**
     * Builds a complete IPv4 or IPv6 TCP packet (SYN-ACK, ACK, PSH+ACK, FIN+ACK, RST)
     * ready to write into the TUN fd. Optionally encodes a 4-byte TCP MSS option
     * (used on SYN-ACK to prevent fragmentation across 464XLAT/CLAT and PPPoE links).
     */
    fun buildTcpPacket(
        ipVersion: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        windowSize: Int = 65535,
        payload: ByteArray = EMPTY_BYTES,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size - payloadOffset,
        mss: Int? = null
    ): ByteArray {
        val ipHeaderLen = if (ipVersion == 6) IPV6_HEADER_LEN else IPV4_HEADER_MIN_LEN
        val optionsLen = if (mss != null) 4 else 0
        val tcpHeaderLen = TCP_HEADER_MIN_LEN + optionsLen
        val tcpLen = tcpHeaderLen + payloadLength
        val totalLen = ipHeaderLen + tcpLen
        val packet = ByteArray(totalLen)

        if (ipVersion == 6) {
            writeIpv6Header(packet, tcpLen, PROTO_TCP, srcIp, dstIp)
        } else {
            writeIpv4Header(packet, totalLen, PROTO_TCP, srcIp, dstIp)
        }

        writeU16(packet, ipHeaderLen, srcPort)
        writeU16(packet, ipHeaderLen + 2, dstPort)
        writeU32(packet, ipHeaderLen + 4, seqNum)
        writeU32(packet, ipHeaderLen + 8, ackNum)
        packet[ipHeaderLen + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
        packet[ipHeaderLen + 13] = (flags and 0xFF).toByte()
        writeU16(packet, ipHeaderLen + 14, windowSize.coerceIn(0, 65535))
        writeU16(packet, ipHeaderLen + 16, 0) // checksum placeholder
        writeU16(packet, ipHeaderLen + 18, 0) // urgent pointer

        if (mss != null) {
            packet[ipHeaderLen + 20] = 2 // Kind: MSS
            packet[ipHeaderLen + 21] = 4 // Length: 4 bytes
            writeU16(packet, ipHeaderLen + 22, mss.coerceIn(536, 1460))
        }

        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, packet, ipHeaderLen + tcpHeaderLen, payloadLength)
        }

        val csum = computeTransportChecksum(
            ipVersion = ipVersion,
            protocol = PROTO_TCP,
            srcIp = srcIp,
            dstIp = dstIp,
            packet = packet,
            transportOffset = ipHeaderLen,
            transportLength = tcpLen
        )
        writeU16(packet, ipHeaderLen + 16, csum)
        return packet
    }

    /**
     * Builds an ICMPv4 Destination Unreachable / Port Unreachable (type 3, code 3) or
     * ICMPv6 Port Unreachable (type 1, code 4) packet in response to a rejected UDP packet
     * so browsers and YouTube fall back immediately from QUIC (UDP:443) or IPv6 to TCP/IPv4.
     */
    fun buildIcmpPortUnreachable(
        originalPacket: ByteArray,
        originalLength: Int,
        ipVersion: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ): ByteArray {
        return if (ipVersion == 6) {
            val quoteLen = originalLength.coerceAtMost(1200)
            val icmpLen = 8 + quoteLen
            val totalLen = IPV6_HEADER_LEN + icmpLen
            val packet = ByteArray(totalLen)
            writeIpv6Header(packet, icmpLen, PROTO_ICMPV6, srcIp, dstIp)
            packet[IPV6_HEADER_LEN] = 1 // Type: Destination Unreachable
            packet[IPV6_HEADER_LEN + 1] = 4 // Code: Port Unreachable
            writeU16(packet, IPV6_HEADER_LEN + 2, 0) // Checksum placeholder
            writeU32(packet, IPV6_HEADER_LEN + 4, 0) // Unused
            System.arraycopy(originalPacket, 0, packet, IPV6_HEADER_LEN + 8, quoteLen)
            val csum = computeTransportChecksum(
                ipVersion = 6,
                protocol = PROTO_ICMPV6,
                srcIp = srcIp,
                dstIp = dstIp,
                packet = packet,
                transportOffset = IPV6_HEADER_LEN,
                transportLength = icmpLen
            )
            writeU16(packet, IPV6_HEADER_LEN + 2, csum)
            packet
        } else {
            val origHeaderLen = (originalPacket[0].toInt() and 0x0F) * 4
            val quoteLen = originalLength.coerceAtMost(origHeaderLen + 8)
            val icmpLen = 8 + quoteLen
            val totalLen = IPV4_HEADER_MIN_LEN + icmpLen
            val packet = ByteArray(totalLen)
            writeIpv4Header(packet, totalLen, PROTO_ICMP, srcIp, dstIp)
            packet[IPV4_HEADER_MIN_LEN] = 3 // Type: Destination Unreachable
            packet[IPV4_HEADER_MIN_LEN + 1] = 3 // Code: Port Unreachable
            writeU16(packet, IPV4_HEADER_MIN_LEN + 2, 0) // Checksum placeholder
            writeU32(packet, IPV4_HEADER_MIN_LEN + 4, 0) // Unused
            System.arraycopy(originalPacket, 0, packet, IPV4_HEADER_MIN_LEN + 8, quoteLen)
            val csum = onesComplementChecksum(packet, IPV4_HEADER_MIN_LEN, icmpLen)
            writeU16(packet, IPV4_HEADER_MIN_LEN + 2, csum)
            packet
        }
    }

    /**
     * Signed RFC 793 wrap-safe comparison between two 32-bit TCP sequence numbers.
     * Negative if [a] precedes [b], zero if equal, positive if [a] follows [b].
     */
    fun seqDiff(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

    private fun writeIpv4Header(
        packet: ByteArray,
        totalLen: Int,
        protocol: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        packet[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
        packet[1] = 0x00
        writeU16(packet, 2, totalLen)
        writeU16(packet, 4, 0) // Identification
        writeU16(packet, 6, 0x4000) // Don't Fragment
        packet[8] = 64.toByte() // TTL
        packet[9] = protocol.toByte()
        writeU16(packet, 10, 0) // Header checksum placeholder
        System.arraycopy(srcIp, 0, packet, 12, 4)
        System.arraycopy(dstIp, 0, packet, 16, 4)
        val csum = onesComplementChecksum(packet, 0, IPV4_HEADER_MIN_LEN)
        writeU16(packet, 10, csum)
    }

    private fun writeIpv6Header(
        packet: ByteArray,
        payloadLen: Int,
        nextHeader: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        packet[0] = 0x60.toByte() // Version 6
        packet[1] = 0x00
        packet[2] = 0x00
        packet[3] = 0x00
        writeU16(packet, 4, payloadLen)
        packet[6] = nextHeader.toByte()
        packet[7] = 64.toByte() // Hop limit
        System.arraycopy(srcIp, 0, packet, 8, 16)
        System.arraycopy(dstIp, 0, packet, 24, 16)
    }

    /**
     * Computes standard RFC 1071 one's-complement checksum over [length] bytes starting at [offset].
     */
    fun onesComplementChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    /**
     * Computes TCP/UDP checksum including the IPv4 or IPv6 pseudo-header.
     */
    fun computeTransportChecksum(
        ipVersion: Int,
        protocol: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
        packet: ByteArray,
        transportOffset: Int,
        transportLength: Int
    ): Int {
        var sum = 0L
        sum += sumBytes(srcIp)
        sum += sumBytes(dstIp)
        if (ipVersion == 6) {
            sum += (transportLength ushr 16) and 0xFFFF
            sum += transportLength and 0xFFFF
            sum += protocol and 0xFF
        } else {
            sum += protocol and 0xFF
            sum += transportLength and 0xFFFF
        }

        var i = transportOffset
        val end = transportOffset + transportLength
        while (i + 1 < end) {
            sum += ((packet[i].toInt() and 0xFF) shl 8) or (packet[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (packet[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun sumBytes(bytes: ByteArray): Long {
        var sum = 0L
        var i = 0
        while (i + 1 < bytes.size) {
            sum += ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < bytes.size) {
            sum += (bytes[i].toInt() and 0xFF) shl 8
        }
        return sum
    }

    fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)

    fun writeU16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    fun writeU32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = ((value ushr 24) and 0xFFL).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
        data[offset + 3] = (value and 0xFFL).toByte()
    }

    val EMPTY_BYTES = ByteArray(0)
}
