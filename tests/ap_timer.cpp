#include "../firmware/src/ap_timer.h"
#include <cassert>

int main(){
    ApTimer timer;
    uint32_t now=UINT32_MAX-200000;
    timer.touch(now);
    assert(!timer.expired(now+299999));
    assert(timer.expired(now+300000));
    // An active transfer can last longer than five minutes.
    for(unsigned i=0;i<1000;i++){
        now+=1000;
        timer.activity(now,true);
        assert(!timer.expired(now));
    }
    // A phone can remain on the HID network without sending keys.
    now+=1000;
    timer.activity(now,true); // disconnect event starts a new idle period
    timer.activity(now+299999,false);
    assert(!timer.expired(now+299999));
    assert(timer.expired(now+300000));
}
