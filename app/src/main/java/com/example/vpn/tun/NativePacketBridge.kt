package com.example.vpn.tun

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

object NativePacketBridge {
    const val META_IHL_BYTES = 0
    const val META_TOTAL_LENGTH = 1
    const val META_PROTOCOL = 2
    const val META_SRC_IP_BITS = 3
    const val META_DST_IP_BITS = 4
    const val META_SRC_PORT = 5
    const val META_DST_PORT = 6
    const val META_TRANSPORT_HEADER_LEN = 7
    const val META_FLAGS = 8
    const val META_WINDOW_SIZE = 9
    const val META_PAYLOAD_OFFSET = 10
    const val META_PAYLOAD_LENGTH = 11
    const val META_ARRAY_SIZE = 12

    const val SEQ_INDEX = 0
    const val ACK_INDEX = 1
    const val SEQ_ACK_ARRAY_SIZE = 2

    val isNativeAvailable: Boolean = try {
        System.loadLibrary("aio_native")
        true
    } catch (_: Throwable) {
        false
    }

    private val fallbackIpIdCounter = AtomicInteger(1)

    @JvmStatic
    private external fun nativeParsePacket(
        directBuffer: ByteBuffer,
        length: Int,
        outMeta: IntArray,
        outSeqAck: LongArray
    ): Int

    @JvmStatic
    private external fun nativeComputeIpv4Checksum(
        directBuffer: ByteBuffer,
        offset: Int,
        length: Int
    ): Int

    @JvmStatic
    private external fun nativeComputeTcpChecksum(
        srcIpBits: Int,
        dstIpBits: Int,
        directBuffer: ByteBuffer,
        transportOffset: Int,
        transportLength: Int
    ): Int

    @JvmStatic
    private external fun nativeComputeUdpChecksum(
        srcIpBits: Int,
        dstIpBits: Int,
        directBuffer: ByteBuffer,
        transportOffset: Int,
        transportLength: Int
    ): Int

    @JvmStatic
    private external fun nativeBuildTcpPacket(
        outDirectBuffer: ByteBuffer,
        srcIpBits: Int,
        dstIpBits: Int,
        srcPort: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        windowSize: Int,
        payload: ByteArray?,
        payloadOffset: Int,
        payloadLength: Int,
        mssOption: Int
    ): Int

    @JvmStatic
    private external fun nativeBuildUdpPacket(
        outDirectBuffer: ByteBuffer,
        srcIpBits: Int,
        dstIpBits: Int,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray?,
        payloadOffset: Int,
        payloadLength: Int
    ): Int

    /**
     * Parses an IPv4 + TCP/UDP packet residing in [directBuffer] bytes `[0, length)` into
     * caller-provided reusable arrays [outMeta] (length >= 12) and [outSeqAck] (length >= 2).
     * Returns >= 0 on valid IPv4 packet (1 for TCP/UDP, 0 for other IPv4 protocols), or -1 if invalid.
     */
    fun parsePacket(
        directBuffer: ByteBuffer,
        length: Int,
        outMeta: IntArray,
        outSeqAck: LongArray
    ): Int {
        if (outMeta.size < META_ARRAY_SIZE || outSeqAck.size < SEQ_ACK_ARRAY_SIZE || length < 20) {
            return -1
        }
        if (isNativeAvailable && directBuffer.isDirect) {
            return nativeParsePacket(directBuffer, length, outMeta, outSeqAck)
        }
        return parsePacketKotlinFallback(directBuffer, length, outMeta, outSeqAck)
    }

    fun computeIpv4Checksum(
        directBuffer: ByteBuffer,
        offset: Int,
        length: Int
    ): Int {
        if (offset < 0 || length <= 0 || offset + length > directBuffer.capacity()) return 0
        if (isNativeAvailable && directBuffer.isDirect) {
            return nativeComputeIpv4Checksum(directBuffer, offset, length)
        }
        val tmp = ByteArray(length)
        val savedPos = directBuffer.position()
        val savedLimit = directBuffer.limit()
        try {
            directBuffer.limit(directBuffer.capacity())
            directBuffer.position(offset)
            directBuffer.get(tmp, 0, length)
        } finally {
            directBuffer.limit(savedLimit)
            directBuffer.position(savedPos)
        }
        return IpPacketParser.computeChecksum(tmp, 0, length)
    }

    fun computeTcpChecksum(
        srcIpBits: Int,
        dstIpBits: Int,
        directBuffer: ByteBuffer,
        transportOffset: Int,
        transportLength: Int
    ): Int {
        if (transportOffset < 0 || transportLength < 0 || transportOffset + transportLength > directBuffer.capacity()) {
            return 0
        }
        if (isNativeAvailable && directBuffer.isDirect) {
            return nativeComputeTcpChecksum(srcIpBits, dstIpBits, directBuffer, transportOffset, transportLength)
        }
        return computeTransportChecksumFallback(
            srcIpBits,
            dstIpBits,
            IpPacketParser.PROTO_TCP,
            directBuffer,
            transportOffset,
            transportLength
        )
    }

