#include "ethernet.h"
#include <USB.h>
#include <esp32-hal-tinyusb.h>
#include <device/usbd_pvt.h>
#include <class/net/net_device.h>
#include <lwip/etharp.h>
#include <lwip/tcpip.h>
#include <lwip/udp.h>
#include <lwip/raw.h>
#include <atomic>
#include "dhcp.h"
#include "link_health.h"

#include "proxy.h"

static struct netif usbNet;
static udp_pcb *dhcp;
static raw_pcb *sharedDhcp;
static uint8_t router[4],resolver[4];
static std::atomic<bool> active(false);
static SemaphoreHandle_t synced;
static bool usbStarted;
static std::atomic<bool> queried(false);
static char serialNumber[20];
uint8_t tud_network_mac_address[6];

// Only TinyUSB's own task touches its endpoints. lwIP copies each outgoing
// frame before releasing its pbuf; a bounded queue limits RAM consumption.
struct Frame {uint16_t size; uint8_t bytes[1514];};
static Frame producer,consumer;
static QueueHandle_t tx;
static LinkHealth health;
static BulkHealth bulk;
static uint8_t bulkEndpoint;
static uint32_t reconnects,detachedAt;
static std::atomic<bool> detached(false),probeRequested(false);
static std::atomic<uint32_t> bulkState(0);
extern "C" uint32_t adapter_bulk_probe(uint8_t);
static PeerHealth peer;
static std::atomic<bool> mediaDown(false);
static std::atomic<uint32_t> probes(0),pingIn(0),pingOut(0);
static std::atomic<uint32_t> localIn(0),localOut(0);
static std::atomic<uint32_t> lastUsbTask(0),lastIpTask(0);
static uint32_t mediaSince,renegotiations;
static std::atomic<bool> wakePending(false),inFlight(false),rxBlocked(false);
static std::atomic<uint32_t> received(0),completed(0),dropped(0),usbErrors(0);
static std::atomic<uint32_t> uplink(0),downlink(0),routeErrors(0),natUsed(0);
static uint32_t stalls;
static std::atomic<uint32_t> opens(0);
extern "C" void netd_service();
extern "C" void adapter_usb_error(){++usbErrors;}
extern "C" void adapter_rx_blocked(bool blocked){rxBlocked=blocked;}
extern "C" void adapter_tx_done(bool success){
    if(success)++completed;
    inFlight=false;
}
extern "C" void adapter_forward_result(int outbound,int error){
    if(error)++routeErrors;
    else if(outbound)++uplink;
    else ++downlink;
}
extern "C" void adapter_nat_count(uint32_t n){natUsed=n;}
static void usbWake(void *){
    lastUsbTask=millis();
    wakePending=false;
    if(tud_ready() && !detached){
        if(probeRequested.exchange(false) && inFlight)
            bulkState=adapter_bulk_probe(bulkEndpoint);
        netd_service();
    }
}
static void wakeUSB(){
    if(!wakePending.exchange(true))usbd_defer_func(usbWake,nullptr,false);
}

