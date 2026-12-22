#pragma once
#include <cstdint>
#include <cstring>
#include <string>
class String {
    std::string text;
public:
    String(const char *v):text(v){}
    String(std::string v):text(v){}
    size_t length()const{return text.size();}
    void toCharArray(char *p,size_t n)const{
        if(n){strncpy(p,text.c_str(),n-1);p[n-1]=0;}
    }
    String operator+(const char *v)const{return text+v;}
    const char *c_str()const{return text.c_str();}
};
