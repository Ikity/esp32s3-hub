#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

// Keep every USB IN transfer short, including frames divisible by 64.
// Only advance past bytes actually accepted by the FIFO. Never resend a prefix.
template <typename WritePacket, typename Clock, typename Wait>
size_t sendUsbPackets(const uint8_t* frame, size_t length, WritePacket write, Clock now, Wait wait) {
    const uint32_t start = now();
    size_t sent = 0;
    while (sent < length && uint32_t(now() - start) < 1000) {
        const size_t limit = length - sent < 63 ? length - sent : 63;
        const size_t n = write(frame + sent, limit);
        if (n > limit) break;
        if (!n) wait();
        sent += n;
    }
    return sent;
}

constexpr size_t block = 2048;
struct __attribute__((packed)) Request {
    char magic[4];
    uint32_t seq, stream;
    uint16_t length;
    uint8_t ip[4], device[6], data[block+4];
};
struct __attribute__((packed)) Reply {
    char magic[4];
    uint32_t seq;
    uint16_t length;
    uint8_t close, data[block+4];
};
static_assert(offsetof(Request,data)==24 && offsetof(Reply,data)==11, "wire format");
