#pragma once
#include "settings.h"

// Incremental RFC 1928/1929 client. The caller owns transport and timers.
struct Socks {
    enum Stage : uint8_t { Hello, Auth, Connect, Ready, Rejected };
    Stage stage = Hello;
    uint16_t used = 0, need = 2;
    // CONNECT replies may carry a 255-byte address. Only the header is
    // inspected; count the remaining bytes instead of storing them per flow.
    uint8_t reply[4] = {};
    uint8_t request(uint8_t *b, const RouteSettings &r, const uint8_t *ip, uint16_t port) {
        if (stage == Hello) {
            b[0] = 5;
            b[1] = 1;
            b[2] = r.user[0] ? 2 : 0;
            return 3;
        }
        if (stage == Auth) {
            uint8_t u = strlen(r.user), p = strlen(r.pass);
            b[0] = 1;
            b[1] = u;
            memcpy(b + 2, r.user, u);
            b[2 + u] = p;
            memcpy(b + 3 + u, r.pass, p);
            return 3 + u + p;
        }
        b[0] = 5;
        b[1] = 1;
        b[2] = 0;
        b[3] = 1;
        memcpy(b + 4, ip, 4);
        b[8] = port >> 8;
        b[9] = port;
        return 10;
    }
    bool feed(uint8_t v, bool auth) {
        if (stage >= Ready)
            return false;
        if (used < sizeof(reply))
            reply[used] = v;
        ++used;
        if (used < need)
            return false;
        if (stage == Hello) {
            if (reply[0] != 5 || reply[1] != (auth ? 2 : 0))
                stage = Rejected;
            else
                stage = auth ? Auth : Connect;
        } else if (stage == Auth) {
            stage = (reply[0] == 1 && !reply[1]) ? Connect : Rejected;
        } else if (used == 4) {
            if (reply[0] != 5 || reply[1] || reply[2])
                stage = Rejected;
            else {
                need = reply[3] == 1 ? 10 : reply[3] == 4 ? 22 : reply[3] == 3 ? 5 : 0;
                if (need)
                    return false;
                stage = Rejected;
            }
        } else if (used == 5) {
            if (v) {
                need = 7 + v;
                return false;
            }
            stage = Rejected;
        } else
            stage = Ready;
        used = 0;
        need = stage == Connect ? 4 : 2;
        return true;
    }
};

inline uint16_t read16(const uint8_t *p) {
    return (uint16_t(p[0]) << 8) | p[1];
}
inline void write16(uint8_t *p, uint16_t v) {
    p[0] = v >> 8;
    p[1] = v;
}
// RFC 1624: apply the same substitution to the transport pseudo-header.
inline void adjust(uint8_t *sum, uint16_t before, uint16_t after) {
    uint32_t s = (~read16(sum) & 65535u) + (~before & 65535u) + after;
    s = (s & 65535) + (s >> 16);
    write16(sum, ~((s & 65535) + (s >> 16)));
}
inline void translateTcp(uint8_t *ip, uint8_t *tcp, bool outbound, const uint8_t *address, uint16_t src,
                         uint16_t dst) {
    auto old = ip + (outbound ? 12 : 16);
    for (int i = 0; i < 4; i += 2) {
        adjust(ip + 10, read16(old + i), read16(address + i));
        adjust(tcp + 16, read16(old + i), read16(address + i));
    }
    memcpy(old, address, 4);
    adjust(tcp + 16, read16(tcp), src);
    adjust(tcp + 16, read16(tcp + 2), dst);
    write16(tcp, src);
    write16(tcp + 2, dst);
}
