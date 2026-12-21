#include "proxy.h"
#include "socks.h"
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <initializer_list>
#include <lwip/tcp.h>
#include <lwip/udp.h>
#include <lwip/icmp.h>
#include <lwip/timeouts.h>
#include <lwip/ip4.h>
#include <lwip/sys.h>
#include <lwip/priv/tcp_priv.h>

// All PCBs, translation records and timers belong to the lwIP thread.
// No socket task, blocking connect, or protocol parser in the USB callback.
struct netif *adapter_ap;
int proxy_enabled;
int proxy_direct_ping;
extern "C" int adapter_nat_start(netif *);
extern "C" void adapter_nat_stop();
static RouteSettings planned;
static netif *plannedAp;
void prepareRoute(const RouteSettings &settings, netif *ap) {
    planned = settings;
    plannedAp = ap;
}
bool startRoute(netif *usb) {
    if (!usb && !plannedAp)
        return false;
    bool ok = proxyStart(planned);
    planned = {};
    if (!ok)
        return false;
    if (!adapter_nat_start(usb ? usb : plannedAp)) {
        proxyStop();
        return false;
    }
    adapter_ap = plannedAp;
    return true;
}
void stopRoute() {
    proxyStop();
    adapter_nat_stop();
    adapter_ap = nullptr;
    planned = {};
    plannedAp = nullptr;
}
namespace {
constexpr uint16_t listenerPort = 45231;
constexpr int streamLimit = 6;
constexpr int dnsLimit = 2;
constexpr int dnsBacklog = 6;
struct Flow;
struct End {
    Flow *flow;
    tcp_pcb *pcb;
    pbuf *pending;
    uint16_t offset;
    uint16_t outstanding, control;
    bool eof, fin;
};
struct Flow {
    netif *lan;
    uint32_t client, target, last;
    uint16_t src, dst, key;
    End local, remote;
    Socks socks;
    bool dns, direct, failed, connected;
    uint8_t *message;
    uint16_t size, received, id;
    udp_pcb *udp;
    uint8_t resolver;
    bool retried;
    bool connectingTarget;
    uint8_t dnsPrefix[6];
};
Flow flows[streamLimit + dnsLimit + dnsBacklog];
RouteSettings config;
tcp_pcb *listener;
uint16_t nextKey = 1024;
std::atomic<unsigned> success, errors, bypass, answers, busy;
std::atomic<unsigned> active, negotiating, waitingBytes;
std::atomic<unsigned> dnsBusy, dnsQueued;
std::atomic<unsigned> dnsRetries, dnsFailed, selected;
std::atomic<uint32_t> dnsAddresses[2];
std::atomic<bool> viaRouter;
static uint32_t retryPrimaryAt;
std::atomic<uint32_t> bytesUp,bytesDown;
std::atomic<const char *> status("idle");

void release(End &e) {
    if (e.pcb) {
        tcp_arg(e.pcb, nullptr);
        tcp_err(e.pcb, nullptr);
        tcp_recv(e.pcb, nullptr);
        tcp_sent(e.pcb,nullptr);
        tcp_abort(e.pcb);
    }
    if (e.pending)
        pbuf_free(e.pending);
    e = {};
}
void reset(Flow &f) {
    if(f.udp)udp_remove(f.udp);
    release(f.local);
    release(f.remote);
    free(f.message);
    f = {};
}
void fail(Flow &f, const char *reason) {
    if (!f.failed) {
        ++errors;
        status = reason;
    }
    f.failed = true;
}
void broken(void *arg, err_t) {
    auto &e = *(End *)arg;
    e.pcb = nullptr;
    fail(*e.flow, "TCP reset");
}
bool sendBytes(End &e, const void *data, uint16_t n) {
    if(!e.pcb || tcp_write(e.pcb,data,n,TCP_WRITE_FLAG_COPY)!=ERR_OK)return false;
    e.outstanding+=n;
    e.control+=n;
    return true;
}
err_t acknowledged(void *arg,tcp_pcb *,u16_t len){
    auto &e=*(End*)arg;
    unsigned control=len<e.control?len:e.control;
    e.control-=control;
    e.outstanding=e.outstanding>len?e.outstanding-len:0;
    unsigned payload=len-control;
    auto &other=&e==&e.flow->local?e.flow->remote:e.flow->local;
    // Grant receive credit only after the other peer ACKs relayed bytes.
    if(payload && other.pcb)tcp_recved(other.pcb,payload);
    e.flow->last=sys_now();
    return ERR_OK;
}
void request(Flow &f) {
    uint8_t b[70];
    f.connectingTarget=f.socks.stage==Socks::Connect;
    auto n = f.socks.request(b, config, f.dns ? config.dns[f.resolver] : (uint8_t *)&f.target, f.dst);
    if (!sendBytes(f.remote, b, n))
        fail(f, "handshake buffer");
    memset(b, 0, sizeof(b));
}
void ready(Flow &f) {
    f.connected = true;
    if (f.direct) {
        ++bypass;
        status = "DIRECT fallback";
    } else {
        ++success;
        status = "OK";
    }
    if (f.dns) {
        if (!sendBytes(f.remote, f.message, f.size))
            fail(f, "DNS buffer");
    }
}
err_t connected(void *arg, tcp_pcb *, err_t err) {
    auto &f = *((End *)arg)->flow;
    f.last = sys_now();
    if (err != ERR_OK)
        fail(f, "connect");
    else if (f.direct)
        ready(f);
    else
        request(f);
    return ERR_OK;
}
void dnsReply(Flow &f) {
    if(f.retried && !f.direct){
        selected=f.resolver;
        retryPrimaryAt=sys_now()+60000;
    }
    auto p = pbuf_alloc(PBUF_IP, 8 + f.size, PBUF_RAM);
    if (!p) {
        fail(f, "DNS memory");
        return;
    }
    auto b = (uint8_t *)p->payload;
    write16(b, 53);
    write16(b + 2, f.src);
    write16(b + 4, p->tot_len);
    write16(b + 6, 0);
    memcpy(b + 8, f.message + 2, f.size);
    ip4_addr_t from = {f.target}, to = {f.client};
    if (ip4_output_if(p, &from, &to, 64, 0, 17, f.lan) == ERR_OK)
        ++answers;
    pbuf_free(p);
}
// A connected UDP PCB limits replies to the DHCP-supplied resolver. This
// exception never enables general UDP forwarding or TCP fallback.
void routerReply(void *arg,udp_pcb *,pbuf *p,const ip_addr_t *,u16_t){
    auto &f=*(Flow*)arg;
    if(!f.remote.fin && p->tot_len>=12 && p->tot_len<=1472 &&
       ((pbuf_get_at(p,0)<<8)|pbuf_get_at(p,1))==f.id && (pbuf_get_at(p,2)&128)){
        f.size=p->tot_len;
        pbuf_copy_partial(p,f.message+2,f.size,0);
        dnsReply(f);
        f.remote.fin=true;
    }
    pbuf_free(p);
}
void queryRouter(Flow &f){
    f.last=sys_now();
    f.udp=udp_new_ip_type(IPADDR_TYPE_V4);
    ip_addr_t resolver;
    ip_addr_set_ip4_u32(&resolver,dnsAddresses[0].load());
    if(!f.udp || udp_connect(f.udp,&resolver,53)!=ERR_OK){fail(f,"DNS route");return;}
    udp_recv(f.udp,routerReply,&f);
    auto p=pbuf_alloc(PBUF_TRANSPORT,f.size-2,PBUF_RAM);
    if(!p){fail(f,"DNS memory");return;}
    pbuf_take(p,f.message+2,f.size-2);
    if(udp_send(f.udp,p)!=ERR_OK)fail(f,"DNS send");
    pbuf_free(p);
}
void pump(End &from, End &to) {
    if (!to.pcb || !from.flow->connected || from.flow->failed)
        return;
    bool queued = false;
    while (from.pending && tcp_sndbuf(to.pcb) && to.outstanding<2048) {
        static uint8_t buf[1024]; // lwIP callbacks share a small TCP/IP task stack
        unsigned n = from.pending->tot_len - from.offset;
        if (n > sizeof(buf))
            n = sizeof(buf);
        if (n > tcp_sndbuf(to.pcb))
            n = tcp_sndbuf(to.pcb);
        if(n>2048-to.outstanding)n=2048-to.outstanding;
        pbuf_copy_partial(from.pending, buf, n, from.offset);
        if (!sendBytes(to, buf, n))
            break;
        to.control-=n;
        queued = true;
        from.offset += n;
        if(&from==&from.flow->local)bytesUp+=n;
        else bytesDown+=n;
        from.flow->last = sys_now();
        if (from.offset == from.pending->tot_len) {
            pbuf_free(from.pending);
            from.pending = nullptr;
            from.offset = 0;
        }
    }
    // tcp_input only flushes the PCB that invoked the receive callback.
    // The opposite half of a relay must be flushed explicitly.
    if (queued)
        tcp_output(to.pcb);
    if (!from.pending && from.eof && !to.fin && !to.eof) {
        // Once FIN is sent the PCB may move to TIME_WAIT on peer FIN.
        // Detach it from the flow in that receive callback.
        to.fin = tcp_shutdown(to.pcb, 0, 1) == ERR_OK;
    }
}
err_t received(void *arg, tcp_pcb *pcb, pbuf *p, err_t err) {
    auto &end = *(End *)arg;
    auto &f = *end.flow;
    if (!p) {
        end.eof = true;
        if (&end == &f.remote && (!f.connected || (f.dns && !f.remote.fin)))
            fail(f, "early EOF");
        if (!f.dns && end.fin) {
            tcp_arg(pcb, nullptr);
            tcp_err(pcb, nullptr);
            tcp_recv(pcb, nullptr);
            tcp_sent(pcb,nullptr);
            end.pcb = nullptr;
        }
        return ERR_OK;
    }
    if (end.pending) {
        // Keep only unconsumed bytes. Not calling tcp_recved for these
        // bytes bounds buffering by the advertised TCP receive window.
        if (end.offset)
            end.pending = pbuf_free_header(end.pending, end.offset);
        end.offset = 0;
        pbuf_cat(end.pending, p);
        return ERR_OK;
    }
    f.last = sys_now();
    uint16_t pos = 0;
    if (err != ERR_OK)
        fail(f, "receive");
    if (&end == &f.remote) {
        while (!f.connected && !f.failed && pos < p->tot_len) {
            auto stage = f.socks.stage;
            if (f.socks.feed(pbuf_get_at(p, pos++), config.user[0])) {
                if (f.socks.stage == Socks::Rejected)
                    fail(f, stage == Socks::Auth    ? "auth"
                            : stage == Socks::Hello ? "method"
                                                    : "CONNECT denied");
                else if (f.socks.stage == Socks::Ready)
                    ready(f);
                else
                    request(f);
            }
        }
        if (f.dns && f.connected && !f.failed) {
            while (pos < p->tot_len && !f.remote.fin) {
                // Preserve the request until the response length, transaction
                // ID and DNS flags have been checked, so SERVFAIL can retry.
                uint8_t value=pbuf_get_at(p,pos++);
                if(f.received<sizeof(f.dnsPrefix))f.dnsPrefix[f.received]=value;
                else f.message[f.received]=value;
                ++f.received;
                if (f.received == 2) {
                    f.size = read16(f.dnsPrefix);
                    if (f.size < 12 || f.size > 1472) {
                        fail(f, "DNS length");
                        break;
                    }
                }
                if(f.received==sizeof(f.dnsPrefix)){
                    if(read16(f.dnsPrefix+2)!=f.id || !(f.dnsPrefix[4]&128)){
                        fail(f,"DNS reply");break;
                    }
                    unsigned rcode=f.dnsPrefix[5]&15;
                    if((rcode==2 || rcode==5) && !f.retried && !f.direct && config.dns[1][0]){
                        fail(f,"DNS refused");break;
                    }
                    f.connectingTarget=false; // the original query is now overwritten
                    memcpy(f.message,f.dnsPrefix,sizeof(f.dnsPrefix));
                }
                if (f.received>=2 && f.received == f.size + 2) {
                    if (read16(f.message + 2) == f.id && (f.message[4] & 128))
                        dnsReply(f);
                    f.remote.fin = true;
                }
            }
            pos = p->tot_len;
        }
    }
    if (pos)
        tcp_recved(pcb, pos);
    if (f.failed || pos == p->tot_len)
        pbuf_free(p);
    else {
        end.pending = p;
        end.offset = pos;
        pump(end, &end == &f.remote ? f.local : f.remote);
    }
    return ERR_OK;
}
void attach(Flow &f, End &e, tcp_pcb *pcb) {
    e.flow = &f;
    e.pcb = pcb;
    tcp_arg(pcb, &e);
    tcp_err(pcb, broken);
    tcp_recv(pcb, received);
    tcp_sent(pcb,acknowledged);
    tcp_nagle_disable(pcb);
}
void dial(Flow &f) {
    if(f.dns && config.routerDns){queryRouter(f);return;}
    auto pcb = tcp_new_ip_type(IPADDR_TYPE_V4);
    if (!pcb) {
        fail(f, "no PCB");
        return;
    }
    attach(f, f.remote, pcb);
    ip_addr_t address;
    uint32_t ip;
    memcpy(&ip, config.ip, 4);
    if (f.direct)
        ip = f.dns ? dnsAddresses[f.resolver].load() : f.target;
    ip_addr_set_ip4_u32(&address, ip);
    f.last = sys_now();
    if (tcp_connect(pcb, &address, f.direct ? f.dst : config.port, connected) != ERR_OK)
        fail(f, "route");
}
err_t acceptClient(void *, tcp_pcb *pcb, err_t err) {
    if (!pcb)
        return ERR_VAL;
    for (auto &f : flows) {
        if (err == ERR_OK && f.lan && !f.dns && !f.local.pcb && !f.failed && f.key == pcb->remote_port &&
            f.client == ip4_addr_get_u32(ip_2_ip4(&pcb->remote_ip)) &&
            ip4_addr_cmp(ip_2_ip4(&pcb->local_ip), netif_ip4_addr(f.lan))) {
            attach(f, f.local, pcb);
            dial(f);
            return ERR_OK;
        }
    }
    tcp_abort(pcb);
    return ERR_ABRT;
}
void tick(void *) {
    if(selected.load() && int32_t(sys_now()-retryPrimaryAt)>=0)selected=0;
    unsigned count=0,handshakes=0,buffered=0;
    for (auto &f : flows) {
        if (!f.lan)
            continue;
        ++count;
        if(!f.connected)++handshakes;
        for(End *e:{&f.local,&f.remote})
            buffered+=e->outstanding+(e->pending?e->pending->tot_len-e->offset:0);
        if (f.dns && f.remote.fin) {
            reset(f);
            continue;
        }
        if (uint32_t(sys_now() - f.last) > (f.dns ? 2500u : f.connected ? 120000u : 10000u))
            fail(f, "timeout");
        if (f.failed) {
            // Until a valid response header arrives the query is still intact.
            // Retry once through the same proxy, and cool down a failed resolver.
            if(f.dns && f.received<=sizeof(f.dnsPrefix) && !f.retried && !f.direct && !config.routerDns &&
               config.dns[1][0] && f.connectingTarget && read16(f.message)<=1472){
                release(f.remote);
                f.resolver^=1;
                f.retried=true;
                ++dnsRetries;
                f.connected=f.failed=false;
                f.received=0;
                f.socks={};
                f.size=read16(f.message)+2;
                dial(f);
            }else if (config.fallback && !f.connected && !f.direct &&
                      (f.dns ? !config.routerDns : f.local.pcb!=nullptr)) {
                release(f.remote);
                f.direct = true;
                f.failed = false;
                dial(f);
            } else {
                if(f.dns)++dnsFailed;
                reset(f);
            }
            continue;
        }
        if (f.dns || !f.connected)
            continue;
        pump(f.local, f.remote);
        pump(f.remote, f.local);
        if (f.local.eof && f.remote.eof && !f.local.pending && !f.remote.pending &&
            (!f.local.pcb || !tcp_sndqueuelen(f.local.pcb)) &&
            (!f.remote.pcb || !tcp_sndqueuelen(f.remote.pcb))) {
            for (End *e : {&f.local, &f.remote}) {
                if (!e->pcb)
                    continue;
                tcp_arg(e->pcb, nullptr);
                tcp_err(e->pcb, nullptr);
                tcp_recv(e->pcb, nullptr);
                tcp_sent(e->pcb,nullptr);
                if (tcp_close(e->pcb) != ERR_OK)
                    tcp_abort(e->pcb);
                e->pcb = nullptr;
            }
            reset(f);
        }
    }
    unsigned running=0,waiting=0;
    for(auto &f:flows){
        if(!f.lan || !f.dns)continue;
        if(f.remote.pcb || f.udp)++running;
        else ++waiting;
    }
    // The SDK limits active TCP PCBs. Queue short DNS bursts rather than
    // consuming the slots needed for both halves of each TCP tunnel.
    while(running<dnsLimit && waiting){
        Flow *oldest=nullptr;
        const uint32_t now=sys_now();
        for(auto &f:flows){
            if(!f.lan || !f.dns || f.remote.pcb || f.udp || f.failed)continue;
            if(!oldest || now-f.last>now-oldest->last)oldest=&f;
        }
        if(!oldest)break;
        --waiting;
        if(now-oldest->last>3000){++dnsBusy;reset(*oldest);continue;}
        oldest->resolver=selected.load();
        dial(*oldest);
        ++running;
    }
    dnsQueued=waiting;
    active=count;negotiating=handshakes;waitingBytes=buffered;
    sys_timeout(25, tick, nullptr);
}
} // namespace

