#include "wifi_server.h"

#include <WiFi.h>

namespace {
constexpr uint8_t kModifierCtrl = 0x01;
constexpr uint8_t kModifierShift = 0x02;
constexpr uint8_t kModifierAlt = 0x04;
constexpr uint8_t kModifierGui = 0x08;

bool parseNumber(const String& text, uint8_t& value) {
    char* end = nullptr;
    const unsigned long number = strtoul(text.c_str(), &end, 0);
    if (end == text.c_str() || *end != '\0' || number > 0xFF) {
        return false;
    }
    value = static_cast<uint8_t>(number);
    return true;
}

uint8_t mouseButton(const String& text) {
    String button = text;
    button.toLowerCase();
    if (button == "left") return MOUSE_LEFT;
    if (button == "right") return MOUSE_RIGHT;
    if (button == "middle") return MOUSE_MIDDLE;
    return 0;
}

uint16_t consumerUsage(const String& text) {
    String control = text;
    control.toLowerCase();
    if (control == "play" || control == "pause") return CONSUMER_CONTROL_PLAY_PAUSE;
    if (control == "next") return CONSUMER_CONTROL_SCAN_NEXT;
    if (control == "previous") return CONSUMER_CONTROL_SCAN_PREVIOUS;
    if (control == "mute") return CONSUMER_CONTROL_MUTE;
    if (control == "volume_up") return CONSUMER_CONTROL_VOLUME_INCREMENT;
    if (control == "volume_down") return CONSUMER_CONTROL_VOLUME_DECREMENT;
    if (control == "calculator") return CONSUMER_CONTROL_CALCULATOR;
    if (control == "browser") return CONSUMER_CONTROL_LOCAL_BROWSER;
    if (control == "email") return CONSUMER_CONTROL_EMAIL_READER;
    if (control == "search") return CONSUMER_CONTROL_SEARCH;
    if (control == "home") return CONSUMER_CONTROL_HOME;
    if (control == "back") return CONSUMER_CONTROL_BACK;
    if (control == "forward") return CONSUMER_CONTROL_FORWARD;
    if (control == "refresh") return CONSUMER_CONTROL_REFRESH;
    if (control == "bookmarks") return CONSUMER_CONTROL_BOOKMARKS;
    return 0;
}

bool characterToKey(char character, uint8_t& modifiers, uint8_t& keycode) {
    modifiers = 0;
    if (character >= 'a' && character <= 'z') {
        keycode = 0x04 + character - 'a';
        return true;
    }
    if (character >= 'A' && character <= 'Z') {
        modifiers = kModifierShift;
        keycode = 0x04 + character - 'A';
        return true;
    }
    if (character >= '1' && character <= '9') {
        keycode = 0x1E + character - '1';
        return true;
    }
    if (character == '0') {
        keycode = 0x27;
        return true;
    }

    switch (character) {
        case ' ': keycode = 0x2C; return true;
        case '\n': keycode = 0x28; return true;
        case '\t': keycode = 0x2B; return true;
        case '-': keycode = 0x2D; return true;
        case '_': modifiers = kModifierShift; keycode = 0x2D; return true;
        case '=': keycode = 0x2E; return true;
        case '+': modifiers = kModifierShift; keycode = 0x2E; return true;
        case '[': keycode = 0x2F; return true;
        case '{': modifiers = kModifierShift; keycode = 0x2F; return true;
        case ']': keycode = 0x30; return true;
        case '}': modifiers = kModifierShift; keycode = 0x30; return true;
        case '\\': keycode = 0x31; return true;
        case '|': modifiers = kModifierShift; keycode = 0x31; return true;
        case ';': keycode = 0x33; return true;
        case ':': modifiers = kModifierShift; keycode = 0x33; return true;
        case '\'': keycode = 0x34; return true;
        case '"': modifiers = kModifierShift; keycode = 0x34; return true;
        case '`': keycode = 0x35; return true;
        case '~': modifiers = kModifierShift; keycode = 0x35; return true;
        case ',': keycode = 0x36; return true;
        case '<': modifiers = kModifierShift; keycode = 0x36; return true;
        case '.': keycode = 0x37; return true;
        case '>': modifiers = kModifierShift; keycode = 0x37; return true;
        case '/': keycode = 0x38; return true;
        case '?': modifiers = kModifierShift; keycode = 0x38; return true;
        case '!': modifiers = kModifierShift; keycode = 0x1E; return true;
        case '@': modifiers = kModifierShift; keycode = 0x1F; return true;
        case '#': modifiers = kModifierShift; keycode = 0x20; return true;
        case '$': modifiers = kModifierShift; keycode = 0x21; return true;
        case '%': modifiers = kModifierShift; keycode = 0x22; return true;
        case '^': modifiers = kModifierShift; keycode = 0x23; return true;
        case '&': modifiers = kModifierShift; keycode = 0x24; return true;
        case '*': modifiers = kModifierShift; keycode = 0x25; return true;
        case '(': modifiers = kModifierShift; keycode = 0x26; return true;
        case ')': modifiers = kModifierShift; keycode = 0x27; return true;
        default: return false;
    }
}

uint8_t parseModifiers(const String& text) {
    uint8_t modifiers = 0;
    int start = 0;
    while (start < text.length()) {
        int end = text.indexOf('+', start);
        if (end < 0) {
            end = text.length();
        }
        String token = text.substring(start, end);
        token.toLowerCase();
        if (token == "ctrl" || token == "control") modifiers |= kModifierCtrl;
        if (token == "shift") modifiers |= kModifierShift;
        if (token == "alt") modifiers |= kModifierAlt;
        if (token == "gui" || token == "win" || token == "meta") modifiers |= kModifierGui;
        start = end + 1;
    }
    return modifiers;
}
}  // namespace

