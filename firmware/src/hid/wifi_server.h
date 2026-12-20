#ifndef WIFI_SERVER_H
#define WIFI_SERVER_H

#include <Arduino.h>
#include <USBHIDKeyboard.h>
#include <USBHIDMouse.h>
#include <USBHIDConsumerControl.h>
#include <WebServer.h>
#include "../browser_ota.h"
extern ApControl radio;

class WiFiAP {
public:
    WiFiAP(USBHIDKeyboard& keyboard, USBHIDMouse& mouse, USBHIDConsumerControl& consumer);

    void begin();
    void handle(void (*change)(bool));
    void releaseInputs();
    bool updating() const { return _browserOta.busy(); }
    String ipAddress() const;

private:
    WebServer _server;
    BrowserOta _browserOta;
    USBHIDKeyboard& _keyboard;
    USBHIDMouse& _mouse;
    USBHIDConsumerControl& _consumer;
    uint16_t _keyDelayMs = 20;
    KeyReport _heldKeys = {};

    void handleRoot();
    void sendJson(int status, const String& body);
    void processCommand(const String& command);
    void pressAndRelease(uint8_t modifiers, uint8_t keycode);
    bool setKeyHeld(uint8_t keycode, bool held);
    void sendHeldKeyReport();
    void typeText(const String& text);
    void setWpm(uint16_t wpm);
    void moveMouse(int x, int y);
    void clickMouse(const String& button, uint8_t count);
    bool setMouseButton(const String& button, bool pressed);
    void scrollMouse(int amount);
    bool sendConsumerControl(const String& control);
};

#endif
