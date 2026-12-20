#include <Arduino.h>
#include <WiFi.h>
#include <USB.h>
#include <USBMSC.h>
#include <tusb.h>
#include <atomic>
#include <lwip/sockets.h>
#include "browser_ota.h"
#include "nim_radio.h"

// The Android app owns the disk. No sector data is stored in ESP flash.
static USBMSC disk;
static WiFiServer listener(53400);
static WiFiClient phone;
static WebServer web(80);
static BrowserOta ota;
static ApControl radio("DPass-USB","DPassUSB-32");
static SemaphoreHandle_t ioLock, diskLock;
static std::atomic<bool> online(false);
static std::atomic<bool> writable(false);
static constexpr uint32_t NONE=UINT32_MAX;
static std::atomic<uint32_t> ahead(NONE);
static bool attached;
static uint32_t sectors, lastRequest;
struct Page {
    uint32_t first=NONE, count=0;
    uint8_t bytes[16384];
    bool contains(uint32_t lba) const { return lba>=first && lba-first<count; }
};
static Page pages[2];
static Page *current=&pages[0], *spare=&pages[1];

extern "C" bool tud_msc_is_writable_cb(uint8_t) { return writable && online; }

static bool receiveAll(uint8_t *dst, size_t count, uint32_t start) {
    while (count && uint32_t(millis()-start)<5000) {
        int n=recv(phone.fd(),dst,count,MSG_DONTWAIT);
        if (n>0) { dst+=n; count-=n; }
        else if (n<0 && (errno==EAGAIN || errno==EWOULDBLOCK)) delay(1);
        else return false;
    }
    return count==0;
}

static bool sendAll(const uint8_t *p,size_t n) {
    while(n && uint32_t(millis()-lastRequest)<5000){
        int k=send(phone.fd(),p,n,MSG_DONTWAIT);
        if(k>0){p+=k;n-=k;}
        else if(k<0 && (errno==EAGAIN || errno==EWOULDBLOCK)) delay(1);
        else return false;
    }
    return n==0;
}

// Big-endian LBA and sector count. Zero is heartbeat, high bit is WRITE.
static bool request(uint32_t lba,uint32_t count,Page *page=nullptr,const uint8_t *data=nullptr) {
    if(data)count|=0x80000000u;
    uint32_t query[]={htonl(lba),htonl(count)};
    lastRequest=millis();
    if (!sendAll(reinterpret_cast<uint8_t*>(query),sizeof(query))) return false;
    if(data && !sendAll(data,(count&0x7fffffffu)*512))return false;
    uint8_t pong;
    if (!page) return receiveAll(&pong,1,lastRequest) && pong==1;
    page->count=0;
    if (!receiveAll(page->bytes,count*512,lastRequest)) return false;
    page->first=lba;
    page->count=count;
    return true;
}

static int32_t readDisk(uint32_t lba,uint32_t offset,void *buffer,uint32_t size) {
    if (!online || xSemaphoreTake(diskLock,pdMS_TO_TICKS(5200))!=pdTRUE) return -1;
    uint64_t pos=uint64_t(lba)*512+offset;
    bool ok=online && pos+size<=uint64_t(sectors)*512;
    uint32_t done=0;
    while (ok && done<size) {
        uint32_t sector=pos/512;
        if (!current->contains(sector)) {
            uint32_t first=sector & ~31u;
            xSemaphoreTake(ioLock,portMAX_DELAY);
            ahead=NONE;
            ok=online && (spare->contains(sector) ||
                request(first,std::min<uint32_t>(32,sectors-first),spare));
            if(ok)std::swap(current,spare);
            else online=false;
            xSemaphoreGive(ioLock);
            if(!ok)break;
        }
        uint32_t index=pos-uint64_t(current->first)*512;
        uint32_t n=std::min<uint32_t>(size-done,current->count*512-index);
        memcpy(static_cast<uint8_t*>(buffer)+done,current->bytes+index,n);
        // While TinyUSB drains this page, loop() fetches the next one.
        if(index+n>=4096 && current->first+current->count<sectors)
            ahead=current->first+current->count;
        done+=n;
        pos+=n;
    }
    xSemaphoreGive(diskLock);
    if (!ok) { tud_msc_set_sense(0,0x03,0x11,0); return -1; }
    return done;
}

