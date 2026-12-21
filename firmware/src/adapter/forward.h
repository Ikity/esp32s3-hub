#pragma once
// Consume the exact prebuilt SDK netif ABI *before* enabling forwarding.
// The private NAPT flag lives outside struct netif (see nat.c).
#include "lwip/netif.h"
#undef IP_FORWARD
#undef IP_NAPT
#define IP_FORWARD 1
#define IP_NAPT 1
#define IP_NAPT_MAX 192
#define IP_PORTMAP_MAX 1
#define IP_NAPT_TIMEOUT_MS_UDP 30000
extern struct netif *adapter_inside;
#include "proxy.h"
void adapter_forward_result(int outbound,int error);
void adapter_nat_count(uint32_t n);
