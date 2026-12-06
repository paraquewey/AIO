package com.example

import com.example.data.database.TunnelProfileEntity
import com.example.data.database.toDomain
import com.example.domain.models.EngineFamily
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.engines.http.RawTcpPayloadExecutor
import com.example.vpn.tun.IpPacketParser
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IpPacketParserAndEngineTest {

    private fun legacyEntity(
        id: String,
        protocolName: String,
        tlsEnabled: Boolean = false
    ) = TunnelProfileEntity(
        id = id,
        name = "Legacy $protocolName",
        protocolName = protocolName,
        host = "legacy.example.com",
        port = 443,
        username = "alice",
        authMethodName = "PASSWORD",
        jumpHostEnabled = false,
        jumpHost = "",
        jumpPort = 22,
        jumpUsername = "",
        jumpAuthMethodName = "PASSWORD",
        transportName = "TCP",
        tlsEnabled = tlsEnabled,
        tlsServerName = "",
        tlsAlpn = "http/1.1",
        verifyTlsCertificate = true,
        dnsModeName = "DNS_OVER_HTTPS",
        dnsServer = "1.1.1.1",
        dohUrl = "https://cloudflare-dns.com/dns-query",
        enableIpv6 = false,
        bypassLan = true,
        mtu = 1500,
        splitTunnelModeName = "ALL_APPS",
        splitTunnelPackagesJson = "[]",
        category = "General",
        colorTagHex = 0xFF7B61FFL,
        tagsJson = "[]",
        isFavorite = false,
        lastLatencyMs = null,
        createdAtMillis = 1000L,
        updatedAtMillis = 1000L,
        rawNativeConfigJson = null
    )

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
        assertNull(sshProfile.legacyProtocolName)
        assertFalse(sshProfile.tlsEnabled)
        assertEquals(false, RawTcpPayloadExecutor.usesTls(sshProfile))
        assertEquals(true, RawTcpPayloadExecutor.usesTls(sshProfile.copy(tlsEnabled = true)))
    }

    @Test
    fun `legacy entity toDomain preserves legacyProtocolName and usesTls enables TLS only for HTTPS_PROXY`() {
        val httpsProxy = legacyEntity(id = "leg-https", protocolName = "HTTPS_PROXY", tlsEnabled = false).toDomain()
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, httpsProxy.protocol)
        assertEquals("HTTPS_PROXY", httpsProxy.legacyProtocolName)
        assertFalse(httpsProxy.tlsEnabled)
        assertFalse(httpsProxy.protocol.isSupportedSsh)
        assertTrue(RawTcpPayloadExecutor.usesTls(httpsProxy))

        val httpProxy = legacyEntity(id = "leg-http", protocolName = "HTTP_PROXY", tlsEnabled = false).toDomain()
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, httpProxy.protocol)
        assertEquals("HTTP_PROXY", httpProxy.legacyProtocolName)
        assertFalse(RawTcpPayloadExecutor.usesTls(httpProxy))

        val vless = legacyEntity(id = "leg-vless", protocolName = "VLESS", tlsEnabled = false).toDomain()
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, vless.protocol)
        assertEquals("VLESS", vless.legacyProtocolName)
        assertFalse(RawTcpPayloadExecutor.usesTls(vless))
    }

    @Test
    fun `protocol parser maps legacy and unknown strings fail-closed without coercing to ssh`() {
        assertEquals(TunnelProtocol.SSH, TunnelProtocol.fromStoredName("SSH"))
        assertEquals(TunnelProtocol.SSH_JUMP, TunnelProtocol.fromStoredName("ssh_jump"))
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, TunnelProtocol.fromStoredName("HTTP_PROXY"))
        assertEquals(TunnelProtocol.LEGACY_UNSUPPORTED, TunnelProtocol.fromStoredName("HTTPS_PROXY"))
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

    @Test
    fun `extractIpVersion identifies ipv4, ipv6, unknown versions, and invalid lengths safely`() {
        val ipv4 = ByteArray(20).apply { this[0] = 0x45.toByte() }
        val ipv6 = ByteArray(40).apply { this[0] = 0x60.toByte() }
        val ver0 = ByteArray(20).apply { this[0] = 0x05.toByte() }
        val ver5 = ByteArray(20).apply { this[0] = 0x50.toByte() }
        val ver15 = ByteArray(20).apply { this[0] = 0xF0.toByte() }

        assertEquals(4, IpPacketParser.extractIpVersion(ipv4, ipv4.size))
        assertEquals(6, IpPacketParser.extractIpVersion(ipv6, ipv6.size))
        assertEquals(-1, IpPacketParser.extractIpVersion(ByteArray(0), 0))
        assertEquals(-1, IpPacketParser.extractIpVersion(ByteArray(0), 1))
        assertEquals(0, IpPacketParser.extractIpVersion(ver0, ver0.size))
        assertEquals(5, IpPacketParser.extractIpVersion(ver5, ver5.size))
        assertEquals(15, IpPacketParser.extractIpVersion(ver15, ver15.size))
        assertEquals(-1, IpPacketParser.extractIpVersion(ipv4, 0))
        assertEquals(-1, IpPacketParser.extractIpVersion(ipv4, -1))
        assertEquals(-1, IpPacketParser.extractIpVersion(ipv4, ipv4.size + 1))
    }

    @Test
    fun `parseIpv6Header validates bounds, version 6, and extracts payloadLength and nextHeader`() {
        val validIpv6 = ByteArray(48).apply {
            this[0] = 0x60.toByte()
            this[4] = 0x00
            this[5] = 0x08 // payloadLength = 8
            this[6] = IpPacketParser.PROTO_UDP.toByte()
        }
        val parsed = IpPacketParser.parseIpv6Header(validIpv6, validIpv6.size)
        assertNotNull(parsed)
        assertEquals(8, parsed!!.payloadLength)
        assertEquals(IpPacketParser.PROTO_UDP, parsed.nextHeader)

        val exact40 = ByteArray(40).apply {
            this[0] = 0x6F.toByte()
            this[4] = 0x01
            this[5] = 0x00 // payloadLength = 256
            this[6] = IpPacketParser.PROTO_TCP.toByte()
        }
        val parsed40 = IpPacketParser.parseIpv6Header(exact40, 40)
        assertNotNull(parsed40)
        assertEquals(256, parsed40!!.payloadLength)
        assertEquals(IpPacketParser.PROTO_TCP, parsed40.nextHeader)

        val truncated39 = ByteArray(39).apply { this[0] = 0x60.toByte() }
        assertNull(IpPacketParser.parseIpv6Header(truncated39, truncated39.size))

        val ipv4Packet = ByteArray(40).apply { this[0] = 0x45.toByte() }
        assertNull(IpPacketParser.parseIpv6Header(ipv4Packet, ipv4Packet.size))

        val smallIpv6 = ByteArray(40).apply { this[0] = 0x60.toByte() }
        assertNull(IpPacketParser.parseIpv6Header(smallIpv6, smallIpv6.size + 1))
        assertNull(IpPacketParser.parseIpv6Header(smallIpv6, 39))

        // Buffer has 60 bytes of valid header, but length=20 must strictly prevent reading beyond 20 bytes
        val buffer60 = ByteArray(60).apply {
            this[0] = 0x60.toByte()
            this[4] = 0x00
            this[5] = 0x14
            this[6] = IpPacketParser.PROTO_TCP.toByte()
        }
        assertNull(IpPacketParser.parseIpv6Header(buffer60, 20))
    }
}
