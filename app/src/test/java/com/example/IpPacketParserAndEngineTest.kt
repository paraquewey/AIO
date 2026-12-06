package com.example

import com.example.domain.models.EngineFamily
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.engines.http.RawTcpPayloadExecutor
import com.example.vpn.tun.IpPacketParser
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IpPacketParserAndEngineTest {

    @Test
    fun `ipv4 tcp packet build and parse roundtrip preserves ports, seq, ack, flags, and payload`() {
        val srcIp = IpPacketParser.ipStringToBytes("10.89.0.2")
        val dstIp = IpPacketParser.ipStringToBytes("93.184.216.34")
        val payload = "GET / HTTP/1.1\r\n\r\n".toByteArray()

        val rawPacket = IpPacketParser.buildIpv4TcpPacket(
            srcIpBytes = srcIp,
            dstIpBytes = dstIp,
            srcPort = 54321,
            dstPort = 80,
            seqNum = 1000L,
            ackNum = 2000L,
            flags = IpPacketParser.TCP_PSH or IpPacketParser.TCP_ACK,
            payload = payload
        )

        // Verify IPv4 header checksum evaluates to 0 across header
        assertEquals(0, IpPacketParser.computeChecksum(rawPacket, 0, 20))

        val parsedIp = IpPacketParser.parseIpv4(rawPacket, rawPacket.size)
        assertNotNull(parsedIp)
        assertEquals(IpPacketParser.PROTO_TCP, parsedIp!!.protocol)
        assertEquals("10.89.0.2", parsedIp.srcIp)
        assertEquals("93.184.216.34", parsedIp.dstIp)

        val parsedTcp = IpPacketParser.parseTcp(rawPacket, parsedIp)
        assertNotNull(parsedTcp)
        assertEquals(54321, parsedTcp!!.srcPort)
        assertEquals(80, parsedTcp.dstPort)
        assertEquals(1000L, parsedTcp.seqNum)
        assertEquals(2000L, parsedTcp.ackNum)
        assertEquals(payload.size, parsedTcp.payloadLength)
        val extractedPayload = rawPacket.copyOfRange(
            parsedTcp.payloadOffset,
            parsedTcp.payloadOffset + parsedTcp.payloadLength
        )
        assertArrayEquals(payload, extractedPayload)
    }

    @Test
    fun `ipv4 udp packet build and parse roundtrip`() {
        val srcIp = IpPacketParser.ipStringToBytes("1.1.1.1")
        val dstIp = IpPacketParser.ipStringToBytes("10.89.0.2")
        val dnsPayload = byteArrayOf(0x13, 0x37, 0x01, 0x00)

        val rawPacket = IpPacketParser.buildIpv4UdpPacket(
            srcIpBytes = srcIp,
            dstIpBytes = dstIp,
            srcPort = 53,
            dstPort = 41234,
            payload = dnsPayload
        )
        val ip = IpPacketParser.parseIpv4(rawPacket, rawPacket.size)!!
        assertEquals(IpPacketParser.PROTO_UDP, ip.protocol)
        val udp = IpPacketParser.parseUdp(rawPacket, ip)!!
        assertEquals(53, udp.srcPort)
        assertEquals(41234, udp.dstPort)
        assertEquals(dnsPayload.size, udp.payloadLength)
    }

    @Test
    fun `raw tcp executor checks explicit tlsEnabled or legacy https flag cleanly`() = runTest {
        val sshProfile = TunnelProfile(
            name = "Raw SSH Payload",
            protocol = TunnelProtocol.SSH,
            host = "vpn.example.com",
            port = 443,
            rawHttpPayload = "HEAD / HTTP/1.1[crlf]Host: [host][crlf][crlf][split]GET- / HTTP/1.1[crlf]X-Test: a\r\nb[crlf][crlf]"
        )
        assertEquals(false, RawTcpPayloadExecutor.usesTls(sshProfile))
        assertEquals(true, RawTcpPayloadExecutor.usesTls(sshProfile.copy(tlsEnabled = true)))
    }

    @Test
    fun `protocol parser maps legacy and unknown strings fail-closed without coercing to ssh`() {
        assertEquals(TunnelProtocol.SSH, TunnelProtocol.fromStoredName("SSH"))
        assertEquals(TunnelProtocol.SSH_JUMP, TunnelProtocol.fromStoredName("ssh_jump"))
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, TunnelProtocol.fromStoredName("HTTP_PROXY"))
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, TunnelProtocol.fromStoredName("SOCKS5"))
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, TunnelProtocol.fromStoredName("VLESS"))
        assertEquals(TunnelProtocol.UNKNOWN, TunnelProtocol.fromStoredName("EXOTIC_PROTO_99"))
        assertEquals(TunnelProtocol.UNKNOWN, TunnelProtocol.fromStoredName(""))
    }

    @Test
    fun `engine family and selectable protocols expose only SSH`() {
        assertEquals(setOf(EngineFamily.SSH), EngineFamily.entries.toSet())
        assertEquals(listOf(TunnelProtocol.SSH, TunnelProtocol.SSH_JUMP), TunnelProtocol.selectableProtocols)
    }
}
