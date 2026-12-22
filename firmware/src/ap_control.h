#pragma once
#include <Arduino.h>
#include <WiFi.h>
#include <WebServer.h>
#include <atomic>
#include "ap_timer.h"
#include "ap_profile.h"

constexpr const char *AP_SERVICE="9ad17663-0a6e-3ba6-8e46-b0897e153850";
constexpr const char *AP_CONTROL="9ad17663-0a6e-3ba6-8e46-b0897e153851";

class ApControl {
    const char *suffix;
    std::atomic<char> pending{0};
    char mode=0;
    ApTimer timer;
    uint32_t sampled=0;
    uint8_t stations=0;
public:
    explicit ApControl(const char* ending):suffix(ending){}
    bool enabled() const{return mode!=0;}
    void touch(){timer.touch(millis());}
    // BLE callbacks only publish a command; all radio/server operations
    // run on the Arduino loop. Repeating ON refreshes the idle window.
    void command(const std::string &value){
        if(value=="OFF")pending='0';
        else if(value=="ON")pending='1';
        else if(value=="SHOW")pending='2';
    }
    void poll(WebServer& web,bool busy,void (*change)(bool)=nullptr,bool keepAssociated=false){
        char cmd=pending.exchange(0);
        if(busy){touch();return;}
        uint32_t now=millis();
        if(mode && (uint32_t(now-sampled)>=1000 || timer.expired(now))){
            sampled=now;
            uint8_t count=WiFi.softAPgetStationNum();
            timer.activity(now,count!=stations || (keepAssociated && count!=0));
            stations=count;
        }
        if(!cmd && mode && timer.expired(now))cmd='0';
        if(!cmd)return;
        if(cmd==mode){touch();return;}
        if(mode){
            if(change)change(false);
            web.stop();
            WiFi.softAPdisconnect(true);
            WiFi.mode(WIFI_OFF);
            mode=0;
            stations=0;
        }
        if(cmd=='0')return;
        String actual=HubAP::name(suffix);
        WiFi.persistent(false);
        WiFi.mode(WIFI_AP);
        if(!WiFi.softAP(actual.c_str(),HubAP::password(),6,cmd=='1',1)){WiFi.mode(WIFI_OFF);return;}
        mode=cmd;
        web.begin();
        if(change)change(true);
        touch();
    }
};