WiFiAP::WiFiAP(USBHIDKeyboard& keyboard, USBHIDMouse& mouse, USBHIDConsumerControl& consumer)
    : _server(80), _keyboard(keyboard), _mouse(mouse), _consumer(consumer) {}

ApControl radio("ESP32Keyboard","12345678");
void WiFiAP::begin() {
    _server.on("/", HTTP_GET, [this]() { handleRoot(); });
    _server.on("/status", HTTP_GET, [this]() {
        sendJson(200, "{\"ok\":true,\"ip\":\"" + ipAddress() + "\"}");
    });
    _browserOta.begin(_server,radio);
    _server.onNotFound([this]() { sendJson(404, "{\"ok\":false,\"error\":\"not found\"}"); });
}

void WiFiAP::releaseInputs(){
    _heldKeys={};
    sendHeldKeyReport();
    _mouse.release(MOUSE_LEFT | MOUSE_RIGHT | MOUSE_MIDDLE);
}

void WiFiAP::handle(void (*change)(bool)) {
    _browserOta.tick();
    // A connected keyboard must survive long pauses between keystrokes.
    // Only the automatic timer is suppressed; manual BLE OFF still works.
    radio.poll(_server,_browserOta.busy(),change,true);
    if(radio.enabled())_server.handleClient();
}

String WiFiAP::ipAddress() const {
    return WiFi.softAPIP().toString();
}

void WiFiAP::handleRoot() {
    if (_browserOta.busy()) {
        sendJson(503, "{\"ok\":false,\"error\":\"firmware update in progress\"}");
        return;
    }
    if (!_server.hasArg("command")) {
        sendJson(400, "{\"ok\":false,\"error\":\"missing command\"}");
        return;
    }
    processCommand(_server.arg("command"));
    radio.touch();
}

void WiFiAP::sendJson(int status, const String& body) {
    _server.send(status, "application/json", body);
}

