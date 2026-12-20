#include <Arduino.h>
#include <WiFi.h>
#include <USB.h>
#include <USBMSC.h>
#include <tusb.h>
#include <atomic>
#include <lwip/sockets.h>
#include "browser_ota.h"

// The Android app connects out to the board. Only sector reads go back
// over this socket. The OTA web server is independent of the disk session.
static USBMSC disk;
static WiFiServer listener(53400);
static WiFiClient phone;
static WebServer web(80);
static BrowserOta ota;
static SemaphoreHandle_t ioLock;
static std::atomic<bool> online(false);
static bool attached;
static uint32_t sectors, lastRequest, cached, cachedCount;
static uint8_t cache[16384];

extern "C" bool tud_msc_is_writable_cb(uint8_t) { return false; }

static bool receiveAll(uint8_t *dst, size_t count, uint32_t start) {
    while (count && uint32_t(millis()-start)<1800) {
        int n=recv(phone.fd(),dst,count,MSG_DONTWAIT);
        if (n>0) { dst+=n; count-=n; }
        else if (n<0 && (errno==EAGAIN || errno==EWOULDBLOCK)) delay(1);
        else return false;
    }
    return count==0;
}

// Big-endian LBA and number of sectors. Count 0 asks for a heartbeat.
static bool request(uint32_t lba,uint32_t count) {
    uint32_t query[]={htonl(lba),htonl(count)};
    lastRequest=millis();
    if (send(phone.fd(),query,sizeof(query),MSG_DONTWAIT)!=sizeof(query)) return false;
    uint8_t pong;
    if (!count) return receiveAll(&pong,1,lastRequest) && pong==1;
    cachedCount=0;
    if (!receiveAll(cache,count*512,lastRequest)) return false;
    cached=lba;
    cachedCount=count;
    return true;
}

static int32_t readDisk(uint32_t lba,uint32_t offset,void *buffer,uint32_t size) {
    if (!online || xSemaphoreTake(ioLock,pdMS_TO_TICKS(2200))!=pdTRUE) return -1;
    uint64_t pos=uint64_t(lba)*512+offset;
    bool ok=online && pos+size<=uint64_t(sectors)*512;
    uint32_t done=0;
    while (ok && done<size) {
        uint32_t sector=pos/512;
        if (sector<cached || sector-cached>=cachedCount) {
            uint32_t first=sector & ~31u;
            if (!request(first,std::min<uint32_t>(32,sectors-first))) {
                online=false; ok=false; break;
            }
        }
        uint32_t index=pos-uint64_t(cached)*512;
        uint32_t n=std::min<uint32_t>(size-done,cachedCount*512-index);
        memcpy(static_cast<uint8_t*>(buffer)+done,cache+index,n);
        done+=n;
        pos+=n;
    }
    xSemaphoreGive(ioLock);
    if (!ok) { tud_msc_set_sense(0,0x03,0x11,0); return -1; }
    return done;
}

static void detachDisk() {
    online=false;
    xSemaphoreTake(ioLock,portMAX_DELAY);
    disk.mediaPresent(false);
    if (attached) tud_disconnect();
    phone.stop();
    cachedCount=0;
    xSemaphoreGive(ioLock);
    if (attached) delay(300);
    attached=false;
}

static void mountPhone() {
    phone=listener.available();
    if (!phone) return;
    phone.setNoDelay(true);
    uint32_t hello[2];
    if (!receiveAll(reinterpret_cast<uint8_t*>(hello),8,millis()) ||
        memcmp(hello,"DPS1",4)!=0) { phone.stop(); return; }
    sectors=ntohl(hello[1]);
    // Validate the volume before making media visible to the host.
    if (sectors<65536 || sectors>0x7fffffffu ||
        send(phone.fd(),"DPS1",4,MSG_DONTWAIT)!=4 ||
        !request(0,32) || cache[510]!=0x55 || cache[511]!=0xaa ||
        memcmp(cache+82,"FAT32   ",8)!=0 || !disk.begin(sectors,512)) {
        detachDisk(); return;
    }
    online=true;
    disk.mediaPresent(true);
    attached=true;
    tud_connect();
}

void setup() {
    ioLock=xSemaphoreCreateMutex();
    WiFi.mode(WIFI_AP);
    WiFi.softAP("DPass-USB","DPassUSB-32",6,false,1);
    listener.begin();
    ota.begin(web,0,detachDisk);
    web.begin();
    disk.vendorID("DPass");
    disk.productID("Phone Disk");
    disk.productRevision("1.0");
    disk.onRead(readDisk);
    disk.onWrite([](uint32_t,uint32_t,uint8_t*,uint32_t)->int32_t {
        tud_msc_set_sense(0,0x07,0x27,0); return -1;
    });
    disk.onStartStop([](uint8_t,bool start,bool eject) {
        if (eject && !start) online=false;
        return true;
    });
    disk.mediaPresent(false);
    USB.productName("DPass USB Storage");
    USB.begin();
    tud_disconnect();
}

void loop() {
    web.handleClient();
    ota.tick();
    if (!ota.busy()) {
        if (!attached) mountPhone();
        else if (!online) detachDisk();
        else if (xSemaphoreTake(ioLock,0)==pdTRUE) {
            if (online && uint32_t(millis()-lastRequest)>2000 && !request(0,0)) online=false;
            xSemaphoreGive(ioLock);
        }
    }
    delay(3);
}
