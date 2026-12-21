#include <Arduino.h>
#include <WiFi.h>
#include <NimBLEDevice.h>
#include "../browser_ota.h"
#include "ethernet.h"
#include "settings.h"
#include "proxy.h"
#include <esp_netif_net_stack.h>
#include <lwip/tcpip.h>
#if ARDUINO_USB_MODE
#define NET_VERSION "0.6.0 Wi-Fi"
void wifiTransferSetup();
void wifiTransferTick(ApControl &);
bool wifiTransferBusy();
void networkChanged(bool);
extern "C" void adapter_nat_count(uint32_t){}
extern "C" void adapter_forward_result(int,int){}
static bool routeOK;
static SemaphoreHandle_t synced;
static void routeChange(void *on){
    if(on)routeOK=startRoute(nullptr);
    else stopRoute();
    xSemaphoreGive(synced);
}
static bool changeRoute(bool on){
    if(!synced)synced=xSemaphoreCreateBinary();
    if(!synced)return false;
    while(tcpip_callback(routeChange,on?&routeOK:nullptr)!=ERR_OK)delay(5);
    xSemaphoreTake(synced,portMAX_DELAY);
    return routeOK;
}
const char *adapterUSBStatus(){return "AP";}
void ethernetStats(char *text,size_t size){snprintf(text,size,"Wi-Fi clients %u",WiFi.softAPgetStationNum());}
bool startEthernet(IPAddress,IPAddress){return changeRoute(true);}
void stopEthernet(){if(routeOK){changeRoute(false);routeOK=false;}}
void serviceEthernet(){}
#else
#define NET_VERSION "0.6.0 DWC2"
static void networkChanged(bool){}
static bool wifiTransferBusy(){return false;}
#endif

static const char *service="9ad17663-0a6e-3ba6-8e46-b0897e153860";
static const char *settings="9ad17663-0a6e-3ba6-8e46-b0897e153861";
static const char *stateId="9ad17663-0a6e-3ba6-8e46-b0897e153862";
static NimBLECharacteristic *state;
static WebServer web(80);
static BrowserOta ota;
#if ARDUINO_USB_MODE
static ApControl radio("DPass-Link","DPassLink-32");
#else
static ApControl radio("DPass-Net","DPassNet-32");
#endif
static bool sharing;
static QueueHandle_t commands;
static SettingsBuffer assembly;
static bool station=false,linked=false;
static uint32_t started;
static uint32_t lastStationCheck,lastRetry,linkLosses;
static bool wasOnline;
static IPAddress address;
static AdapterCommand saved={};
static const char *lastUsb=nullptr;
static char lastMessage[24];
static uint32_t webStart=0;
static bool delayed=false;
static portMUX_TYPE statusLock=portMUX_INITIALIZER_UNLOCKED;
static char snapshot[384];
static uint32_t snapshotTime;

static void refreshStatus(){
    static uint32_t updated;
    const char *usb=adapterUSBStatus();
    if(lastUsb && !strcmp(usb,lastUsb) && uint32_t(millis()-updated)<1000)return;
    updated=millis();
    lastUsb=usb;
    char msg[384];
    int used=snprintf(msg,sizeof(msg),"%s|%c|DP-NET " NET_VERSION,lastMessage,usb[0]);
    if(station){
        used+=snprintf(msg+used,sizeof(msg)-used,"  RSSI %d dBm  Wi-Fi loss %lu\n",
            linked?int(WiFi.RSSI()):0,(unsigned long)linkLosses);
        used+=snprintf(msg+used,sizeof(msg)-used,"%s",sharing?"AP DPass-Share • ":"");
        if(saved.route.port)proxyStats(msg+used,sizeof(msg)-used);
        else snprintf(msg+used,sizeof(msg)-used,"DIRECT");
        used=strlen(msg);msg[used++]='\n';
        ethernetStats(msg+used,sizeof(msg)-used);
    }
    portENTER_CRITICAL(&statusLock);
    strcpy(snapshot,msg);
    snapshotTime=updated;
    portEXIT_CRITICAL(&statusLock);
}
static void report(const char *text){
    snprintf(lastMessage,sizeof(lastMessage),"%s",text);
    lastUsb=nullptr;
    refreshStatus();
}