extern "C" void adapter_tx_poll(void *){
    if(active && !detached && tud_ready() && tud_network_can_xmit(1514) &&
       xQueueReceive(tx,&consumer,0)==pdTRUE){
        inFlight=true;
        tud_network_xmit(consumer.bytes,consumer.size);
    }
}
extern "C" uint16_t tud_network_xmit_cb(uint8_t *dst,void *src,uint16_t size){
    memcpy(dst,src,size);
    return size;
}
extern "C" void tud_network_init_cb(void){queried=false;inFlight=false;++opens;}
extern "C" bool adapter_link_up(){return active.load() && !mediaDown.load();}
extern "C" void adapter_rndis_query(){queried=true;}
const char *adapterUSBStatus(){
    if(!usbStarted)return "FAIL";
    if(!tud_mounted())return "WAIT";
    return queried?"RNDIS":"USB";
}
static bool echoPacket(const uint8_t *data,uint16_t len,uint8_t type){
    if(len<42 || data[12]!=8 || data[13]!=0 || data[23]!=1 || (data[14]>>4)!=4)return false;
    unsigned header=(data[14]&15)*4;
    return header>=20 && len>=22+header && !(data[20]&31) && !data[21] && data[14+header]==type;
}
extern "C" bool tud_network_recv_cb(const uint8_t *data,uint16_t len){
    if(!active || len<14 || len>1514)return false;
    if(data[12]!=8 || (data[13]!=0 && data[13]!=6))return false;
    ++received;
    if(echoPacket(data,len,8)){
        if(!memcmp(data+30,router,4))++localIn;
        else ++pingIn;
    }
    auto p=pbuf_alloc(PBUF_RAW,len,PBUF_RAM);
    if(p){
        if(pbuf_take(p,data,len)!=ERR_OK || tcpip_input(p,&usbNet)!=ERR_OK){
            ++dropped;
            pbuf_free(p);
        }
    }else ++dropped;
    return false; // frame copied; have the driver re-arm OUT immediately
}
static err_t transmit(struct netif *,struct pbuf *p){
    if(!active || detached || !tud_ready() || p->tot_len>sizeof(producer.bytes))return ERR_IF;
    producer.size=pbuf_copy_partial(p,producer.bytes,p->tot_len,0);
    if(xQueueSend(tx,&producer,0)!=pdTRUE){++dropped;return ERR_MEM;}
    if(echoPacket(producer.bytes,producer.size,0)){
        if(!memcmp(producer.bytes+26,router,4))++localOut;
        else ++pingOut;
    }
    // The completion callback drains the queue. Do not fill the USB event
    // queue with one redundant deferred callback per Ethernet packet.
    if(!inFlight)wakeUSB();
    return ERR_OK;
}

static uint16_t descriptors(uint8_t *dst,uint8_t *itf){
    uint8_t notif=tinyusb_get_free_in_endpoint(),data=tinyusb_get_free_duplex_endpoint();
    if(!notif || !data)return 0;
    bulkEndpoint=data;
    const uint8_t desc[]={TUD_RNDIS_DESCRIPTOR(*itf,4,uint8_t(0x80|notif),8,data,uint8_t(0x80|data),64)};
    *itf+=2;
    memcpy(dst,desc,sizeof(desc));
    return sizeof(desc);
}
extern "C" uint16_t const *tud_descriptor_string_cb(uint8_t index,uint16_t){
    static uint16_t buf[48];
    static const uint16_t microsoft[]={0x0312,'M','S','F','T','1','0','0',0x21};
    if(index==0xee)return microsoft;
    if(!index){buf[0]=0x0304;buf[1]=0x0409;return buf;}
    const char* names[]={"","DPass","DPass USB Ethernet",serialNumber,"RNDIS"};
    if(index>=5)return nullptr;
    size_t n=strlen(names[index]);
    buf[0]=0x0302+2*n;
    for(size_t i=0;i<n;++i)buf[i+1]=names[index][i];
    return buf;
}
extern "C" bool tinyusb_vendor_control_request_cb(uint8_t port,uint8_t stage,const tusb_control_request_t* req){
    static uint8_t compat[40]={
        40,0,0,0,0,1,4,0,1,0,0,0,0,0,0,0,
        0,1,'R','N','D','I','S',0,0,0,'5','1','6','2','0','0','1',0
    };
    if(req->bmRequestType!=0xc0 || req->bRequest!=0x21 || req->wIndex!=4)return false;
    return stage!=CONTROL_STAGE_SETUP || tud_control_xfer(port,req,compat,sizeof(compat));
}

