#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>

namespace {

constexpr int32_t kProtoIcmp = 1;
constexpr int32_t kProtoTcp = 6;
constexpr int32_t kProtoUdp = 17;

// outMeta indices (must match NativePacketBridge.kt)
constexpr int META_IHL_BYTES = 0;
constexpr int META_TOTAL_LENGTH = 1;
constexpr int META_PROTOCOL = 2;
constexpr int META_SRC_IP_BITS = 3;
constexpr int META_DST_IP_BITS = 4;
constexpr int META_SRC_PORT = 5;
constexpr int META_DST_PORT = 6;
constexpr int META_TRANSPORT_HEADER_LEN = 7;
constexpr int META_FLAGS = 8;
constexpr int META_WINDOW_SIZE = 9;
constexpr int META_PAYLOAD_OFFSET = 10;
constexpr int META_PAYLOAD_LENGTH = 11;
constexpr int META_SIZE = 12;

// outSeqAck indices
constexpr int SEQ_INDEX = 0;
constexpr int ACK_INDEX = 1;
constexpr int SEQ_ACK_SIZE = 2;

std::atomic<uint16_t> g_ip_id_counter{1};

inline uint16_t read_u16_be(const uint8_t* p) {
    return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | static_cast<uint16_t>(p[1]));
}

inline uint32_t read_u32_be(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) |
           static_cast<uint32_t>(p[3]);
}

inline int32_t read_i32_be(const uint8_t* p) {
    return static_cast<int32_t>(read_u32_be(p));
}

inline void write_u16_be(uint8_t* p, uint16_t value) {
    p[0] = static_cast<uint8_t>((value >> 8) & 0xFFu);
    p[1] = static_cast<uint8_t>(value & 0xFFu);
}

inline void write_u32_be(uint8_t* p, uint32_t value) {
    p[0] = static_cast<uint8_t>((value >> 24) & 0xFFu);
    p[1] = static_cast<uint8_t>((value >> 16) & 0xFFu);
    p[2] = static_cast<uint8_t>((value >> 8) & 0xFFu);
    p[3] = static_cast<uint8_t>(value & 0xFFu);
}

inline void write_i32_be(uint8_t* p, int32_t value) {
    write_u32_be(p, static_cast<uint32_t>(value));
}

inline uint16_t fold_checksum(uint64_t sum) {
    while ((sum >> 16) != 0ULL) {
        sum = (sum & 0xFFFFULL) + (sum >> 16);
    }
    return static_cast<uint16_t>((~sum) & 0xFFFFULL);
}

uint16_t compute_ipv4_checksum(const uint8_t* data, int32_t length) {
    if (data == nullptr || length <= 0) return 0;
    uint64_t sum = 0;
    int32_t i = 0;
    while (i + 1 < length) {
        sum += read_u16_be(data + i);
        i += 2;
    }
    if (i < length) {
        sum += static_cast<uint64_t>(data[i]) << 8;
    }
    return fold_checksum(sum);
}

uint16_t compute_transport_checksum(
    uint32_t src_ip_be,
    uint32_t dst_ip_be,
    uint8_t protocol,
    const uint8_t* transport_data,
    int32_t transport_length
) {
    if (transport_data == nullptr || transport_length < 0) return 0;
    uint64_t sum = 0;
    sum += (src_ip_be >> 16) & 0xFFFFu;
    sum += src_ip_be & 0xFFFFu;
    sum += (dst_ip_be >> 16) & 0xFFFFu;
    sum += dst_ip_be & 0xFFFFu;
    sum += static_cast<uint64_t>(protocol);
    sum += static_cast<uint64_t>(transport_length);

    int32_t i = 0;
    while (i + 1 < transport_length) {
        sum += read_u16_be(transport_data + i);
        i += 2;
    }
    if (i < transport_length) {
        sum += static_cast<uint64_t>(transport_data[i]) << 8;
    }
    return fold_checksum(sum);
}

inline uint16_t compute_tcp_checksum(
    uint32_t src_ip_be,
    uint32_t dst_ip_be,
    const uint8_t* tcp_segment,
    int32_t segment_length
) {
    return compute_transport_checksum(src_ip_be, dst_ip_be, static_cast<uint8_t>(kProtoTcp), tcp_segment, segment_length);
}

inline uint16_t compute_udp_checksum(
    uint32_t src_ip_be,
    uint32_t dst_ip_be,
    const uint8_t* udp_datagram,
    int32_t datagram_length
) {
    return compute_transport_checksum(src_ip_be, dst_ip_be, static_cast<uint8_t>(kProtoUdp), udp_datagram, datagram_length);
}

