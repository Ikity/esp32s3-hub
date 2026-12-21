#include <Arduino.h>
#include <WiFi.h>
#include <WiFiUdp.h>
#include <driver/usb_serial_jtag.h>
#include <hal/usb_serial_jtag_ll.h>
#include <esp_rom_crc.h>
#include "browser_ota.h"
#include "usb_frame.h"

// Only the network side knows TCP. A single stream is served at a time.
static WiFiServer server(53317);
static WiFiClient client;
static Request req;
static Reply reply;
static uint32_t lastIO, lastAd;
static bool firstPacket, discovery;
static char identity[32];

void networkChanged(bool on){
    if(!on){
        client.stop();
        server.end();
        return;
    }
    server=WiFiServer(WiFi.softAPIP(),53317);
    server.begin();
    lastAd=millis()-5000;
}
static void announce(){
    WiFiUDP udp;
    if(!udp.begin(WiFi.softAPIP(),0) || !udp.beginPacket(IPAddress(224,0,0,167),53317)) return;
    udp.printf("{\"alias\":\"DPass-PC\",\"version\":\"2.0\",\"deviceType\":\"desktop\","
               "\"fingerprint\":\"%s\",\"port\":53317,\"protocol\":\"http\",\"announce\":true}",identity);
    udp.endPacket();
    udp.stop();
}
static bool readUSB(uint8_t *p,size_t n,uint32_t start){
    while(n && uint32_t(millis()-start)<1200){
        int k=usb_serial_jtag_read_bytes(p,n,pdMS_TO_TICKS(5));
        if(k>0){p+=k; n-=k;}
    }
    return !n;
}
static bool exchangeFrame(){
    ++req.seq;
    uint8_t *out=(uint8_t*)&req, *in=(uint8_t*)&reply;
    size_t size=offsetof(Request,data)+req.length;
    uint32_t crc=esp_rom_crc32_le(0,out,size);
    memcpy(out+size,&crc,4);
    for(int attempt=0;attempt<3;attempt++){
        while(usb_serial_jtag_read_bytes(in,sizeof(reply),0)>0){}
        if(sendUsbPackets(out,size+4,[](const uint8_t *p,size_t n){
            size_t k=usb_serial_jtag_ll_write_txfifo(p,n);
            if(k) usb_serial_jtag_ll_txfifo_flush();
            return k;
        },[]{return millis();},[]{delayMicroseconds(60);})!=size+4) continue;
        uint32_t start=millis();
        if(!readUSB(in,11,start) || memcmp(in,"DA02",4) || reply.length>block ||
           !readUSB(reply.data,reply.length+4,start)) continue;
        uint32_t check;
        memcpy(&check,reply.data+reply.length,4);
        if(reply.seq==req.seq && check==esp_rom_crc32_le(0,in,11+reply.length)) return true;
    }
    return false;
}
void wifiTransferSetup(){
    usb_serial_jtag_driver_config_t usb={};
    usb.rx_buffer_size=8192;
    usb.tx_buffer_size=1024;
    ESP_ERROR_CHECK(usb_serial_jtag_driver_install(&usb));
    usb_serial_jtag_ll_disable_intr_mask(USB_SERIAL_JTAG_INTR_SERIAL_IN_EMPTY);
    memcpy(req.magic,"DW02",4);
    req.seq=esp_random();
    req.stream=esp_random();
    uint64_t mac=ESP.getEfuseMac();
    snprintf(identity,sizeof(identity),"dpass-%012llx",mac);
    for(int i=0;i<6;i++)req.device[i]=mac>>(40-i*8);
}
bool wifiTransferBusy(){return !discovery && client.connected();}
void wifiTransferTick(ApControl &radio){
    if(!client.connected()){
        client.stop();
        if(WiFi.softAPgetStationNum() && uint32_t(millis()-lastAd)>=5000){
            lastAd=millis();announce();
        }
        client=server.available();
        if(!client){delay(2);return;}
        client.setNoDelay(true);
        firstPacket=discovery=true;
        ++req.stream;
        for(int i=0;i<4;i++) req.ip[i]=client.remoteIP()[i];
        lastIO=millis();
    }
    int n=client.available()?client.read(req.data,block):0;
    req.length=n>0?n:0;
    if(firstPacket && n>0){
        firstPacket=false;
        static const char reg[]="POST /api/localsend/v2/register";
        static const char info[]="GET /api/localsend/v2/info";
        discovery=(req.length>=sizeof(reg)-1 && !memcmp(req.data,reg,sizeof(reg)-1)) ||
                  (req.length>=sizeof(info)-1 && !memcmp(req.data,info,sizeof(info)-1));
        if(!discovery)radio.touch();
    }
    if(!exchangeFrame()){client.stop();return;}
    if(reply.length && client.write(reply.data,reply.length)!=reply.length){client.stop();return;}
    if(req.length || reply.length) lastIO=millis();
    else delay(2);
    if(reply.close || uint32_t(millis()-lastIO)>30000) client.stop();
}
