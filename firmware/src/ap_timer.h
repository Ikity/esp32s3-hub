#pragma once
#include <stdint.h>

class ApTimer {
    uint32_t last=0;
public:
    void touch(uint32_t now){last=now;}
    void activity(uint32_t now,bool inUse){
        if(inUse)touch(now);
    }
    bool expired(uint32_t now) const {return uint32_t(now-last)>=300000UL;}
};