    fun computeUdpChecksum(
        srcIpBits: Int,
        dstIpBits: Int,
        directBuffer: ByteBuffer,
        transportOffset: Int,
        transportLength: Int
    ): Int {
        if (transportOffset < 0 || transportLength < 0 || transportOffset + transportLength > directBuffer.capacity()) {
            return 0
        }
        if (isNativeAvailable && directBuffer.isDirect) {
            return nativeComputeUdpChecksum(srcIpBits, dstIpBits, directBuffer, transportOffset, transportLength)
        }
        return computeTransportChecksumFallback(
            srcIpBits,
            dstIpBits,
            IpPacketParser.PROTO_UDP,
            directBuffer,
            transportOffset,
            transportLength
        )
    }

    /**
     * Builds a complete IPv4/TCP packet directly into [outDirectBuffer] starting at index 0.
     * Returns the total packet byte length, or -1 if invalid or out of capacity.
     */
    fun buildTcpPacket(
        outDirectBuffer: ByteBuffer,
        srcIpBits: Int,
        dstIpBits: Int,
        srcPort: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        windowSize: Int = 65535,
        payload: ByteArray? = null,
        payloadOffset: Int = 0,
        payloadLength: Int = payload?.size ?: 0,
        mssOption: Int = 0
    ): Int {
        if (payloadLength < 0 || payloadOffset < 0) return -1
        if (payloadLength > 0 && (payload == null || payloadOffset + payloadLength > payload.size)) return -1
        if (isNativeAvailable && outDirectBuffer.isDirect) {
            return nativeBuildTcpPacket(
                outDirectBuffer = outDirectBuffer,
                srcIpBits = srcIpBits,
                dstIpBits = dstIpBits,
                srcPort = srcPort,
                dstPort = dstPort,
                seqNum = seqNum,
                ackNum = ackNum,
                flags = flags,
                windowSize = windowSize,
                payload = payload,
                payloadOffset = payloadOffset,
                payloadLength = payloadLength,
                mssOption = mssOption
            )
        }
        val packet = IpPacketParser.buildIpv4TcpPacket(
            srcIpBytes = ipBitsToBytes(srcIpBits),
            dstIpBytes = ipBitsToBytes(dstIpBits),
            srcPort = srcPort,
            dstPort = dstPort,
            seqNum = seqNum,
            ackNum = ackNum,
            flags = flags,
            windowSize = windowSize,
            payload = payload ?: EMPTY_BYTES,
            payloadLength = payloadLength,
            payloadOffset = payloadOffset,
            mssOption = mssOption.takeIf { it > 0 }
        )
        if (packet.size > outDirectBuffer.capacity()) return -1
        outDirectBuffer.clear()
        outDirectBuffer.put(packet)
        return packet.size
    }

    /**
     * Builds a complete IPv4/UDP packet directly into [outDirectBuffer] starting at index 0.
     * Returns the total packet byte length, or -1 if invalid or out of capacity.
     */
    fun buildUdpPacket(
        outDirectBuffer: ByteBuffer,
        srcIpBits: Int,
        dstIpBits: Int,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray?,
        payloadOffset: Int = 0,
        payloadLength: Int = payload?.size ?: 0
    ): Int {
        if (payloadLength < 0 || payloadOffset < 0) return -1
        if (payloadLength > 0 && (payload == null || payloadOffset + payloadLength > payload.size)) return -1
        if (isNativeAvailable && outDirectBuffer.isDirect) {
            return nativeBuildUdpPacket(
                outDirectBuffer = outDirectBuffer,
                srcIpBits = srcIpBits,
                dstIpBits = dstIpBits,
                srcPort = srcPort,
                dstPort = dstPort,
                payload = payload,
                payloadOffset = payloadOffset,
                payloadLength = payloadLength
            )
        }
        val slice = when {
            payloadLength == 0 || payload == null -> EMPTY_BYTES
            payloadOffset == 0 && payloadLength == payload.size -> payload
            else -> payload.copyOfRange(payloadOffset, payloadOffset + payloadLength)
        }
        val packet = IpPacketParser.buildIpv4UdpPacket(
            srcIpBytes = ipBitsToBytes(srcIpBits),
            dstIpBytes = ipBitsToBytes(dstIpBits),
            srcPort = srcPort,
            dstPort = dstPort,
            payload = slice,
            payloadLength = payloadLength
        )
        if (packet.size > outDirectBuffer.capacity()) return -1
        outDirectBuffer.clear()
        outDirectBuffer.put(packet)
        return packet.size
    }

    fun ipBitsToBytes(ipBits: Int): ByteArray = byteArrayOf(
        ((ipBits ushr 24) and 0xFF).toByte(),
        ((ipBits ushr 16) and 0xFF).toByte(),
        ((ipBits ushr 8) and 0xFF).toByte(),
        (ipBits and 0xFF).toByte()
    )