int32_t parse_ip_packet(
    const uint8_t* data,
    int32_t length,
    int32_t* out_meta,
    int64_t* out_seq_ack
) {
    if (data == nullptr || length < 20) return -1;

    const uint8_t version_and_ihl = data[0];
    const uint8_t version = static_cast<uint8_t>(version_and_ihl >> 4);
    if (version != 4u) return -1;

    const int32_t ihl_bytes = static_cast<int32_t>(version_and_ihl & 0x0Fu) * 4;
    if (ihl_bytes < 20 || length < ihl_bytes) return -1;

    const int32_t ip_total_len = static_cast<int32_t>(read_u16_be(data + 2));
    const int32_t effective_len = std::min(length, ip_total_len);
    if (effective_len < ihl_bytes) return -1;

    const int32_t protocol = static_cast<int32_t>(data[9]);
    const int32_t src_ip_bits = read_i32_be(data + 12);
    const int32_t dst_ip_bits = read_i32_be(data + 16);

    out_meta[META_IHL_BYTES] = ihl_bytes;
    out_meta[META_TOTAL_LENGTH] = effective_len;
    out_meta[META_PROTOCOL] = protocol;
    out_meta[META_SRC_IP_BITS] = src_ip_bits;
    out_meta[META_DST_IP_BITS] = dst_ip_bits;
    out_meta[META_SRC_PORT] = 0;
    out_meta[META_DST_PORT] = 0;
    out_meta[META_TRANSPORT_HEADER_LEN] = 0;
    out_meta[META_FLAGS] = 0;
    out_meta[META_WINDOW_SIZE] = 0;
    out_meta[META_PAYLOAD_OFFSET] = ihl_bytes;
    out_meta[META_PAYLOAD_LENGTH] = std::max(0, effective_len - ihl_bytes);
    out_seq_ack[SEQ_INDEX] = 0;
    out_seq_ack[ACK_INDEX] = 0;

    if (protocol == kProtoTcp) {
        if (effective_len < ihl_bytes + 20) return -1;
        const uint8_t* tcp = data + ihl_bytes;
        const int32_t src_port = static_cast<int32_t>(read_u16_be(tcp));
        const int32_t dst_port = static_cast<int32_t>(read_u16_be(tcp + 2));
        const uint32_t seq_num = read_u32_be(tcp + 4);
        const uint32_t ack_num = read_u32_be(tcp + 8);
        const int32_t data_offset_bytes = static_cast<int32_t>((tcp[12] & 0xF0u) >> 4) * 4;
        if (data_offset_bytes < 20 || effective_len < ihl_bytes + data_offset_bytes) return -1;

        const int32_t flags = static_cast<int32_t>(tcp[13] & 0x3Fu);
        const int32_t window = static_cast<int32_t>(read_u16_be(tcp + 14));
        const int32_t payload_offset = ihl_bytes + data_offset_bytes;
        const int32_t payload_length = std::max(0, effective_len - payload_offset);

        out_meta[META_SRC_PORT] = src_port;
        out_meta[META_DST_PORT] = dst_port;
        out_meta[META_TRANSPORT_HEADER_LEN] = data_offset_bytes;
        out_meta[META_FLAGS] = flags;
        out_meta[META_WINDOW_SIZE] = window;
        out_meta[META_PAYLOAD_OFFSET] = payload_offset;
        out_meta[META_PAYLOAD_LENGTH] = payload_length;
        out_seq_ack[SEQ_INDEX] = static_cast<int64_t>(seq_num);
        out_seq_ack[ACK_INDEX] = static_cast<int64_t>(ack_num);
        return 1;
    }

    if (protocol == kProtoUdp) {
        if (effective_len < ihl_bytes + 8) return -1;
        const uint8_t* udp = data + ihl_bytes;
        const int32_t src_port = static_cast<int32_t>(read_u16_be(udp));
        const int32_t dst_port = static_cast<int32_t>(read_u16_be(udp + 2));
        const int32_t udp_len = static_cast<int32_t>(read_u16_be(udp + 4));
        const int32_t payload_offset = ihl_bytes + 8;
        const int32_t bounded_end = std::min(effective_len, ihl_bytes + udp_len);
        const int32_t payload_length = std::max(0, bounded_end - payload_offset);

        out_meta[META_SRC_PORT] = src_port;
        out_meta[META_DST_PORT] = dst_port;
        out_meta[META_TRANSPORT_HEADER_LEN] = 8;
        out_meta[META_PAYLOAD_OFFSET] = payload_offset;
        out_meta[META_PAYLOAD_LENGTH] = payload_length;
        return 1;
    }

    if (protocol == kProtoIcmp) {
        return 0;
    }

    return 0;
}