static int32_t writeDisk(uint32_t lba,uint32_t offset,uint8_t *buffer,uint32_t size){
    if(!online || !writable){tud_msc_set_sense(0,0x07,0x27,0);return -1;}
    uint64_t pos=uint64_t(lba)*512+offset;
    if(pos%512 || size%512 || !size || size>16384 || pos+size>uint64_t(sectors)*512)return -1;
    xSemaphoreTake(diskLock,portMAX_DELAY);
    xSemaphoreTake(ioLock,portMAX_DELAY);
    ahead=NONE;
    current->count=spare->count=0;
    bool ok=online && writable && request(pos/512,size/512,nullptr,buffer);
    if(!ok)online=false;
    xSemaphoreGive(ioLock);
    xSemaphoreGive(diskLock);
    if(!ok){tud_msc_set_sense(0,0x03,0x0c,0);return -1;}
    return size;
}

static void detachDisk() {
    online=false;
    xSemaphoreTake(diskLock,portMAX_DELAY);
    writable=false;
    ahead=NONE;
    disk.mediaPresent(false);
    if (attached) tud_disconnect();
    phone.stop();
    current->count=spare->count=0;
    xSemaphoreGive(diskLock);
    if (attached) delay(300);
    attached=false;
}

static void mountPhone() {
    phone=listener.available();
    if (!phone) return;
    phone.setNoDelay(true);
    uint32_t hello[2];
    if (!receiveAll(reinterpret_cast<uint8_t*>(hello),8,millis()) ||
        (memcmp(hello,"DPS1",4)!=0 && memcmp(hello,"DPW1",4)!=0)) { phone.stop(); return; }
    writable=memcmp(hello,"DPW1",4)==0;
    sectors=ntohl(hello[1]);
    // Validate the volume before making media visible to the host.
    if (sectors<65536 || sectors>0x7fffffffu ||
        send(phone.fd(),hello,4,MSG_DONTWAIT)!=4 ||
        !request(0,32,current) || current->bytes[510]!=0x55 || current->bytes[511]!=0xaa ||
        memcmp(current->bytes+82,"FAT32   ",8)!=0 || !disk.begin(sectors,512)) {
        detachDisk(); return;
    }
    online=true;
    disk.mediaPresent(true);
    attached=true;
    tud_connect();
}

static void networkChanged(bool on){
    if(on){WiFi.setSleep(false);listener.begin();}
    else listener.end();
}

void setup() {
    ioLock=xSemaphoreCreateMutex();
    diskLock=xSemaphoreCreateMutex();
    ota.begin(web,radio,detachDisk);
    radio.command("SHOW");
    radio.poll(web,false,networkChanged);
    startRadio(radio,"DP-USB");
    disk.vendorID("DPass");
    disk.productID("Phone Disk");
    disk.productRevision("1.0");
    disk.onRead(readDisk);
    disk.onWrite(writeDisk);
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
    ota.tick();
    radio.poll(web,attached||ota.busy(),networkChanged);
    if(!radio.enabled()){delay(15);return;}
    web.handleClient();
    if (!ota.busy()) {
        if (!attached) mountPhone();
        else if (!online) detachDisk();
        else if (xSemaphoreTake(ioLock,0)==pdTRUE) {
            uint32_t next=ahead.exchange(NONE);
            if(online && next<sectors && !spare->contains(next)){
                if(!request(next,std::min<uint32_t>(32,sectors-next),spare))online=false;
            }else if (online && uint32_t(millis()-lastRequest)>2000 && !request(0,0)) online=false;
            xSemaphoreGive(ioLock);
        }
    }
    delay(1);
}
