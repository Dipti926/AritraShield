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
}
