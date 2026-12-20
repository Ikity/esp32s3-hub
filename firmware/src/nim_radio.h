#pragma once
#include <NimBLEDevice.h>
#include "ap_control.h"

// USB OTG builds use NimBLE to fit the same OTA partition as the CDC builds.
class ApWrites:public NimBLECharacteristicCallbacks {
    ApControl &ap;
public:
    explicit ApWrites(ApControl &target):ap(target){}
    void onWrite(NimBLECharacteristic *c,NimBLEConnInfo&) override {
        ap.command(c->getValue());
    }
};
static void startRadio(ApControl& ap,const char *name){
    NimBLEDevice::init(name);
    auto server=NimBLEDevice::createServer();
    server->advertiseOnDisconnect(true);
    auto service=server->createService(AP_SERVICE);
    static ApWrites writes(ap);
    service->createCharacteristic(AP_CONTROL,NIMBLE_PROPERTY::WRITE)->setCallbacks(&writes);
    service->start();
    auto ad=NimBLEDevice::getAdvertising();
    ad->addServiceUUID(AP_SERVICE);
    ad->setName(name);
    ad->start();
}