int32_t build_tcp_packet(
    uint8_t* out,
    int32_t out_capacity,
    int32_t src_ip_bits,
    int32_t dst_ip_bits,
    int32_t src_port,
    int32_t dst_port,
    uint32_t seq_num,
    uint32_t ack_num,
    int32_t flags,
    int32_t window_size,
    const uint8_t* payload_ptr,
    int32_t payload_len,
    int32_t mss_option
) {
    if (out == nullptr || payload_len < 0) return -1;
    const int32_t tcp_header_len = (mss_option > 0) ? 24 : 20;
    const int32_t total_len = 20 + tcp_header_len + payload_len;
    if (total_len > out_capacity || total_len > 65535) return -1;

    // IPv4 Header (20 bytes)
    out[0] = 0x45u;
    out[1] = 0x00u;
    write_u16_be(out + 2, static_cast<uint16_t>(total_len));
    const uint16_t ip_id = g_ip_id_counter.fetch_add(1u, std::memory_order_relaxed);
    write_u16_be(out + 4, ip_id);
    write_u16_be(out + 6, 0x4000u); // Don't Fragment
    out[8] = 64u;                     // TTL
    out[9] = static_cast<uint8_t>(kProtoTcp);
    out[10] = 0u;
    out[11] = 0u;
    write_i32_be(out + 12, src_ip_bits);
    write_i32_be(out + 16, dst_ip_bits);

    const uint16_t ip_checksum = compute_ipv4_checksum(out, 20);
    write_u16_be(out + 10, ip_checksum);

    // TCP Header (20 or 24 bytes)
    uint8_t* tcp = out + 20;
    write_u16_be(tcp, static_cast<uint16_t>(src_port & 0xFFFF));
    write_u16_be(tcp + 2, static_cast<uint16_t>(dst_port & 0xFFFF));
    write_u32_be(tcp + 4, seq_num);
    write_u32_be(tcp + 8, ack_num);
    tcp[12] = static_cast<uint8_t>((tcp_header_len / 4) << 4);
    tcp[13] = static_cast<uint8_t>(flags & 0x3F);
    const int32_t clamped_window = std::clamp(window_size, 0, 65535);
    write_u16_be(tcp + 14, static_cast<uint16_t>(clamped_window));
    tcp[16] = 0u;
    tcp[17] = 0u;
    tcp[18] = 0u;
    tcp[19] = 0u;

    if (mss_option > 0) {
        const int32_t clamped_mss = std::clamp(mss_option, 512, 1460);
        tcp[20] = 0x02u;
        tcp[21] = 0x04u;
        write_u16_be(tcp + 22, static_cast<uint16_t>(clamped_mss));
    }

    if (payload_len > 0 && payload_ptr != nullptr) {
        std::memcpy(tcp + tcp_header_len, payload_ptr, static_cast<size_t>(payload_len));
    }

    const uint16_t tcp_checksum = compute_tcp_checksum(
        static_cast<uint32_t>(src_ip_bits),
        static_cast<uint32_t>(dst_ip_bits),
        tcp,
        tcp_header_len + payload_len
    );
    write_u16_be(tcp + 16, tcp_checksum);

    return total_len;
}

