#pragma once
#include <Arduino.h>
bool beginAdapterUSB();
const char *adapterUSBStatus();
bool startEthernet(IPAddress gateway,IPAddress dns);
void stopEthernet();
void serviceEthernet();
void ethernetStats(char *buffer,size_t size);