void WiFiAP::processCommand(const String& command) {
    if (command.startsWith("KEYDOWN:") || command.startsWith("KEYUP:")) {
        const bool held = command.startsWith("KEYDOWN:");
        uint8_t keycode = 0;
        const int valueStart = held ? 8 : 6;
        if (!parseNumber(command.substring(valueStart), keycode) || !setKeyHeld(keycode, held)) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid or full held key state\"}");
            return;
        }
    } else if (command.startsWith("KEY:")) {
        uint8_t keycode = 0;
        if (!parseNumber(command.substring(4), keycode)) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid keycode\"}");
            return;
        }
        pressAndRelease(0, keycode);
    } else if (command.startsWith("TEXT:")) {
        typeText(command.substring(5));
    } else if (command.startsWith("CMD:")) {
        const int separator = command.lastIndexOf(':');
        if (separator <= 4) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid combo\"}");
            return;
        }
        uint8_t keycode = 0;
        if (!parseNumber(command.substring(separator + 1), keycode)) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid keycode\"}");
            return;
        }
        pressAndRelease(parseModifiers(command.substring(4, separator)), keycode);
    } else if (command.startsWith("WPM:")) {
        const uint16_t wpm = command.substring(4).toInt();
        if (wpm < 10 || wpm > 300) {
            sendJson(400, "{\"ok\":false,\"error\":\"WPM must be 10-300\"}");
            return;
        }
        setWpm(wpm);
    } else if (command.startsWith("MOUSE:")) {
        const int separator = command.indexOf(':', 6);
        if (separator < 0) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid mouse movement\"}");
            return;
        }
        moveMouse(command.substring(6, separator).toInt(), command.substring(separator + 1).toInt());
    } else if (command.startsWith("CLICK:")) {
        clickMouse(command.substring(6), 1);
    } else if (command.startsWith("DOUBLE:")) {
        clickMouse(command.substring(7), 2);
    } else if (command.startsWith("MOUSEDOWN:")) {
        if (!setMouseButton(command.substring(10), true)) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid mouse button\"}");
            return;
        }
    } else if (command.startsWith("MOUSEUP:")) {
        if (!setMouseButton(command.substring(8), false)) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid mouse button\"}");
            return;
        }
    } else if (command.startsWith("SCROLL:")) {
        scrollMouse(command.substring(7).toInt());
    } else if (command.startsWith("CONSUMER:")) {
        if (!sendConsumerControl(command.substring(9))) {
            sendJson(400, "{\"ok\":false,\"error\":\"invalid consumer control\"}");
            return;
        }
    } else {
        sendJson(400, "{\"ok\":false,\"error\":\"unknown command\"}");
        return;
    }
    sendJson(200, "{\"ok\":true}");
}

void WiFiAP::pressAndRelease(uint8_t modifiers, uint8_t keycode) {
    KeyReport report = _heldKeys;
    report.modifiers |= modifiers;
    for (uint8_t& key : report.keys) {
        if (key == keycode) {
            break;
        }
        if (key == 0) {
            key = keycode;
            break;
        }
    }
    _keyboard.sendReport(&report);
    delay(_keyDelayMs);
    sendHeldKeyReport();
    delay(_keyDelayMs);
}

bool WiFiAP::setKeyHeld(uint8_t keycode, bool held) {
    if (keycode == 0) {
        return false;
    }
    for (uint8_t& key : _heldKeys.keys) {
        if (key == keycode) {
            if (!held) {
                key = 0;
                sendHeldKeyReport();
            }
            return true;
        }
    }
    if (!held) {
        return true;
    }
    for (uint8_t& key : _heldKeys.keys) {
        if (key == 0) {
            key = keycode;
            sendHeldKeyReport();
            return true;
        }
    }
    return false;
}

void WiFiAP::sendHeldKeyReport() {
    _keyboard.sendReport(&_heldKeys);
}

void WiFiAP::typeText(const String& text) {
    for (size_t index = 0; index < text.length(); ++index) {
        uint8_t modifiers = 0;
        uint8_t keycode = 0;
        if (characterToKey(text[index], modifiers, keycode)) {
            pressAndRelease(modifiers, keycode);
        }
    }
}

void WiFiAP::setWpm(uint16_t wpm) {
    _keyDelayMs = constrain(60000U / (wpm * 5U) / 2U, 2U, 100U);
}

void WiFiAP::moveMouse(int x, int y) {
    while (x != 0 || y != 0) {
        const int8_t stepX = constrain(x, -127, 127);
        const int8_t stepY = constrain(y, -127, 127);
        _mouse.move(stepX, stepY);
        x -= stepX;
        y -= stepY;
    }
}

void WiFiAP::clickMouse(const String& button, uint8_t count) {
    const uint8_t hidButton = mouseButton(button);
    if (hidButton == 0) {
        return;
    }
    for (uint8_t index = 0; index < count; ++index) {
        _mouse.click(hidButton);
        delay(50);
    }
}

bool WiFiAP::setMouseButton(const String& button, bool pressed) {
    const uint8_t hidButton = mouseButton(button);
    if (hidButton == 0) {
        return false;
    }
    if (pressed) {
        _mouse.press(hidButton);
    } else {
        _mouse.release(hidButton);
    }
    return true;
}

void WiFiAP::scrollMouse(int amount) {
    while (amount != 0) {
        const int8_t step = constrain(amount, -127, 127);
        _mouse.move(0, 0, step);
        amount -= step;
    }
}

bool WiFiAP::sendConsumerControl(const String& control) {
    const uint16_t usage = consumerUsage(control);
    if (usage == 0) {
        return false;
    }
    _consumer.press(usage);
    delay(_keyDelayMs);
    _consumer.release();
    delay(_keyDelayMs);
    return true;
}