int32_t build_udp_packet(
    uint8_t* out,
    int32_t out_capacity,
    int32_t src_ip_bits,
    int32_t dst_ip_bits,
    int32_t src_port,
    int32_t dst_port,
    const uint8_t* payload_ptr,
    int32_t payload_len
) {
    if (out == nullptr || payload_len < 0) return -1;
    const int32_t udp_len = 8 + payload_len;
    const int32_t total_len = 20 + udp_len;
    if (total_len > out_capacity || total_len > 65535) return -1;

    // IPv4 Header
    out[0] = 0x45u;
    out[1] = 0x00u;
    write_u16_be(out + 2, static_cast<uint16_t>(total_len));
    out[4] = 0u;
    out[5] = 0u;
    write_u16_be(out + 6, 0x4000u);
    out[8] = 64u;
    out[9] = static_cast<uint8_t>(kProtoUdp);
    out[10] = 0u;
    out[11] = 0u;
    write_i32_be(out + 12, src_ip_bits);
    write_i32_be(out + 16, dst_ip_bits);

    const uint16_t ip_checksum = compute_ipv4_checksum(out, 20);
    write_u16_be(out + 10, ip_checksum);

    // UDP Header
    uint8_t* udp = out + 20;
    write_u16_be(udp, static_cast<uint16_t>(src_port & 0xFFFF));
    write_u16_be(udp + 2, static_cast<uint16_t>(dst_port & 0xFFFF));
    write_u16_be(udp + 4, static_cast<uint16_t>(udp_len));
    udp[6] = 0u;
    udp[7] = 0u;

    if (payload_len > 0 && payload_ptr != nullptr) {
        std::memcpy(udp + 8, payload_ptr, static_cast<size_t>(payload_len));
    }

    const uint16_t udp_checksum = compute_udp_checksum(
        static_cast<uint32_t>(src_ip_bits),
        static_cast<uint32_t>(dst_ip_bits),
        udp,
        udp_len
    );
    write_u16_be(udp + 6, udp_checksum);

    return total_len;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_example_vpn_tun_NativePacketBridge_nativeParsePacket(
    JNIEnv* env,
    jobject /* thiz */,
    jobject direct_buffer,
    jint length,
    jintArray out_meta,
    jlongArray out_seq_ack
) {
    if (direct_buffer == nullptr || out_meta == nullptr || out_seq_ack == nullptr) return -1;
    const jsize meta_len = env->GetArrayLength(out_meta);
    const jsize seq_ack_len = env->GetArrayLength(out_seq_ack);
    if (meta_len < META_SIZE || seq_ack_len < SEQ_ACK_SIZE) return -1;

    auto* buf_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(direct_buffer));
    const jlong buf_cap = env->GetDirectBufferCapacity(direct_buffer);
    if (buf_ptr == nullptr || buf_cap < 0 || length <= 0 || static_cast<jlong>(length) > buf_cap) {
        return -1;
    }

    int32_t local_meta[META_SIZE];
    int64_t local_seq_ack[SEQ_ACK_SIZE];
    const int32_t res = parse_ip_packet(buf_ptr, static_cast<int32_t>(length), local_meta, local_seq_ack);
    if (res >= 0) {
        env->SetIntArrayRegion(out_meta, 0, META_SIZE, local_meta);
        env->SetLongArrayRegion(out_seq_ack, 0, SEQ_ACK_SIZE, local_seq_ack);
    }
    return static_cast<jint>(res);
}

JNIEXPORT jint JNICALL
Java_com_example_vpn_tun_NativePacketBridge_nativeComputeIpv4Checksum(
    JNIEnv* env,
    jobject /* thiz */,
    jobject direct_buffer,
    jint offset,
    jint length
) {
    if (direct_buffer == nullptr || offset < 0 || length <= 0) return 0;
    auto* buf_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(direct_buffer));
    const jlong buf_cap = env->GetDirectBufferCapacity(direct_buffer);
    if (buf_ptr == nullptr || static_cast<jlong>(offset) + static_cast<jlong>(length) > buf_cap) {
        return 0;
    }
    return static_cast<jint>(compute_ipv4_checksum(buf_ptr + offset, static_cast<int32_t>(length)));
}

JNIEXPORT jint JNICALL
Java_com_example_vpn_tun_NativePacketBridge_nativeComputeTcpChecksum(
    JNIEnv* env,
    jobject /* thiz */,
    jint src_ip_bits,
    jint dst_ip_bits,
    jobject direct_buffer,
    jint transport_offset,
    jint transport_length
) {
    if (direct_buffer == nullptr || transport_offset < 0 || transport_length < 0) return 0;
    auto* buf_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(direct_buffer));
    const jlong buf_cap = env->GetDirectBufferCapacity(direct_buffer);
    if (buf_ptr == nullptr || static_cast<jlong>(transport_offset) + static_cast<jlong>(transport_length) > buf_cap) {
        return 0;
    }
    return static_cast<jint>(
        compute_tcp_checksum(
            static_cast<uint32_t>(src_ip_bits),
            static_cast<uint32_t>(dst_ip_bits),
            buf_ptr + transport_offset,
            static_cast<int32_t>(transport_length)
        )
    );
}

JNIEXPORT jint JNICALL
Java_com_example_vpn_tun_NativePacketBridge_nativeComputeUdpChecksum(
    JNIEnv* env,
    jobject /* thiz */,
    jint src_ip_bits,
    jint dst_ip_bits,
    jobject direct_buffer,
    jint transport_offset,
    jint transport_length
) {
    if (direct_buffer == nullptr || transport_offset < 0 || transport_length < 0) return 0;
    auto* buf_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(direct_buffer));
    const jlong buf_cap = env->GetDirectBufferCapacity(direct_buffer);
    if (buf_ptr == nullptr || static_cast<jlong>(transport_offset) + static_cast<jlong>(transport_length) > buf_cap) {
        return 0;
    }
    return static_cast<jint>(
        compute_udp_checksum(
            static_cast<uint32_t>(src_ip_bits),
            static_cast<uint32_t>(dst_ip_bits),
            buf_ptr + transport_offset,
            static_cast<int32_t>(transport_length)
        )
    );
}

