#include <Arduino.h>
#include <ArduinoOTA.h>
#include <USB.h>
#include <USBHIDKeyboard.h>
#include <USBHIDMouse.h>
#include <USBHIDConsumerControl.h>
#include <WiFi.h>
#include <esp32-hal-cpu.h>

#include "wifi_server.h"
#include "nim_radio.h"

USBHIDKeyboard hidKeyboard;
USBHIDMouse hidMouse;
USBHIDConsumerControl hidConsumer;
WiFiAP wifiAP(hidKeyboard, hidMouse, hidConsumer);

static void networkChanged(bool on){
    if(on){
        WiFi.setTxPower(WIFI_POWER_13dBm);
        ArduinoOTA.begin();
    }else{
        wifiAP.releaseInputs();
        ArduinoOTA.end();
    }
}

void setup() {
    Serial.begin(115200);

    // The controller is latency-light; 80 MHz substantially reduces idle heat.
    setCpuFrequencyMhz(80);

    hidKeyboard.begin();
    hidMouse.begin();
    hidConsumer.begin();
    USB.begin();

    ArduinoOTA.setHostname("esp32-keyboard");
    ArduinoOTA.onStart([]() { Serial.println("OTA update started"); });
    ArduinoOTA.onEnd([]() { Serial.println("OTA update complete"); });
    ArduinoOTA.onError([](ota_error_t error) { Serial.printf("OTA error: %u\n", error); });
    wifiAP.begin();
    radio.command("SHOW");
    wifiAP.handle(networkChanged);
    startRadio(radio,"DP-HID");
}

void loop() {
    if (radio.enabled() && !wifiAP.updating()) ArduinoOTA.handle();
    wifiAP.handle(networkChanged);
    // Yield to FreeRTOS instead of continuously occupying a CPU core.
    delay(2);
}
