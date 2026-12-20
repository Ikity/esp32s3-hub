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

template <typename Writer>
bool queueUsbFrame(const uint8_t* payload, size_t length, Writer write) {
    if (!payload || length < 1 || length > 512) return false;
    uint8_t frame[518] = {'D', 'P', '0', '1', uint8_t(length), uint8_t(length >> 8)};
    std::memcpy(frame + 6, payload, length);
    return write(frame, length + 6) == int(length + 6);
}