bool proxyStart(const RouteSettings &settings) {
    if (!settings.port)
        return true;
    auto pcb = tcp_new_ip_type(IPADDR_TYPE_V4);
    if (!pcb)
        return false;
    if (tcp_bind(pcb, IP4_ADDR_ANY, listenerPort) == ERR_OK)
        listener = tcp_listen(pcb);
    if (!listener) {
        tcp_abort(pcb);
        return false;
    }
    tcp_accept(listener, acceptClient);
    config = settings;
    if(!config.dns[0][0])memset(config.dns[0],1,4); // legacy BLE format
    if(!memcmp(config.dns[0],config.dns[1],4))memset(config.dns[1],0,4);
    for(unsigned i=0;i<2;++i){
        uint32_t ip;
        memcpy(&ip,config.dns[i],4);
        dnsAddresses[i]=ip;
    }
    viaRouter=config.routerDns;
    dnsRetries=dnsFailed=selected=0;
    proxy_direct_ping=settings.directPing;
    active=negotiating=waitingBytes=0;
    dnsBusy=dnsQueued=0;
    bytesUp=bytesDown=0;
    success = errors = bypass = answers = busy = 0;
    status = "idle";
    proxy_enabled = 1;
    sys_timeout(25, tick, nullptr);
    return true;
}
void proxyStop() {
    if (!proxy_enabled)
        return;
    sys_untimeout(tick, nullptr);
    for (auto &f : flows)
        reset(f);
    tcp_close(listener);
    listener = nullptr;
    config = {};
    proxy_direct_ping=0;
    proxy_enabled = 0;
}
void proxyStats(char *text, size_t size) {
    uint32_t ip=dnsAddresses[selected.load()].load();
    auto d=(const uint8_t*)&ip;
    snprintf(text, size, "SOCKS5 %s OK %u DNS %u Err %u Direct %u\nDNS %s %u.%u.%u.%u Retry %u Fail %u\nFull TCP/DNS %u/%u Wait %u\nFlows %u HS %u Buf %u\nTCP up/down %lu/%lu",
             status.load(), success.load(), answers.load(), errors.load(), bypass.load(),
             viaRouter.load()?"LAN":"S5",d[0],d[1],d[2],d[3],dnsRetries.load(),dnsFailed.load(),
             busy.load(),dnsBusy.load(),dnsQueued.load(),
             active.load(),negotiating.load(),waitingBytes.load(),
             (unsigned long)bytesUp.load(),(unsigned long)bytesDown.load());
}

