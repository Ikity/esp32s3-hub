#pragma once
#include <stdint.h>

// Media changes cannot release a transfer still owned by the controller.
// One last-resort detach per outage; only a sustained recovery rearms it.
class BulkHealth {
    uint32_t previous=0,since=0,resetAt=0,resetCount=0;
    bool waiting=false,locked=false;
public:
    bool reconnect(uint32_t now,bool ready,bool blocked,uint32_t completed){
        if(locked && uint32_t(now-resetAt)>=120000 && uint32_t(completed-resetCount)>=64)
            locked=false;
        if(!ready || !blocked || previous!=completed || locked){
            previous=completed;
            waiting=false;
            return false;
        }
        if(!waiting){waiting=true;since=now;}
        if(uint32_t(now-since)<12000)return false;
        locked=true;resetCount=completed;resetAt=now;waiting=false;
        return true;
    }
};

// One media renegotiation per outage. Require a previously responsive PC
// and three unanswered ARP probes, or a confirmed transmit stall.
class PeerHealth {
    uint32_t previous=0,probes=0;
    bool seen=false,attempted=false;
public:
    explicit PeerHealth(uint32_t rx=0):previous(rx){}
    bool recover(bool ready,uint32_t rx,uint32_t sent,bool stalled){
        if(!ready || rx!=previous){
            seen=ready;
            previous=rx;
            probes=sent;
            if(ready)attempted=false;
        }
        if(!ready || attempted || (!stalled && (!seen || uint32_t(sent-probes)<4)))return false;
        attempted=true;
        return true;
    }
};

// Detect a backlog with no USB IN completions.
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
