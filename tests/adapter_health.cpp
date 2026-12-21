#include "../firmware/src/adapter/link_health.h"
#include <cassert>

int main(){
    BulkHealth bulk;
    assert(!bulk.reconnect(0,true,true,100));
    assert(!bulk.reconnect(11000,true,true,101)); // progress resets timer
    assert(!bulk.reconnect(12000,true,true,101));
    assert(!bulk.reconnect(23999,true,true,101));
    assert(bulk.reconnect(24000,true,true,101));
    assert(!bulk.reconnect(25000,false,false,101));
    assert(!bulk.reconnect(300000,true,true,101));
    assert(!bulk.reconnect(320000,true,true,101)); // cannot loop on failed reconnect
    assert(!bulk.reconnect(330000,true,true,165));
    assert(!bulk.reconnect(330100,true,true,165));
    assert(!bulk.reconnect(350000,false,true,165)); // suspend
    assert(!bulk.reconnect(UINT32_MAX-1000,true,true,165));
    assert(bulk.reconnect(10999,true,true,165));
    PeerHealth peer;
    assert(!peer.recover(true,0,10,false)); // no host yet
    assert(!peer.recover(true,1,11,false));
    assert(!peer.recover(true,1,14,false));
    assert(peer.recover(true,1,15,false));
    assert(!peer.recover(true,1,30,true)); // one attempt per outage
    assert(!peer.recover(false,1,31,true));
    assert(!peer.recover(true,2,32,false));
    assert(peer.recover(true,2,32,true));
    LinkHealth h;
    for(uint32_t t=0;t<120000;t+=100){
        assert(!h.stalled(t,true,false,0));  // idle
    }
    for(uint32_t t=120000;t<240000;t+=100){
        assert(!h.stalled(t,true,true,t/1000)); // slow but still draining
    }
    assert(!h.stalled(240000,true,true,239));
    assert(h.stalled(244100,true,true,239));
    for(uint32_t t=244200;t<304100;t+=100){
        assert(!h.stalled(t,true,true,239)); // no reset storm
    }
    assert(h.stalled(304100,true,true,239));
    assert(!h.stalled(400000,false,true,239)); // USB suspend
    assert(!h.stalled(500000,true,true,239));
    assert(!h.stalled(504900,true,true,240));
    assert(!h.stalled(505000,true,false,240));
    assert(!h.stalled(UINT32_MAX-1000,true,true,240));
    assert(!h.stalled(3998,true,true,240));
    assert(h.stalled(3999,true,true,240));
}
