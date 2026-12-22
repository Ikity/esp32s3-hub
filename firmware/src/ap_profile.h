#pragma once
#include <Arduino.h>
#include <Preferences.h>
#include <stddef.h>
#include <string.h>

namespace HubAP {
struct Profile {
    uint32_t version;
    char prefix[21];
    char password[64];
};
inline bool valid(const Profile &p) {
    if(p.version!=1 || !memchr(p.prefix,0,sizeof(p.prefix)) ||
       !memchr(p.password,0,sizeof(p.password)))return false;
    size_t n=strlen(p.prefix),pw=strlen(p.password);
    if(!n || n>20 || pw<8 || pw>63)return false;
    for(size_t i=0;i<n;++i){
        char c=p.prefix[i];
        if(!(c>='a' && c<='z') && !(c>='A' && c<='Z') &&
           !(c>='0' && c<='9') && c!='-' && c!='_')return false;
    }
    for(size_t i=0;i<pw;++i)
        if((unsigned char)p.password[i]<32 || (unsigned char)p.password[i]>126)return false;
    return true;
}
inline Profile &profile(){
    static Profile p={};
    if(p.version)return p;
    p.version=1;
    strcpy(p.prefix,"esp32s3");
    strcpy(p.password,"esp32s3Hub-32");
    Preferences prefs;
    if(prefs.begin("hub-ap",true)){
        Profile saved={};
        if(prefs.getBytesLength("profile")==sizeof(saved) &&
           prefs.getBytes("profile",&saved,sizeof(saved))==sizeof(saved) && valid(saved))p=saved;
        prefs.end();
    }
    return p;
}
inline String name(const char *suffix){return String(profile().prefix)+"-"+suffix;}
inline const char *password(){return profile().password;}
// One NVS blob: interrupted writes cannot leave prefix and password from
// different revisions. Apply on the next boot, never during an OTA upload.
inline bool save(const String &prefix,const String &password){
    if(prefix.length()>20 || password.length()>63)return false;
    Profile next={1};
    prefix.toCharArray(next.prefix,sizeof(next.prefix));
    password.toCharArray(next.password,sizeof(next.password));
    if(!valid(next))return false;
    Preferences prefs;
    if(!prefs.begin("hub-ap",false))return false;
    bool ok=prefs.putBytes("profile",&next,sizeof(next))==sizeof(next);
    prefs.end();
    return ok;
}
}
