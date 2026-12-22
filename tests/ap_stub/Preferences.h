#pragma once
#include <fstream>
#include <cstdlib>
class Preferences {
    bool writable=false;
public:
    bool begin(const char *,bool readOnly){writable=!readOnly;return true;}
    void end(){}
    size_t getBytesLength(const char *){
        std::ifstream in(getenv("AP_TEST_NVS"),std::ios::binary|std::ios::ate);
        return in.good()?size_t(in.tellg()):0;
    }
    size_t getBytes(const char *,void *data,size_t n){
        std::ifstream in(getenv("AP_TEST_NVS"),std::ios::binary);
        in.read((char*)data,n);return in.gcount();
    }
    size_t putBytes(const char *,const void *data,size_t n){
        if(!writable)return 0;
        std::ofstream out(getenv("AP_TEST_NVS"),std::ios::binary);
        out.write((const char*)data,n);return out.good()?n:0;
    }
};