static void lease(void *,udp_pcb *pcb,pbuf *p,const ip_addr_t *,uint16_t port){
    static uint8_t request[1500],answer[300];
    if(port==68 && p->tot_len<=sizeof(request) &&
       makeLease(request,pbuf_copy_partial(p,request,p->tot_len,0),answer,router,resolver)){
        auto out=pbuf_alloc(PBUF_TRANSPORT,sizeof(answer),PBUF_RAM);
        if(out){
            ip_addr_t dst;
            IP_ADDR4(&dst,255,255,255,255);
            pbuf_take(out,answer,sizeof(answer));
            if(pcb)udp_sendto_if(pcb,out,&dst,68,&usbNet);
            else if(!pbuf_add_header(out,8)){
                const uint16_t hdr[]={PP_HTONS(67),PP_HTONS(68),PP_HTONS(308),0};
                memcpy(out->payload,hdr,8);
                ip4_output_if(out,netif_ip4_addr(&usbNet),ip_2_ip4(&dst),64,0,17,&usbNet);
            }
            pbuf_free(out);
        }
    }
    pbuf_free(p);
}
// ESP-IDF's AP DHCP server already owns UDP *:67. Consume only USB
// requests before UDP demultiplexing, leaving the AP server untouched.
static u8_t usbLease(void *,raw_pcb *,pbuf *p,const ip_addr_t *){
    unsigned h=(pbuf_get_at(p,0)&15)*4;
    const uint8_t ports[]={0,68,0,67};
    if(p->len<h+8 || pbuf_memcmp(p,h,ports,sizeof(ports)) || pbuf_remove_header(p,h+8))return 0;
    lease(nullptr,nullptr,p,nullptr,68);
    return 1;
}
static err_t initInterface(struct netif *n){
    n->name[0]='u';n->name[1]='s';
    n->hwaddr_len=6;
    memcpy(n->hwaddr,tud_network_mac_address,6);
    n->hwaddr[5]^=1; // gateway and host must have distinct Ethernet addresses
    n->mtu=1500;
    n->flags=NETIF_FLAG_BROADCAST|NETIF_FLAG_ETHARP|NETIF_FLAG_ETHERNET;
    n->output=etharp_output;
    n->linkoutput=transmit;
    return ERR_OK;
}
static void removeInterface(){
    if(dhcp){udp_remove(dhcp);dhcp=nullptr;}
    if(sharedDhcp){raw_remove(sharedDhcp);sharedDhcp=nullptr;}
    stopRoute();
    netif_set_link_down(&usbNet);
    netif_set_down(&usbNet);
    netif_remove(&usbNet);
}
static void configure(void *on){
    if(on){
        ip4_addr_t ip,mask;
        IP4_ADDR(&ip,router[0],router[1],router[2],1);
        IP4_ADDR(&mask,255,255,255,0);
        if(netif_add(&usbNet,&ip,&mask,IP4_ADDR_ANY4,nullptr,initInterface,tcpip_input)){
            netif_set_up(&usbNet);
            netif_set_link_up(&usbNet);
            if(startRoute(&usbNet)){
                if(adapter_ap){
                    sharedDhcp=raw_new_ip_type(IPADDR_TYPE_V4,17);
                    if(sharedDhcp){
                        raw_bind_netif(sharedDhcp,&usbNet);
                        ip_set_option(sharedDhcp,SOF_BROADCAST);
                        raw_recv(sharedDhcp,usbLease,nullptr);
                        active=true;
                    }
                }else{
                    dhcp=udp_new_ip_type(IPADDR_TYPE_V4);
                    if(dhcp)udp_bind_netif(dhcp,&usbNet);
                    if(dhcp && udp_bind(dhcp,IP4_ADDR_ANY,67)==ERR_OK){
                        ip_set_option(dhcp,SOF_BROADCAST);
                        udp_recv(dhcp,lease,nullptr);
                        active=true;
                    }
                }
            }
            if(!active)removeInterface();
        }
    }else removeInterface();
    xSemaphoreGive(synced);
}
bool beginAdapterUSB(){
    if(usbStarted)return true;
    uint64_t mac=ESP.getEfuseMac();
    memcpy(tud_network_mac_address,&mac,6);
    tud_network_mac_address[0]=(tud_network_mac_address[0]&0xfc)|2;
    snprintf(serialNumber,sizeof(serialNumber),"NET%012llX",mac);
    USB.PID(ARDUINO_USB_PID);
    USB.usbClass(0xef);USB.usbSubClass(2);USB.usbProtocol(1);
    USB.usbVersion(0x0200);
    if(tinyusb_enable_interface(USB_INTERFACE_CUSTOM,TUD_RNDIS_DESC_LEN,descriptors)!=ESP_OK)return false;
    usbStarted=USB.begin();
    return usbStarted;
}
// Probe the PC even if the receive path has gone silent.
// Run in the lwIP thread and do not send probes outside the two local links.
static void refreshNeighbors(void *){
    if(!active)return;
    lastIpTask=millis();
    ip4_addr_t host;
    IP4_ADDR(&host,router[0],router[1],router[2],2);
    if(etharp_request(&usbNet,&host)==ERR_OK)++probes;
    static uint32_t lastGateway;
    if(uint32_t(millis()-lastGateway)<15000)return;
    lastGateway=millis();
    auto sta=netif_default;
    if(sta && sta!=&usbNet && netif_is_up(sta) && netif_is_link_up(sta)
       && (sta->flags&NETIF_FLAG_ETHARP) && !ip4_addr_isany_val(*netif_ip4_gw(sta)))
        etharp_request(sta,netif_ip4_gw(sta));
}
void serviceEthernet(){
    static uint32_t last,lastArp;
    const uint32_t now=millis();
    if(!usbStarted || uint32_t(now-last)<100)return;
    last=now;
    if(detached){
        if(uint32_t(now-detachedAt)>=500){
            tud_connect();
            detached=false;
        }
        return;
    }
    const bool ready=tud_ready();
    if(ready)wakeUSB();
    if(bulk.reconnect(now,ready && active && queried,
                      inFlight && uxQueueMessagesWaiting(tx)>=8,completed.load())){
        detached=true;
        detachedAt=now;
        ++reconnects;
        tud_disconnect();
        xQueueReset(tx);
        // netd_open resets the transfer state after host enumeration.
        return;
    }
    if(!active)return;
    if(mediaDown){
        if(uint32_t(now-mediaSince)>=1500)mediaDown=false;
        return;
    }
    if(ready && queried && uint32_t(now-lastArp)>=5000){
        lastArp=now;
        tcpip_try_callback(refreshNeighbors,nullptr);
    }
    const bool waiting=rxBlocked || inFlight || uxQueueMessagesWaiting(tx)!=0;
    const bool stalled=health.stalled(now,ready,waiting,completed.load());
    if(stalled){++stalls;probeRequested=true;}
    if(peer.recover(ready && queried,received.load(),probes.load(),stalled)){
        // Request a fresh link negotiation without detaching the USB device
        // or overwriting an endpoint buffer that the controller still owns.
        ++renegotiations;
        mediaSince=now;
        mediaDown=true;
        wakeUSB();
    }
}
void ethernetStats(char *buffer,size_t size){
    snprintf(buffer,size,"USB %lu/%lu WiFi %lu/%lu\nQ %u/16 NAT %lu Drop %lu USBerr %lu IPerr %lu\nStall %lu TX %d RXblock %d\nOpen %lu Up %lus RAM %uK\nPing %u.%u.%u.1 %lu/%lu Other %lu/%lu\nARP %lu Relink %lu",
        (unsigned long)received.load(),(unsigned long)completed.load(),
        (unsigned long)uplink.load(),(unsigned long)downlink.load(),
        tx?unsigned(uxQueueMessagesWaiting(tx)):0,(unsigned long)natUsed.load(),
        (unsigned long)dropped.load(),(unsigned long)usbErrors.load(),(unsigned long)routeErrors.load(),
        (unsigned long)stalls,int(inFlight.load()),int(rxBlocked.load()),
        (unsigned long)opens.load(),millis()/1000,unsigned(ESP.getFreeHeap()/1024),
        router[0],router[1],router[2],(unsigned long)localIn.load(),(unsigned long)localOut.load(),
        (unsigned long)pingIn.load(),(unsigned long)pingOut.load(),
        (unsigned long)probes.load(),(unsigned long)renegotiations);
    const uint32_t usb=lastUsbTask.load(),ip=lastIpTask.load(),now=millis();
    size_t used=strlen(buffer);
    snprintf(buffer+used,size-used,"\nUSB reset %lu EP %lx\nUSB/IP age %lu/%lus",
        (unsigned long)reconnects,(unsigned long)bulkState.load(),
        (unsigned long)((now-usb)/1000),(unsigned long)((now-ip)/1000));
}
void stopEthernet(){
    if(!active.exchange(false))return;
    while(tcpip_callback(configure,nullptr)!=ERR_OK)delay(5);
    xSemaphoreTake(synced,portMAX_DELAY);
    xQueueReset(tx);
    health=LinkHealth{};
    mediaDown=false;
    wakeUSB();
}
bool startEthernet(IPAddress gateway,IPAddress dns){
    if(active)return true;
    if(!beginAdapterUSB())return false;
    if(!synced)synced=xSemaphoreCreateBinary();
    if(!tx)tx=xQueueCreate(16,sizeof(Frame));
    if(!tx || !synced)return false;
    peer=PeerHealth(received.load());
    for(int i=0;i<4;i++){router[i]=gateway[i];resolver[i]=dns[i];}
    if(tcpip_callback(configure,&usbNet)!=ERR_OK)return false;
    xSemaphoreTake(synced,portMAX_DELAY);
    if(!active)return false;
    wakeUSB();
    return true;
}
