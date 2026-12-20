#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

// BLE envelope: 0x0a, uint32_le sequence, original packet.
// Only the next sequence may execute. Retries replay the exact cached reply,
// including END and download reads, without touching USB/file state again.
class ReplyCache {
public:
    enum Decision { Execute, Replay, Reject };
    void reset() { next = 1; requestSize = replySize = 0; }
    Decision check(const uint8_t* bytes, size_t size) const {
        if (size < 6 || size > sizeof(request) || bytes[0] != 0x0a) return Reject;
        uint32_t sequence = 0;
        for (unsigned i = 0; i < 4; ++i) sequence |= uint32_t(bytes[i + 1]) << (8 * i);
        if (sequence == next) return Execute;
        if (requestSize == size && std::memcmp(request, bytes, size) == 0) return Replay;
        return Reject;
    }
    void remember(const uint8_t* bytes, size_t size, const uint8_t* response, size_t length) {
        if (size > sizeof(request) || length > sizeof(reply)) return;
        std::memcpy(request, bytes, size);
        std::memcpy(reply, response, length);
        requestSize = size;
        replySize = length;
        ++next;
    }
    const uint8_t* response() const { return reply; }
    size_t responseSize() const { return replySize; }

private:
    uint32_t next = 1;
    size_t requestSize = 0, replySize = 0;
    uint8_t request[512] = {}, reply[244] = {};
};

class AckMarker {
public:
    // Accept fragmented ACKs and skip stale/noisy bytes before AK01.
    bool feed(uint8_t byte) {
        static constexpr uint8_t marker[] = {'A', 'K', '0', '1'};
        if (matched == sizeof(marker)) { status = byte; matched = 0; return true; }
        matched = byte == marker[matched] ? matched + 1 : (byte == marker[0] ? 1 : 0);
        return false;
    }
    uint8_t status = 0;
private:
    size_t matched = 0;
};
