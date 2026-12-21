#pragma once
#include "lwip/netif.h"
#ifdef __cplusplus
#include "settings.h"
bool proxyStart(const RouteSettings &settings);
void prepareRoute(const RouteSettings &settings,struct netif *ap);
bool startRoute(struct netif *usb);
void stopRoute();
void proxyStop();
void proxyStats(char *text,size_t size);
extern "C" {
#endif
extern struct netif *adapter_ap;
extern int proxy_enabled;
extern int proxy_direct_ping;
int proxy_input(struct netif *input,struct pbuf *p);
err_t proxy_output(struct netif *output,struct pbuf *p,const ip4_addr_t *dest);
#ifdef __cplusplus
}
#endif
#define IS_LAN(n) ((n)==adapter_inside || (n)==adapter_ap)
