#include "../firmware/src/adapter/socks.h"
#include <cassert>
#include <initializer_list>

static void feed(Socks &s, bool auth, std::initializer_list<uint8_t> bytes) {
    size_t i = 0;
    for (auto byte : bytes) {
        ++i;
        assert(s.feed(byte, auth) == (i == bytes.size()));
    }
}
int main() {
    Socks s;
    RouteSettings r = {};
    uint8_t ip[] = {192, 0, 2, 1}, b[70];
    assert(s.request(b, r, ip, 443) == 3 && !memcmp(b, "\5\1\0", 3));
    feed(s, false, {5, 0});
    assert(s.request(b, r, ip, 443) == 10 && !memcmp(b, "\5\1\0\1\300\0\2\1\1\273", 10));
    feed(s, false, {5, 0, 0, 1, 1, 2, 3, 4, 0, 80});
    assert(s.stage == Socks::Ready);
    s = {};
    strcpy(r.user, "abc");
    strcpy(r.pass, "pw");
    assert(s.request(b, r, ip, 443) == 3 && !memcmp(b, "\5\1\2", 3));
    feed(s, true, {5, 2});
    assert(s.request(b, r, ip, 443) == 8 && !memcmp(b, "\1\3abc\2pw", 8));
    feed(s, true, {1, 0});
    feed(s, true, {5, 0, 0, 3, 2, 'a', 'b', 0, 80});
    assert(s.stage == Socks::Ready);
    s = {};
    feed(s, true, {5, 0});
    assert(s.stage == Socks::Rejected);
    s = {};
    feed(s, true, {5, 2});
    feed(s, true, {1, 1});
    assert(s.stage == Socks::Rejected);
    s = {};
    feed(s, false, {5, 0});
    feed(s, false, {5, 5, 0, 1});
    assert(s.stage == Socks::Rejected);
    s = {};
    feed(s, false, {5, 0});
    for (int i = 0; i < 262; i++) {
        uint8_t v = i == 0 ? 5 : i == 3 ? 3 : i == 4 ? 255 : 0;
        assert(s.feed(v, false) == (i == 261));
    }
    assert(s.stage == Socks::Ready);
    SettingsBuffer settings;
    AdapterCommand cmd = {};
    uint8_t data[204] = {254, 1, 10, 1, 2, 3, 4, 56, 32, 63, 32, 32, 32};
    memset(data + 13, 'z', 191);
    for (unsigned offset = 0; offset < 204; offset += 19) {
        uint8_t part[20] = {uint8_t(offset)};
        unsigned n = offset + 19 > 204 ? 204 - offset : 19;
        memcpy(part + 1, data + offset, n);
        assert(settings.append(part, n + 1, cmd) == (offset + n == 204));
    }
    assert(cmd.mode == 'S' && cmd.route.port == 1080 && cmd.route.fallback && strlen(cmd.route.ap) == 32);
    uint8_t direct[14] = {0, 254};
    assert(settings.append(direct, 14, cmd) && cmd.mode == 'P' && !cmd.route.port);
    direct[2] = 1;
    assert(!settings.append(direct, 14, cmd));
    direct[2] = 2; direct[7] = 4; direct[8] = 56;
    assert(settings.append(direct,14,cmd) && cmd.route.gateway && !cmd.route.fallback && cmd.route.port==1080);
    direct[2] = 3;
    assert(settings.append(direct,14,cmd) && cmd.route.gateway && cmd.route.fallback);
    direct[2] = 4;
    assert(!settings.append(direct,14,cmd)); // manual address missing
    direct[2] = 6;
    assert(settings.append(direct,14,cmd) && cmd.route.directPing && cmd.route.gateway && !cmd.route.fallback);
    direct[2] = 8;
    assert(!settings.append(direct,14,cmd));
    uint8_t dns[22]={0,254,10,0,0,0,0,4,56,0,0,0,0,0,8,8,8,8,9,9,9,9};
    assert(!settings.append(dns,20,cmd));
    uint8_t tail[]={19,9,9};
    assert(settings.append(tail,3,cmd) && !cmd.route.routerDns && cmd.route.dns[1][3]==9);
    dns[2]=18;
    assert(settings.append(dns,14,cmd) && cmd.route.routerDns && !cmd.route.fallback);
    dns[2]=26;
    assert(!settings.append(dns,14,cmd));
}