class Control:public NimBLECharacteristicCallbacks {
    void onRead(NimBLECharacteristic *c,NimBLEConnInfo &) override {
        if(c!=state)return;
        // NimBLE runs independently of the Arduino loop. Even a blocked
        // loop must not present an old snapshot as a current reading.
        char msg[448];
        portENTER_CRITICAL(&statusLock);
        strcpy(msg,snapshot);
        uint32_t captured=snapshotTime;
        portEXIT_CRITICAL(&statusLock);
        size_t used=strlen(msg);
        uint32_t now=millis();
        snprintf(msg+used,sizeof(msg)-used,"\nBLE %lus  Loop age %lus",
            (unsigned long)(now/1000),(unsigned long)((now-captured)/1000));
        c->setValue(reinterpret_cast<const uint8_t*>(msg),strlen(msg));
    }
    void onWrite(NimBLECharacteristic *c,NimBLEConnInfo &info) override {
        std::string v=c->getValue();
        AdapterCommand cmd={};
        if(c->getUUID()==NimBLEUUID(settings)){
            c->setValue("2");
            if(!info.isEncrypted() || !assembly.append((const uint8_t*)v.data(),v.size(),cmd))return;
        }else if(v=="SHOW")cmd.mode='V';
        else if(v=="ON")cmd.mode='H';
        else if(v=="OFF")cmd.mode='O';
        else if(v=="START")cmd.mode='R';
        else if(v=="CLEAR")cmd.mode='C';
        else return;
        xQueueOverwrite(commands,&cmd);
    }
};
class Connections:public NimBLEServerCallbacks {
    void onDisconnect(NimBLEServer*,NimBLEConnInfo&,int) override {assembly.clear();}
};
static void bleStart(){
    NimBLEDevice::init("DP-NET");
    // Keep pairing and Android's GATT cache separate from the other modes.
    uint64_t id=ESP.getEfuseMac();
    uint8_t mac[6];memcpy(mac,&id,6);mac[5]|=0xc0;mac[0]^=0x5a;
    NimBLEDevice::setOwnAddr(mac);
    NimBLEDevice::setOwnAddrType(BLE_OWN_ADDR_RANDOM);
    NimBLEDevice::setSecurityAuth(true,false,true);
    auto server=NimBLEDevice::createServer();
    static Connections events;
    server->setCallbacks(&events,false);
    server->advertiseOnDisconnect(true);
    auto svc=server->createService(service);
    static Control control;
    svc->createCharacteristic(AP_CONTROL,NIMBLE_PROPERTY::WRITE)->setCallbacks(&control);
    auto config=svc->createCharacteristic(settings,NIMBLE_PROPERTY::READ|NIMBLE_PROPERTY::READ_ENC|
        NIMBLE_PROPERTY::WRITE|NIMBLE_PROPERTY::WRITE_ENC,20);
    // A nonempty encrypted read completes pairing before any password bytes.
    config->setValue("2");
    config->setCallbacks(&control);
    state=svc->createCharacteristic(stateId,NIMBLE_PROPERTY::READ,448);
    state->setCallbacks(&control);
    report("BOOT");
    svc->start();
    auto adv=NimBLEDevice::getAdvertising();
    adv->addServiceUUID(service);
    adv->setName("DP-NET");
    adv->start();
}

