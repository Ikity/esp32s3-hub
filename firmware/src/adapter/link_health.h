#pragma once
#include <stdint.h>

// Only a backlog with no USB IN completions is a stall. An idle link, a
// suspended host or an unreachable site must never trigger a USB reset.
class LinkHealth {
    uint32_t previous=0,since=0,lastReset=0;
    bool waiting=false,recovered=false;
public:
    bool stalled(uint32_t now,bool ready,bool pending,uint32_t completed){
        if(!ready || !pending || completed!=previous){
            previous=completed;
            waiting=false;
            return false;
        }
        if(!waiting){waiting=true;since=now;}
        if(uint32_t(now-since)<5000 || (recovered && uint32_t(now-lastReset)<60000))return false;
        waiting=false;
        recovered=true;
        lastReset=now;
        return true;
    }
};