int proxy_input(netif *lan, pbuf *p) {
    auto ip = (uint8_t *)p->payload;
    unsigned h = (ip[0] & 15) * 4;
    auto tcp = ip + h;
    uint32_t src, dst;
    memcpy(&src, ip + 12, 4);
    memcpy(&dst, ip + 16, 4);
    auto gw = netif_ip4_addr(lan);
    if (ip[9] == 17 && read16(tcp + 2) == 67)
        return 0;
    if ((src & netif_ip4_netmask(lan)->addr) != (gw->addr & netif_ip4_netmask(lan)->addr) || src == gw->addr)
        return 1;
    bool dns = ip[9] == 17 && read16(tcp + 2) == 53;
    if (!dns && dst == gw->addr)
        return ip[9] == 6 && read16(tcp + 2) == listenerPort;
    if(ip[9]==1){
        if(tcp[0]!=8 || tcp[1]!=0)return 1;
        if(netif_default && dst==netif_ip4_addr(netif_default)->addr)return 0;
        return !proxy_direct_ping;
    }
    if (ip[16] >= 224 || ip[16] == 127 || !ip[16])
        return 0; // local multicast; forwarding disabled
    if (!dns && ip[9] != 6) {
        // QUIC cannot cross CONNECT. Tell the client promptly so it can
        // select HTTPS/TCP; bound the ICMP work and never forward the UDP.
        static uint32_t lastReject;
        if(ip[9]==17 && h==20 && read16(tcp+2)==443 && uint32_t(sys_now()-lastReject)>=250){
            lastReject=sys_now();
            icmp_dest_unreach(p,ICMP_DUR_PORT);
        }
        return 1;
    }
    auto sport = read16(tcp), dport = read16(tcp + 2);
    Flow *slot = nullptr;
    unsigned dnsRunning=0;
    for (int i = dns ? streamLimit : 0; i < (dns ? streamLimit + dnsLimit + dnsBacklog : streamLimit); ++i) {
        Flow &f = flows[i];
        if (!f.lan) {
            if (!slot)
                slot = &f;
            continue;
        }
        if(dns && (f.remote.pcb || f.udp))++dnsRunning;
        if (f.lan == lan && f.client == src && f.src == sport && f.target == dst && f.dst == dport) {
            if (dns){
                if(p->tot_len>=h+10 && f.id==((pbuf_get_at(p,h+8)<<8)|pbuf_get_at(p,h+9)))return 1;
                continue;
            }
            slot = &f;
            break;
        }
    }
    if (!slot) {
        // ACKs from closed flows aren't new capacity failures.
        if(!dns && (tcp[13]&0x17)!=2)return 1;
        if(!dns){
            Flow *idle=nullptr;
            for(int i=0;i<streamLimit;i++){
                auto &old=flows[i];
                if(!old.connected || old.failed || old.local.pending || old.remote.pending ||
                   old.local.outstanding || old.remote.outstanding || uint32_t(sys_now()-old.last)<6000)continue;
                if(!idle || uint32_t(sys_now()-old.last)>uint32_t(sys_now()-idle->last))idle=&old;
            }
            if(idle){reset(*idle);slot=idle;}
        }
        if(!slot){
            if(dns)++dnsBusy;
            else ++busy;
            if(!dns){
                ip_addr_t local,remote;
                ip_addr_set_ip4_u32(&local,dst);ip_addr_set_ip4_u32(&remote,src);
                uint32_t seq;
                memcpy(&seq,tcp+4,4);
                // Refuse new connections promptly rather than blackholing SYNs.
                tcp_rst(nullptr,0,lwip_ntohl(seq)+1,&local,&remote,dport,sport);
            }
            return 1;
        }
    }
    Flow &f = *slot;
    if (!f.lan) {
        if (dns) {
            auto n = read16(tcp + 4);
            if (n < 20 || n > 1480 || n + h > p->tot_len)
                return 1;
            f.message = (uint8_t *)malloc(1474);
            if (!f.message)
                return 1;
            f.size = n - 6;
            write16(f.message, n - 8);
            pbuf_copy_partial(p, f.message + 2, n - 8, h + 8);
            f.id = read16(f.message + 2);
        } else if ((tcp[13] & 0x17) != 2)
            return 1;
        f.lan = lan;
        f.client = src;
        f.src = sport;
        f.target = dst;
        f.dst = dport;
        f.last = sys_now();
        f.dns = dns;
        if (dns) {
            f.resolver=selected.load();
            if(dnsRunning<dnsLimit)dial(f);
            return 1;
        }
        f.key = nextKey++;
        if (nextKey < 1024)
            nextKey = 1024;
    }
    translateTcp(ip, tcp, false, (const uint8_t *)gw, f.key, listenerPort);
    return 0;
}
err_t proxy_output(netif *lan, pbuf *p, const ip4_addr_t *dest) {
    uint8_t header[64];
    auto n = pbuf_copy_partial(p, header, sizeof(header), 0);
    unsigned h = (header[0] & 15) * 4;
    if (n < h + 20 || header[9] != 6 || read16(header + h) != listenerPort)
        return lan->output(lan, p, dest);
    for (auto &f : flows) {
        if (f.lan != lan || f.dns || f.key != read16(header + h + 2) || f.client != dest->addr)
            continue;
        // The original may be retained by TCP for retransmission.
        auto copy = pbuf_clone(PBUF_LINK, PBUF_RAM, p);
        if (!copy)
            return ERR_MEM;
        auto ip = (uint8_t *)copy->payload;
        translateTcp(ip, ip + h, true, (uint8_t *)&f.target, f.dst, f.src);
        auto err = lan->output(lan, copy, dest);
        pbuf_free(copy);
        return err;
    }
    return ERR_RTE;
}