JNIEXPORT jint JNICALL
Java_com_example_vpn_tun_NativePacketBridge_nativeBuildTcpPacket(
    JNIEnv* env,
    jobject /* thiz */,
    jobject out_direct_buffer,
    jint src_ip_bits,
    jint dst_ip_bits,
    jint src_port,
    jint dst_port,
    jlong seq_num,
    jlong ack_num,
    jint flags,
    jint window_size,
    jbyteArray payload,
    jint payload_offset,
    jint payload_length,
    jint mss_option
) {
    if (out_direct_buffer == nullptr || payload_length < 0 || payload_offset < 0) return -1;
    auto* out_ptr = static_cast<uint8_t*>(env->GetDirectBufferAddress(out_direct_buffer));
    const jlong out_cap = env->GetDirectBufferCapacity(out_direct_buffer);
    if (out_ptr == nullptr || out_cap <= 0) return -1;

    const int32_t tcp_header_len = (mss_option > 0) ? 24 : 20;
    const int32_t header_total = 20 + tcp_header_len;
    const int64_t total_len = static_cast<int64_t>(header_total) + static_cast<int64_t>(payload_length);
    if (total_len > out_cap || total_len > 65535) return -1;

    if (payload_length > 0) {
        if (payload == nullptr) return -1;
        const jsize arr_len = env->GetArrayLength(payload);
        if (static_cast<int64_t>(payload_offset) + static_cast<int64_t>(payload_length) > arr_len) {
            return -1;
        }
        // Copy payload directly into DirectByteBuffer target slice (zero C++ heap allocations)
        env->GetByteArrayRegion(
            payload,
            payload_offset,
            payload_length,
            reinterpret_cast<jbyte*>(out_ptr + header_total)
        );
    }

    return static_cast<jint>(
        build_tcp_packet(
            out_ptr,
            static_cast<int32_t>(std::min<jlong>(out_cap, 65535)),
            static_cast<int32_t>(src_ip_bits),
            static_cast<int32_t>(dst_ip_bits),
            static_cast<int32_t>(src_port),
            static_cast<int32_t>(dst_port),
            static_cast<uint32_t>(seq_num & 0xFFFFFFFFL),
            static_cast<uint32_t>(ack_num & 0xFFFFFFFFL),
            static_cast<int32_t>(flags),
            static_cast<int32_t>(window_size),
            nullptr, // payload already copied directly into out_ptr + header_total
            static_cast<int32_t>(payload_length),
            static_cast<int32_t>(mss_option)
        )
    );
}

JNIEXPORT jint JNICALL
Java_com_example_vpn_tun_NativePacketBridge_nativeBuildUdpPacket(
    JNIEnv* env,
    jobject /* thiz */,
    jobject out_direct_buffer,
    jint src_ip_bits,
    jint dst_ip_bits,
    jint src_port,
    jint dst_port,
    jbyteArray payload,
    jint payload_offset,
    jint payload_length
) {
    if (out_direct_buffer == nullptr || payload_length < 0 || payload_offset < 0) return -1;
    auto* out_ptr = static_cast<uint8_t*>(env->GetDirectBufferAddress(out_direct_buffer));
    const jlong out_cap = env->GetDirectBufferCapacity(out_direct_buffer);
    if (out_ptr == nullptr || out_cap <= 0) return -1;

    const int64_t total_len = 28LL + static_cast<int64_t>(payload_length);
    if (total_len > out_cap || total_len > 65535) return -1;

    if (payload_length > 0) {
        if (payload == nullptr) return -1;
        const jsize arr_len = env->GetArrayLength(payload);
        if (static_cast<int64_t>(payload_offset) + static_cast<int64_t>(payload_length) > arr_len) {
            return -1;
        }
        env->GetByteArrayRegion(
            payload,
            payload_offset,
            payload_length,
            reinterpret_cast<jbyte*>(out_ptr + 28)
        );
    }

    return static_cast<jint>(
        build_udp_packet(
            out_ptr,
            static_cast<int32_t>(std::min<jlong>(out_cap, 65535)),
            static_cast<int32_t>(src_ip_bits),
            static_cast<int32_t>(dst_ip_bits),
            static_cast<int32_t>(src_port),
            static_cast<int32_t>(dst_port),
            nullptr, // payload already copied directly into out_ptr + 28
            static_cast<int32_t>(payload_length)
        )
    );
}

} // extern "C"
