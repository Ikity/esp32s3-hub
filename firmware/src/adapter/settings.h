#pragma once
#include <stdint.h>
#include <string.h>

struct AdapterCommand {
    char mode;
    char ssid[33];
    char password[64];
};

// Each encrypted GATT write fits even the default ATT MTU (23).
// Prefix: byte offset; reassembled payload: SSID length, password length,
// SSID, password. Publish only a complete, contiguous request.
class SettingsBuffer {
    uint8_t bytes[97]={};
    size_t size=0;
public:
    void clear(){memset(bytes,0,sizeof(bytes));size=0;}
    bool append(const uint8_t *p,size_t n,AdapterCommand &out){
        if(n<2 || n>20){clear();return false;}
        if(!p[0])clear();
        if(p[0]!=size || n-1>sizeof(bytes)-size){clear();return false;}
        memcpy(bytes+size,p+1,n-1);
        size+=n-1;
        if(size<2)return false;
        size_t ssid=bytes[0],pass=bytes[1];
        if(!ssid || ssid>32 || pass<8 || pass>63 || size>ssid+pass+2){clear();return false;}
        if(size!=ssid+pass+2)return false;
        if(memchr(bytes+2,0,ssid+pass)){clear();return false;}
        out={};
        out.mode='S';
        memcpy(out.ssid,bytes+2,ssid);
        memcpy(out.password,bytes+2+ssid,pass);
        clear();
        return true;
    }
};
