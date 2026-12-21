#include "forward.h"
#include "vendor/ip4_napt.c.inc"

struct netif *adapter_inside;
int adapter_nat_start(struct netif *inside){
    if(!proxy_enabled || proxy_direct_ping){
        ip_napt_init(proxy_enabled?16:IP_NAPT_MAX,IP_PORTMAP_MAX);
        if(!ip_napt_table)return 0;
    }
    adapter_inside=inside;
    return 1;
}
void adapter_nat_stop(void){
    adapter_inside=NULL;
    if(ip_napt_table)ip_napt_deinit();
}
