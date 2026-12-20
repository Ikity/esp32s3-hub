#pragma once
#include <stdint.h>
#include <string.h>

// One Ethernet peer on the USB cable. The address stays fixed within the
// chosen /24, even across a USB suspend/resume. IPv4 bytes are in wire order.
inline bool makeLease(const uint8_t *in,size_t length,uint8_t *out,const uint8_t *gateway,const uint8_t *dns){
    if(length<244 || in[0]!=1 || in[1]!=1 || in[2]!=6 ||
       memcmp(in+236,"\x63\x82\x53\x63",4))return false;
    uint8_t type=0;
    const uint8_t *requested=nullptr;
    for(size_t p=240;p<length;){
        uint8_t tag=in[p++];
        if(tag==255)break;
        if(!tag)continue;
        if(p==length)return false;
        uint8_t n=in[p++];
        if(n>length-p)return false;
        if(tag==53 && n==1)type=in[p];
        if(tag==54 && n==4 && memcmp(in+p,gateway,4))return false;
        if(tag==50 && n==4)requested=in+p;
        p+=n;
    }
    if(type!=1 && type!=3)return false;
    memset(out,0,300);
    out[0]=2;out[1]=1;out[2]=6;
    memcpy(out+4,in+4,4);
    out[10]=0x80;
    memcpy(out+28,in+28,16);
    memcpy(out+236,in+236,4);
    uint8_t address[]={gateway[0],gateway[1],gateway[2],2};
    bool nak=type==3 && requested && memcmp(requested,address,4);
    uint8_t *opt=out+240;
    *opt++=53;*opt++=1;*opt++=nak?6:type==1?2:5;
    auto add=[&](uint8_t code,const uint8_t *ip){
        *opt++=code;*opt++=4;memcpy(opt,ip,4);opt+=4;
    };
    add(54,gateway);
    if(!nak){
        memcpy(out+16,address,4);
        memcpy(out+20,gateway,4);
        const uint8_t mask[]={255,255,255,0},seconds[]={0,0,14,16};
        add(1,mask);add(3,gateway);add(6,dns);add(51,seconds);
    }
    *opt=255;
    return true;
}
