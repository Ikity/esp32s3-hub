#include "../firmware/src/adapter/dhcp.h"
#include "../firmware/src/adapter/settings.h"
#include <cassert>

int main(){
    uint8_t discover[300]={1,1,6,0,9,8,7,6};
    uint8_t start[]={99,130,83,99,53,1,1,255};
    memcpy(discover+236,start,sizeof(start));
    const uint8_t gw[]={192,168,77,1},dns[]={192,168,0,1};
    uint8_t reply[300];
    assert(makeLease(discover,sizeof(discover),reply,gw,dns));
    assert(reply[0]==2 && !memcmp(reply+4,discover+4,4));
    assert(reply[242]==2 && reply[19]==2 && !memcmp(reply+16,gw,3));
    assert(!memcmp(reply+257,gw,4) && !memcmp(reply+263,dns,4));
    discover[242]=3;
    assert(makeLease(discover,244,reply,gw,dns) && reply[242]==5);
    uint8_t requested[]={50,4,10,0,0,2,255};
    memcpy(discover+243,requested,sizeof(requested));
    assert(makeLease(discover,250,reply,gw,dns) && reply[242]==6);
    assert(!makeLease(discover,248,reply,gw,dns));
    discover[243]=54;
    assert(!makeLease(discover,250,reply,gw,dns));

    SettingsBuffer settings;
    AdapterCommand cmd={};
    uint8_t payload[97]={32,63};
    memset(payload+2,'A',32);
    memset(payload+34,'B',63);
    for(size_t offset=0;offset<sizeof(payload);offset+=19){
        uint8_t part[20]={uint8_t(offset)};
        size_t n=sizeof(payload)-offset;
        if(n>19)n=19;
        memcpy(part+1,payload+offset,n);
        assert(settings.append(part,n+1,cmd)==(offset+n==sizeof(payload)));
    }
    assert(cmd.mode=='S' && strlen(cmd.ssid)==32 && strlen(cmd.password)==63);
    assert(!memcmp(payload+2,cmd.ssid,32) && !memcmp(payload+34,cmd.password,63));
    uint8_t truncated[]={0,4,8,'n','a'};
    uint8_t gap[]={5,'m','e'};
    assert(!settings.append(truncated,sizeof(truncated),cmd));
    assert(!settings.append(gap,sizeof(gap),cmd));
    uint8_t invalid[]={0,1,7,'a','1','2','3','4','5','6','7'};
    assert(!settings.append(invalid,sizeof(invalid),cmd));
}
