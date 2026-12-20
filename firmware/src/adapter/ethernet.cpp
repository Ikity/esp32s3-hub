#include "ethernet.h"
#include <USB.h>
#include <esp32-hal-tinyusb.h>
#include <device/usbd_pvt.h>
#include <class/net/net_device.h>
#include <lwip/etharp.h>
#include <lwip/tcpip.h>
#include <lwip/udp.h>
#include <atomic>
#include "dhcp.h"
#include "link_health.h"

extern "C" int adapter_nat_start(struct netif *);
extern "C" void adapter_nat_stop();

static struct netif usbNet;
static udp_pcb *dhcp;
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
static std::atomic<bool> wakePending(false),inFlight(false),rxBlocked(false);
static std::atomic<uint32_t> received(0),completed(0),dropped(0),usbErrors(0);
static std::atomic<uint32_t> uplink(0),downlink(0),routeErrors(0),natUsed(0);
static uint32_t recoveries;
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
    wakePending=false;
    if(tud_ready())netd_service();
}
static void wakeUSB(){
    if(!wakePending.exchange(true))usbd_defer_func(usbWake,nullptr,false);
}

extern "C" void adapter_tx_poll(void *){
    if(active && tud_ready() && tud_network_can_xmit(1514) &&
       xQueueReceive(tx,&consumer,0)==pdTRUE){
        inFlight=true;
        tud_network_xmit(consumer.bytes,consumer.size);
    }
}
extern "C" uint16_t tud_network_xmit_cb(uint8_t *dst,void *src,uint16_t size){
    memcpy(dst,src,size);
    return size;
}
extern "C" void tud_network_init_cb(void){queried=false;inFlight=false;}
extern "C" bool adapter_link_up(){return active.load();}
extern "C" void adapter_rndis_query(){queried=true;}
const char *adapterUSBStatus(){
    if(!usbStarted)return "FAIL";
    if(!tud_mounted())return "WAIT";
    return queried?"RNDIS":"USB";
}
extern "C" bool tud_network_recv_cb(const uint8_t *data,uint16_t len){
    if(!active || len<14 || len>1514)return false;
    if(data[12]!=8 || (data[13]!=0 && data[13]!=6))return false;
    ++received;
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
    if(!active || !tud_ready() || p->tot_len>sizeof(producer.bytes))return ERR_IF;
    producer.size=pbuf_copy_partial(p,producer.bytes,p->tot_len,0);
    if(xQueueSend(tx,&producer,0)!=pdTRUE){++dropped;return ERR_MEM;}
    // The completion callback drains the queue. Do not fill the USB event
    // queue with one redundant deferred callback per Ethernet packet.
    if(!inFlight)wakeUSB();
    return ERR_OK;
}

static uint16_t descriptors(uint8_t *dst,uint8_t *itf){
    uint8_t notif=tinyusb_get_free_in_endpoint(),data=tinyusb_get_free_duplex_endpoint();
    if(!notif || !data)return 0;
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
            udp_sendto_if(pcb,out,&dst,68,&usbNet);
            pbuf_free(out);
        }
    }
    pbuf_free(p);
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
    adapter_nat_stop();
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
            dhcp=udp_new_ip_type(IPADDR_TYPE_V4);
            if(dhcp)udp_bind_netif(dhcp,&usbNet);
            if(dhcp && udp_bind(dhcp,IP4_ADDR_ANY,67)==ERR_OK && adapter_nat_start(&usbNet)){
                ip_set_option(dhcp,SOF_BROADCAST);
                udp_recv(dhcp,lease,nullptr);
                active=true;
            }else removeInterface();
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
// Force a new media-state query and DHCP negotiation on link changes.
static void reenumerate(){
    tud_disconnect();
    queried=false;
    delay(350);
    tud_connect();
}
// Refresh both next-hop ARP entries only during actual forwarding.
// Run in the lwIP thread and do not send probes outside the two local links.
static void refreshNeighbors(void *){
    if(!active)return;
    ip4_addr_t host;
    IP4_ADDR(&host,router[0],router[1],router[2],2);
    etharp_request(&usbNet,&host);
    auto sta=netif_default;
    if(sta && sta!=&usbNet && netif_is_up(sta) && netif_is_link_up(sta)
       && (sta->flags&NETIF_FLAG_ETHARP) && !ip4_addr_isany_val(*netif_ip4_gw(sta)))
        etharp_request(sta,netif_ip4_gw(sta));
}
void serviceEthernet(){
    static uint32_t last,lastArp,previousTraffic;
    const uint32_t now=millis();
    if(!active || uint32_t(now-last)<100)return;
    last=now;
    const bool ready=tud_ready();
    if(ready)wakeUSB();
    if(ready && uint32_t(now-lastArp)>=15000){
        lastArp=now;
        const uint32_t traffic=uplink.load()+downlink.load();
        if(traffic!=previousTraffic && tcpip_try_callback(refreshNeighbors,nullptr)==ERR_OK)
            previousTraffic=traffic;
    }
    const bool waiting=rxBlocked || inFlight || uxQueueMessagesWaiting(tx)!=0;
    if(health.stalled(now,ready,waiting,completed.load())){
        // Keep the STA association, DHCP lease and NAT table intact.
        ++recoveries;
        inFlight=false;
        xQueueReset(tx);
        reenumerate();
    }
}
void ethernetStats(char *buffer,size_t size){
    snprintf(buffer,size,"USB in/out %lu/%lu\nWi-Fi out/in %lu/%lu\nQ %u/8  NAT %lu/192\nDrop %lu  USBerr %lu  IPerr %lu\nUSB reset %lu  RAM %uK",
        (unsigned long)received.load(),(unsigned long)completed.load(),
        (unsigned long)uplink.load(),(unsigned long)downlink.load(),
        tx?unsigned(uxQueueMessagesWaiting(tx)):0,(unsigned long)natUsed.load(),
        (unsigned long)dropped.load(),(unsigned long)usbErrors.load(),(unsigned long)routeErrors.load(),
        (unsigned long)recoveries,unsigned(ESP.getFreeHeap()/1024));
}
void stopEthernet(){
    if(!active.exchange(false))return;
    while(tcpip_callback(configure,nullptr)!=ERR_OK)delay(5);
    xSemaphoreTake(synced,portMAX_DELAY);
    xQueueReset(tx);
    inFlight=false;
    health=LinkHealth{};
    reenumerate();
}
bool startEthernet(IPAddress gateway,IPAddress dns){
    if(active)return true;
    if(!beginAdapterUSB())return false;
    if(!synced)synced=xSemaphoreCreateBinary();
    if(!tx)tx=xQueueCreate(8,sizeof(Frame));
    if(!tx || !synced)return false;
    for(int i=0;i<4;i++){router[i]=gateway[i];resolver[i]=dns[i];}
    if(tcpip_callback(configure,&usbNet)!=ERR_OK)return false;
    xSemaphoreTake(synced,portMAX_DELAY);
    if(!active)return false;
    reenumerate();
    return true;
}
