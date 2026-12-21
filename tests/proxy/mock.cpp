#include "proxy.h"
#include <lwip/init.h>
#include <lwip/ip4.h>
#include <lwip/timeouts.h>
#include <cstdio>
#include <cstdlib>
static uint32_t now;
extern "C" uint32_t sys_now() {
    return now;
}
extern "C" int adapter_nat_start(netif *) {
    return 1;
}
extern "C" void adapter_nat_stop() {
}
static netif lan, wan;
static err_t out(netif *n, pbuf *p, const ip4_addr_t *) {
    printf("%c ", n->name[0]);
    for (unsigned i = 0; i < p->tot_len; i++)
        printf("%02x", pbuf_get_at(p, i));
    printf("\n");
    return ERR_OK;
}
static err_t init(netif *n) {
    n->output = out;
    n->mtu = 1500;
    return ERR_OK;
}
static void add(netif *n, const char *ip, char name) {
    ip4_addr_t a, m, g;
    ip4addr_aton(ip, &a);
    ip4addr_aton("255.255.255.0", &m);
    ip4addr_aton("10.0.0.1", &g);
    netif_add(n, &a, &m, &g, nullptr, init, ip4_input);
    n->name[0] = name;
    netif_set_up(n);
    netif_set_link_up(n);
}
int main(int argc, char **) {
    lwip_init();
    add(&lan, "192.168.77.1", 'l');
    add(&wan, "10.0.0.2", 'w');
    netif_set_default(&wan);
    RouteSettings r = {{10, 0, 0, 5}, 1080, false};
    if (argc > 1) {
        strcpy(r.user, "abc");
        strcpy(r.pass, "pw");
    }
    r.fallback = argc > 2;
    r.directPing = argc > 3;
    if(getenv("DNS_TEST")){
        memset(r.dns[0],8,4);
        memset(r.dns[1],9,4);
        r.routerDns=getenv("DNS_LAN")!=nullptr;
    }
    if (!proxyStart(r))
        return 1;
    char line[5000];
    while (fgets(line, sizeof(line), stdin)) {
        if (line[0] == 't') {
            now += atoi(line + 1);
            sys_check_timeouts();
        } else {
            auto n = line[0] == 'l' ? &lan : &wan;
            auto p = pbuf_alloc(PBUF_RAW, (strlen(line) - 3) / 2, PBUF_RAM);
            for (unsigned i = 0; i < p->tot_len; i++)
                sscanf(line + 2 + i * 2, "%2hhx", (unsigned char *)p->payload + i);
            if (n == &lan && proxy_input(n, p))
                pbuf_free(p);
            else if(n==&lan && pbuf_get_at(p,9)==1 && pbuf_get_at(p,16)==8){
                // Mock the handoff to external ICMP forwarding, not the WAN.
                out(&wan,p,nullptr);
                pbuf_free(p);
            }
            else
                ip4_input(p, n);
        }
        puts(".");
        fflush(stdout);
    }
    proxyStop();
}
