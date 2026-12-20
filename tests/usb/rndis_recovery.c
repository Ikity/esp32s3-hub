#include <assert.h>
#include "../../firmware/src/adapter/vendor/ecm_rndis_device.c"

// Host simulation of the TinyUSB endpoint API, including rejected submits.
enum { IN=0x82, OUT=2, NOTIFY=0x81 };
static bool busy[256],blocked;
static int reject,completions,errors,packets;
static uint16_t lengths[256];
static uint8_t sample[1514];

bool usbd_edpt_busy(uint8_t port,uint8_t ep){return busy[ep];}
bool usbd_edpt_stalled(uint8_t port,uint8_t ep){return false;}
bool usbd_edpt_xfer(uint8_t port,uint8_t ep,uint8_t *buf,uint16_t size){
    assert(!busy[ep]);
    if(reject==ep){reject=0;return false;}
    busy[ep]=true;
    lengths[ep]=size;
    if(ep==IN && size){
        assert(size>=44 && size<=1558);
        assert(!memcmp(buf+44,sample,size-44));
        ++packets;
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
    for(int i=1;i<=20000;i++){
        uint16_t n=i%2?84:1514; // 128-byte RNDIS packet needs a ZLP
        memset(sample,i,sizeof(sample));
        if(i%13==0)reject=IN;
        tud_network_xmit(sample,n);
        netd_service();
        assert(!can_xmit && busy[IN]);
        if(i%7==0 && n==84)reject=IN;
        finish(IN);
        netd_service();
        if(n==84){assert(lengths[IN]==0);finish(IN);}
        assert(can_xmit && completions==i && packets==i);
        if(i%23==0)reject=OUT;
        finish(OUT);
        netd_service();
        assert(!blocked && busy[OUT]);
    }
    assert(errors>3000);
    tud_network_xmit(sample,128);
    busy[IN]=false;
    netd_xfer_cb(0,IN,XFER_RESULT_FAILED,128);
    netd_service();
    assert(can_xmit && !busy[IN] && packets==20001 && completions==20000);
    return 0;
}
