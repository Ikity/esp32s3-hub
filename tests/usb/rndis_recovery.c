#include <assert.h>
#include "../../firmware/src/adapter/vendor/ecm_rndis_device.c"

// Host simulation of the TinyUSB endpoint API, including rejected submits.
enum { IN=0x82, OUT=2, NOTIFY=0x81 };
static bool busy[256],blocked;
static int reject,completions,errors,packets;
static uint16_t lengths[256];
static uint8_t sample[1514];
static uint8_t wire[1600];
static uint32_t now,wire_len,timeouts;
static bool halted;
uint32_t adapter_millis(void){return now;}
void adapter_pipe_timeout(uint16_t offset,uint16_t total){
    assert(offset==64 && total==172);
    ++timeouts;
}
void usbd_edpt_stall(uint8_t port,uint8_t ep){
    assert(ep==IN && busy[ep]);
    halted=true;
    wire_len=0;
}
static bool link;
bool adapter_link_up(void){return link;}
static rndis_indicate_status_t indication;
bool tud_control_xfer(uint8_t port,const tusb_control_request_t *r,void *buf,uint16_t n){
    assert(n==sizeof(indication));
    memcpy(&indication,buf,n);
    return true;
}
bool tud_control_status(uint8_t port,const tusb_control_request_t *r){return false;}
bool usbd_open_edpt_pair(uint8_t port,const uint8_t *d,uint8_t count,uint8_t type,uint8_t *out,uint8_t *in){return false;}
void tud_network_init_cb(void){}
void rndis_class_set_handler(uint8_t *data,int size){assert(0);}

bool usbd_edpt_busy(uint8_t port,uint8_t ep){return busy[ep];}
bool usbd_edpt_stalled(uint8_t port,uint8_t ep){return ep==IN && halted;}
bool usbd_edpt_xfer(uint8_t port,uint8_t ep,uint8_t *buf,uint16_t size){
    assert(!busy[ep]);
    if(reject==ep){reject=0;return false;}
    busy[ep]=true;
    lengths[ep]=size;
    if(ep==IN && size){
        assert(size<=64 && wire_len+size<=1558);
        memcpy(wire+wire_len,buf,size);
        wire_len+=size;
        if(size<64){
            rndis_data_packet_t hdr;
            memcpy(&hdr,wire,sizeof(hdr));
            uint32_t len=hdr.MessageLength;
            assert(len>=44 && wire_len==len+(len%64==0));
            if(wire_len!=len)assert(wire[len]==0);
            assert(!memcmp(wire+44,sample,len-44));
            ++packets;
            wire_len=0;
        }
    }
    return true;
}
void adapter_rx_blocked(bool b){blocked=b;}
void adapter_usb_error(void){errors++;}
void adapter_tx_done(bool success){if(success)completions++;}
void adapter_tx_poll(void *arg){}
uint16_t tud_network_xmit_cb(uint8_t *dst,void *ref,uint16_t size){
    memcpy(dst,ref,size);return size;
}
bool tud_network_recv_cb(const uint8_t *d,uint16_t n){return false;}
static void finish(uint8_t ep){
    assert(busy[ep]);
    busy[ep]=false;
    netd_xfer_cb(0,ep,XFER_RESULT_SUCCESS,lengths[ep]);
}
int main(void){
    netd_init();
    _netd_itf.ep_in=IN;_netd_itf.ep_out=OUT;_netd_itf.ep_notif=NOTIFY;
    can_xmit=true;
    reject=OUT;
    tud_network_recv_renew();
    assert(blocked && !busy[OUT]);
    netd_service();
    assert(!blocked && busy[OUT]);
    uint8_t note[8]={1};
    netd_report(note,8);netd_report(note,8);
    finish(NOTIFY);
    assert(busy[NOTIFY]);
    finish(NOTIFY);
    initialized=true;
    reply_pending=true;
    link=true;
    netd_service();
    assert(!busy[NOTIFY] && !media_pending);
    reply_pending=false;
    netd_service();
    assert(busy[NOTIFY] && media_pending);
    finish(NOTIFY);
    tusb_control_request_t get={.bmRequestType=0xa1,.bRequest=1,.wLength=512};
    assert(netd_control_xfer_cb(0,CONTROL_STAGE_SETUP,&get));
    assert(indication.MessageType==REMOTE_NDIS_INDICATE_STATUS_MSG);
    assert(indication.Status==RNDIS_STATUS_MEDIA_CONNECT);
    link=false;
    netd_service();
    finish(NOTIFY);
    assert(netd_control_xfer_cb(0,CONTROL_STAGE_SETUP,&get));
    assert(indication.Status==RNDIS_STATUS_MEDIA_DISCONNECT);
    for(int i=1;i<=20000;i++){
        uint16_t n=i%2?84:1514;
        memset(sample,i,sizeof(sample));
        if(i%13==0)reject=IN;
        tud_network_xmit(sample,n);
        netd_service();
        assert(!can_xmit && busy[IN]);
        if(i%7==0)reject=IN;
        while(!can_xmit){
            finish(IN);
            netd_service();
        }
        assert(can_xmit && completions==i && packets==i);
        if(i%23==0)reject=OUT;
        finish(OUT);
        netd_service();
        assert(!blocked && busy[OUT]);
    }
    assert(errors>2300);
    tud_network_xmit(sample,128);
    busy[IN]=false;
    wire_len=0;
    netd_xfer_cb(0,IN,XFER_RESULT_FAILED,0);
    netd_service();
    assert(can_xmit && !busy[IN] && packets==20000 && completions==20000);
    now=UINT32_MAX-100;
    tud_network_xmit(sample,128);
    finish(IN);
    now+=4999;
    netd_service();
    assert(!halted);
    ++now;
    netd_service();
    assert(halted && !can_xmit && timeouts==1);
    now+=60000;
    netd_service();
    assert(timeouts==1 && !can_xmit);
    halted=busy[IN]=false; // host clears the halted pipe
    netd_service();
    assert(can_xmit);
    tud_network_xmit(sample,1514);
    while(!can_xmit)finish(IN);
    assert(packets==20001 && completions==20001);
    return 0;
}
