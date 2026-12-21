#pragma once
#include <stdint.h>
#include <string.h>

struct RouteSettings {
    uint8_t ip[4];
    uint16_t port;
    bool fallback;
    char user[33],pass[33],ap[33];
    bool gateway, directPing;
};
struct AdapterCommand {
    char mode;
    char ssid[33];
    char password[64];
    RouteSettings route;
};

// Each encrypted GATT write fits even the default ATT MTU (23).
// Prefix: byte offset; reassembled payload: SSID length, password length,
// SSID, password. Publish only a complete, contiguous request.
class SettingsBuffer {
    uint8_t bytes[204]={};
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
        // v2: marker, flags, IPv4, port (network order), five byte lengths,
        // then SSID, WPA2, SOCKS user/password and optional AP password.
        if(bytes[0]==0xfe){
            if(size<13)return false;
            auto n=bytes+8;
            size_t total=13+n[0]+n[1]+n[2]+n[3]+n[4];
            uint16_t port=(bytes[6]<<8)|bytes[7];
            if(bytes[1]>7 || n[0]>32 || n[1]>63 || (n[0]?n[1]<8:n[1]!=0) ||
               n[2]>32 || n[3]>32 || (!n[2]!=!n[3]) ||
               n[4]>32 || (n[4] && n[4]<8) || size>total ||
               (port?(!(bytes[1]&2) && (!bytes[2] || bytes[2]>=224 || bytes[2]==127)):(bytes[1] || n[2]))){
                clear();return false;
            }
            if(size<total)return false;
            if(memchr(bytes+13,0,total-13)){clear();return false;}
            out={};out.mode=n[0]?'S':'P';
            auto &r=out.route;
            r.port=port;r.fallback=bytes[1]&1;r.gateway=bytes[1]&2;
            r.directPing=bytes[1]&4;
            memcpy(r.ip,bytes+2,4);
            char *fields[]={out.ssid,out.password,r.user,r.pass,r.ap};
            size_t pos=13;
            for(int i=0;i<5;i++){memcpy(fields[i],bytes+pos,n[i]);pos+=n[i];}
            clear();return true;
        }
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
