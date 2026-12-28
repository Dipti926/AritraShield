package com.aritrashield.app.network

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class IpPacketParserTest {

    @Test
    fun `build and parse IPv4 UDP packet round-trips accurately`() {
        val src = InetAddress.getByName("10.0.0.2").address
        val dst = InetAddress.getByName("1.1.1.1").address
        val payload = "hello-dual-net".toByteArray(Charsets.UTF_8)

        val packet = IpPacketParser.buildUdpPacket(
            ipVersion = 4,
            srcIp = src,
            dstIp = dst,
            srcPort = 54321,
            dstPort = 53,
            payload = payload
        )

        val parsed = IpPacketParser.parse(packet)
        assertNotNull(parsed)
        parsed!!
        assertEquals(4, parsed.ipVersion)
        assertTrue(parsed.isUdp)
        assertFalse(parsed.isTcp)
        assertArrayEquals(src, parsed.srcAddress)
        assertArrayEquals(dst, parsed.dstAddress)
        assertEquals(54321, parsed.srcPort)
        assertEquals(53, parsed.dstPort)
        assertEquals(payload.size, parsed.payloadLength)
        assertArrayEquals(
            payload,
            packet.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLength)
        )
        // Verify IPv4 header checksum validates to 0
        assertEquals(0, IpPacketParser.onesComplementChecksum(packet, 0, IpPacketParser.IPV4_HEADER_MIN_LEN))
    }

    @Test
    fun `build and parse IPv6 TCP SYN-ACK packet round-trips accurately`() {
        val src = InetAddress.getByName("2606:4700:4700::1111").address
        val dst = InetAddress.getByName("fd00::2").address
        val payload = "ping".toByteArray(Charsets.UTF_8)

        val packet = IpPacketParser.buildTcpPacket(
            ipVersion = 6,
            srcIp = src,
            dstIp = dst,
            srcPort = 443,
            dstPort = 49152,
            seqNum = 0x12345678L,
            ackNum = 0x87654321L,
            flags = IpPacketParser.TCP_FLAG_SYN or IpPacketParser.TCP_FLAG_ACK,
            windowSize = 32768,
            payload = payload
        )

        val parsed = IpPacketParser.parse(packet)
        assertNotNull(parsed)
        parsed!!
        assertEquals(6, parsed.ipVersion)
        assertTrue(parsed.isTcp)
        assertTrue(parsed.isSyn)
        assertTrue(parsed.isAck)
        assertFalse(parsed.isFin)
        assertFalse(parsed.isRst)
        assertArrayEquals(src, parsed.srcAddress)
        assertArrayEquals(dst, parsed.dstAddress)
        assertEquals(443, parsed.srcPort)
        assertEquals(49152, parsed.dstPort)
        assertEquals(0x12345678L, parsed.tcpSeq)
        assertEquals(0x87654321L, parsed.tcpAck)
        assertEquals(32768, parsed.tcpWindow)
        assertEquals(payload.size, parsed.payloadLength)
        assertArrayEquals(
            payload,
            packet.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLength)
        )
    }

    @Test
    fun `truncated or unknown packets return null`() {
        assertNull(IpPacketParser.parse(ByteArray(0)))
        assertNull(IpPacketParser.parse(ByteArray(10) { 0x45 }))
        assertNull(IpPacketParser.parse(ByteArray(40) { 0x70 })) // invalid IP version 7
    }

    @Test
    fun `TCP SYN-ACK encodes MSS option accurately`() {
        val src = InetAddress.getByName("1.1.1.1").address
        val dst = InetAddress.getByName("10.0.0.2").address

        val packet = IpPacketParser.buildTcpPacket(
            ipVersion = 4,
            srcIp = src,
            dstIp = dst,
            srcPort = 443,
            dstPort = 51234,
            seqNum = 1000L,
            ackNum = 2001L,
            flags = IpPacketParser.TCP_FLAG_SYN or IpPacketParser.TCP_FLAG_ACK,
            mss = 1360
        )

        val parsed = IpPacketParser.parse(packet)
        assertNotNull(parsed)
        parsed!!
        assertEquals(24, parsed.transportHeaderLength)
        assertEquals(2, packet[20 + 20].toInt() and 0xFF) // Kind: MSS
        assertEquals(4, packet[20 + 21].toInt() and 0xFF) // Length: 4
        assertEquals(1360, IpPacketParser.readU16(packet, 20 + 22))
        assertEquals(0, IpPacketParser.onesComplementChecksum(packet, 0, IpPacketParser.IPV4_HEADER_MIN_LEN))
    }

    @Test
    fun `ICMPv4 and ICMPv6 Port Unreachable packets have valid headers and checksums`() {
        val clientV4 = InetAddress.getByName("10.0.0.2").address
        val serverV4 = InetAddress.getByName("142.250.190.46").address
        val udpV4 = IpPacketParser.buildUdpPacket(4, clientV4, serverV4, 55000, 443, ByteArray(12))

        val icmpV4 = IpPacketParser.buildIcmpPortUnreachable(udpV4, udpV4.size, 4, serverV4, clientV4)
        assertEquals(IpPacketParser.PROTO_ICMP, icmpV4[9].toInt() and 0xFF)
        assertEquals(3, icmpV4[20].toInt() and 0xFF) // Type 3: Destination Unreachable
        assertEquals(3, icmpV4[21].toInt() and 0xFF) // Code 3: Port Unreachable
        assertEquals(0, IpPacketParser.onesComplementChecksum(icmpV4, 20, icmpV4.size - 20))

        val clientV6 = InetAddress.getByName("fd00::2").address
        val serverV6 = InetAddress.getByName("2606:4700:4700::1111").address
        val udpV6 = IpPacketParser.buildUdpPacket(6, clientV6, serverV6, 55000, 443, ByteArray(12))

        val icmpV6 = IpPacketParser.buildIcmpPortUnreachable(udpV6, udpV6.size, 6, serverV6, clientV6)
        assertEquals(IpPacketParser.PROTO_ICMPV6, icmpV6[6].toInt() and 0xFF)
        assertEquals(1, icmpV6[40].toInt() and 0xFF) // Type 1: Destination Unreachable
        assertEquals(4, icmpV6[41].toInt() and 0xFF) // Code 4: Port Unreachable
    }

    @Test
    fun `seqDiff handles 32-bit unsigned wraparound`() {
        assertEquals(0, IpPacketParser.seqDiff(100L, 100L))
        assertTrue(IpPacketParser.seqDiff(10L, 0xFFFFFFF6L) > 0)
        assertTrue(IpPacketParser.seqDiff(0xFFFFFFF6L, 10L) < 0)
    }
}
