#include "../firmware/src/ap_profile.h"
#include <cassert>
int main(int argc,char **){
    if(argc==1){
        assert(!strcmp(HubAP::name("Net").c_str(),"esp32s3-Net"));
        assert(!strcmp(HubAP::password(),"esp32s3Hub-32"));
        assert(!HubAP::save("bad name","password1"));
        assert(!HubAP::save("bad/name","password1"));
        assert(!HubAP::save("my-board","short"));
        assert(!HubAP::save("abcdefghijklmnopqrstu","password1"));
        assert(!HubAP::save("my-board","парольпароль"));
        assert(HubAP::save("my-board","password1"));
        assert(!strcmp(HubAP::password(),"esp32s3Hub-32")); // next boot only
    }else{
        for(auto mode:{"Net","Update","USB","HID","Link","Share"}){
            assert(!strcmp(HubAP::name(mode).c_str(),(String("my-board-")+mode).c_str()));
            assert(!strcmp(HubAP::password(),"password1"));
        }
    }
}