static void stopSharing(){
    if(!sharing)return;
    networkChanged(false);
    // Arduino may keep the AP netif across mode changes. Restore the
    // fixed OTA/LocalSend subnet before returning to DPass-Net/Link.
    IPAddress otaIP(192,168,4,1);
    WiFi.softAPConfig(otaIP,otaIP,IPAddress(255,255,255,0));
    WiFi.softAPdisconnect(true);
    sharing=false;
}
static void stopStation(){
    if(!station)return;
    stopEthernet();
    stopSharing();
    linked=station=false;
    WiFi.disconnect(true,false);
    WiFi.mode(WIFI_OFF);
}
static void recovery(bool hidden){
    stopStation();
    radio.command(hidden?"ON":"SHOW");
    radio.poll(web,false,networkChanged);
    report(radio.enabled()?(hidden?"HIDDEN":"OTA"):"AP FAILED");
}
static void apply(const AdapterCommand &cmd){
    delayed=false;
    if(cmd.mode=='H'||cmd.mode=='V'){recovery(cmd.mode=='H');return;}
    stopStation();
    radio.command("OFF");
    radio.poll(web,false,networkChanged);
    if(cmd.mode=='O'){report("OFF");return;}
    if(cmd.mode=='C'){saved={};report("CLEARED");return;}
    if(cmd.mode=='S')saved=cmd;
    if(cmd.mode=='P')saved.route=cmd.route;
    if(!saved.ssid[0]){report("NO CONFIG");return;}
#if ARDUINO_USB_MODE
    if(!saved.route.ap[0]){report("NEED AP");return;}
#endif
    WiFi.persistent(false);
    WiFi.mode(WIFI_STA);
    WiFi.setAutoReconnect(true);
    // ESP-IDF requires modem sleep for Wi-Fi / Bluetooth coexistence.
    WiFi.setSleep(true);
    WiFi.begin(saved.ssid,saved.password);
    started=lastRetry=millis();
    wasOnline=false;
    station=true;
    report("CONNECTING");
}
static netif *startSharing(IPAddress gateway,IPAddress dns){
    if(!WiFi.mode(WIFI_AP_STA))return nullptr;
    sharing=true;
    gateway[2]=78;
    if(!WiFi.softAPConfig(gateway,gateway,IPAddress(255,255,255,0)) ||
       !WiFi.softAP("DPass-Share",saved.route.ap,WiFi.channel(),false,4))return nullptr;
    auto ap=esp_netif_get_handle_from_ifkey("WIFI_AP_DEF");
    if(!ap)return nullptr;
    auto stopped=esp_netif_dhcps_stop(ap);
    if(stopped!=ESP_OK && stopped!=ESP_ERR_ESP_NETIF_DHCP_ALREADY_STOPPED)return nullptr;
    esp_netif_dns_info_t info={};
    info.ip.type=ESP_IPADDR_TYPE_V4;
    info.ip.u_addr.ip4.addr=uint32_t(dns);
    uint8_t offer=2; // OFFER_DNS
    if(esp_netif_dhcps_option(ap,ESP_NETIF_OP_SET,ESP_NETIF_DOMAIN_NAME_SERVER,&offer,sizeof(offer))!=ESP_OK ||
       esp_netif_set_dns_info(ap,ESP_NETIF_DNS_MAIN,&info)!=ESP_OK ||
       esp_netif_dhcps_start(ap)!=ESP_OK)return nullptr;
    return (netif*)esp_netif_get_netif_impl(ap);
}
static void maintain(){
    if(uint32_t(millis()-lastStationCheck)<500)return;
    lastStationCheck=millis();
    auto ip=WiFi.localIP();
    bool up=WiFi.status()==WL_CONNECTED && uint32_t(ip)!=0;
    if(linked && (!up || ip!=address)){
        ++linkLosses;
        stopEthernet();stopSharing();linked=false;started=lastRetry=millis();report("CONNECTING");
    }
    if(linked)return;
    if(!up){
        if(wasOnline){
            // Some disconnect reasons are not retried by Arduino WiFi.
            if(WiFi.status()!=WL_CONNECTED && uint32_t(millis()-lastRetry)>=15000){
                lastRetry=millis();
                WiFi.reconnect();
            }
        }else if(uint32_t(millis()-started)>60000){
            stopStation();
            report("WIFI FAILED");
        }
        return;
    }
    IPAddress dns=WiFi.dnsIP(0);
    if(!uint32_t(dns))dns=WiFi.gatewayIP();
    if(saved.route.port)dns=IPAddress(1,1,1,1);
    IPAddress gateway=ip[0]==192?IPAddress(172,26,77,1):IPAddress(192,168,77,1);
    netif *ap=nullptr;
    if(saved.route.ap[0]){
        ap=startSharing(gateway,dns);
        if(!ap){stopStation();report("AP FAILED");return;}
    }
    prepareRoute(saved.route,ap);
    if(!startEthernet(gateway,dns)){
        stopStation();report("USB FAILED");return;
    }
    if(sharing)networkChanged(true);
    address=ip;
    linked=wasOnline=true;
    String status="IP "+ip.toString();
    report(status.c_str());
}
static bool webAccess(){
    if(!web.authenticate("admin","DPassUpdate-32")){
        web.requestAuthentication();
        return false;
    }
    radio.touch();
    web.sendHeader("Cache-Control","no-store");
    return true;
}
static void setupFallback(){
    web.on("/",HTTP_GET,[](){
        if(!webAccess())return;
        String page=F("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
          "<title>DP-NET " NET_VERSION "</title><h2>DP-NET " NET_VERSION "</h2>USB: ");
        page+=adapterUSBStatus();
        page+=F("<p>RNDIS — ПК запросил параметры адаптера. USB — устройство настроено, запросов RNDIS пока нет. "
          "WAIT — нет конфигурации USB. FAIL — USB не запущен.</p>"
          "<h3>Подключение без BLE</h3>"
          "<form action='/network' method='post' autocomplete='off'>"
          "<input name='ssid' required placeholder='SSID 2,4 ГГц'><br>"
          "<input type='password' name='password' minlength='8' required placeholder='Пароль WPA2'><br>"
          "<button>Подключить через 20 секунд</button></form>"
          "<p>Если интернет раздаёт этот же телефон, включите раздачу после отправки формы.</p>"
          "<a href='/update'>Обновить прошивку (OTA)</a>");
        web.send(200,"text/html; charset=utf-8",page);
    });
    web.on("/network",HTTP_POST,[](){
        if(!webAccess())return;
        if(ota.busy()){web.send(409);return;}
        String ssid=web.arg("ssid"),pw=web.arg("password");
        if(!ssid.length() || ssid.length()>32 || pw.length()<8 || pw.length()>63){
            web.send(400,"text/plain; charset=utf-8","SSID: 1–32 байта, пароль: 8–63 байта.");
            return;
        }
        saved={};saved.mode='S';
        ssid.toCharArray(saved.ssid,sizeof(saved.ssid));
        pw.toCharArray(saved.password,sizeof(saved.password));
        web.sendHeader("Connection","close");
        web.send(200,"text/plain; charset=utf-8","Параметры приняты. Включите раздачу 2,4 ГГц сейчас. Через 20 секунд плата начнёт подключение. Для возврата к OTA нажмите RESET.");
        webStart=millis();delayed=true;report("DELAY");
    });
}
void setup(){
    commands=xQueueCreate(1,sizeof(AdapterCommand));
    WiFi.persistent(false);
    ota.begin(web,radio);
#if ARDUINO_USB_MODE
    wifiTransferSetup();
    bleStart();
    report("OFF");
#else
    setupFallback();
    // Recovery must work even without BLE, credentials, router or a USB driver.
    radio.command("SHOW");
    radio.poll(web,false);
    bleStart();
    // Keep an OTA recovery path if a previous boot crashed in the USB stack.
    auto reason=esp_reset_reason();
    if(reason!=ESP_RST_PANIC && reason!=ESP_RST_INT_WDT && reason!=ESP_RST_TASK_WDT && reason!=ESP_RST_WDT)
        beginAdapterUSB();
    report(radio.enabled()?"OTA":"AP FAILED");
#endif
}
void loop(){
    serviceEthernet();
    ota.tick();
    if(radio.enabled())web.handleClient();
    refreshStatus();
    if(ota.busy())delayed=false;
    AdapterCommand cmd;
    if(xQueueReceive(commands,&cmd,0)==pdTRUE && !ota.busy() && !wifiTransferBusy())apply(cmd);
    if(delayed && uint32_t(millis()-webStart)>=20000){
        cmd={};cmd.mode='R';apply(cmd);
    }
    if(station)maintain();
    else if(radio.enabled()){
        radio.poll(web,ota.busy() || wifiTransferBusy(),networkChanged);
        if(!radio.enabled())report("OFF");
    }
#if ARDUINO_USB_MODE
    if((radio.enabled() || sharing) && !ota.busy()){wifiTransferTick(radio);return;}
#endif
    delay(5);
}