    fun ipBitsToString(ipBits: Int): String =
        "${(ipBits ushr 24) and 0xFF}.${(ipBits ushr 16) and 0xFF}.${(ipBits ushr 8) and 0xFF}.${ipBits and 0xFF}"

    fun ipBytesToBits(bytes: ByteArray): Int =
        ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)

    fun ipStringToBits(ip: String): Int = ipBytesToBits(IpPacketParser.ipStringToBytes(ip))

    private fun parsePacketKotlinFallback(
        directBuffer: ByteBuffer,
        length: Int,
        outMeta: IntArray,
        outSeqAck: LongArray
    ): Int {
        if (length > directBuffer.capacity()) return -1
        val raw = ByteArray(length)
        val savedPos = directBuffer.position()
        val savedLimit = directBuffer.limit()
        try {
            directBuffer.limit(directBuffer.capacity())
            directBuffer.position(0)
            directBuffer.get(raw, 0, length)
        } finally {
            directBuffer.limit(savedLimit)
            directBuffer.position(savedPos)
        }

        val ip = IpPacketParser.parseIpv4(raw, length) ?: return -1
        val srcIpBits = ipBytesToBits(ip.srcIpBytes)
        val dstIpBits = ipBytesToBits(ip.dstIpBytes)

        outMeta[META_IHL_BYTES] = ip.ihlBytes
        outMeta[META_TOTAL_LENGTH] = ip.totalLength
        outMeta[META_PROTOCOL] = ip.protocol
        outMeta[META_SRC_IP_BITS] = srcIpBits
        outMeta[META_DST_IP_BITS] = dstIpBits
        outMeta[META_SRC_PORT] = 0
        outMeta[META_DST_PORT] = 0
        outMeta[META_TRANSPORT_HEADER_LEN] = 0
        outMeta[META_FLAGS] = 0
        outMeta[META_WINDOW_SIZE] = 0
        outMeta[META_PAYLOAD_OFFSET] = ip.ihlBytes
        outMeta[META_PAYLOAD_LENGTH] = (ip.totalLength - ip.ihlBytes).coerceAtLeast(0)
        outSeqAck[SEQ_INDEX] = 0L
        outSeqAck[ACK_INDEX] = 0L

        return when (ip.protocol) {
            IpPacketParser.PROTO_TCP -> {
                val tcp = IpPacketParser.parseTcp(raw, ip) ?: return -1
                outMeta[META_SRC_PORT] = tcp.srcPort
                outMeta[META_DST_PORT] = tcp.dstPort
                outMeta[META_TRANSPORT_HEADER_LEN] = tcp.headerLengthBytes
                outMeta[META_FLAGS] = tcp.flags
                outMeta[META_WINDOW_SIZE] = tcp.windowSize
                outMeta[META_PAYLOAD_OFFSET] = tcp.payloadOffset
                outMeta[META_PAYLOAD_LENGTH] = tcp.payloadLength
                outSeqAck[SEQ_INDEX] = tcp.seqNum
                outSeqAck[ACK_INDEX] = tcp.ackNum
                1
            }
            IpPacketParser.PROTO_UDP -> {
                val udp = IpPacketParser.parseUdp(raw, ip) ?: return -1
                outMeta[META_SRC_PORT] = udp.srcPort
                outMeta[META_DST_PORT] = udp.dstPort
                outMeta[META_TRANSPORT_HEADER_LEN] = 8
                outMeta[META_PAYLOAD_OFFSET] = udp.payloadOffset
                outMeta[META_PAYLOAD_LENGTH] = udp.payloadLength
                1
            }
            else -> 0
        }
    }

    private fun computeTransportChecksumFallback(
        srcIpBits: Int,
        dstIpBits: Int,
        protocol: Int,
        directBuffer: ByteBuffer,
        transportOffset: Int,
        transportLength: Int
    ): Int {
        var sum = 0L
        sum += ((srcIpBits ushr 16) and 0xFFFF).toLong()
        sum += (srcIpBits and 0xFFFF).toLong()
        sum += ((dstIpBits ushr 16) and 0xFFFF).toLong()
        sum += (dstIpBits and 0xFFFF).toLong()
        sum += protocol.toLong()
        sum += transportLength.toLong()

        val savedPos = directBuffer.position()
        val savedLimit = directBuffer.limit()
        try {
            directBuffer.limit(directBuffer.capacity())
            var i = 0
            while (i + 1 < transportLength) {
                val hi = directBuffer.get(transportOffset + i).toInt() and 0xFF
                val lo = directBuffer.get(transportOffset + i + 1).toInt() and 0xFF
                sum += ((hi shl 8) or lo).toLong()
                i += 2
            }
            if (i < transportLength) {
                val hi = directBuffer.get(transportOffset + i).toInt() and 0xFF
                sum += (hi shl 8).toLong()
            }
        } finally {
            directBuffer.limit(savedLimit)
            directBuffer.position(savedPos)
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private val EMPTY_BYTES = ByteArray(0)
}
