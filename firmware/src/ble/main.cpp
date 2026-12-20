#include <Arduino.h>
#include <BLEDevice.h>
#include <BLE2902.h>
#include <BLEServer.h>
#include <freertos/queue.h>
#include <WiFi.h>
#include "../browser_ota.h"
#include "reliable_link.h"
#include "ble_identity.h"
#include "usb_frame.h"
#include <driver/usb_serial_jtag.h>
#include <hal/usb_serial_jtag_ll.h>

static WebServer updateServer(80);
static BrowserOta browserOta;
static ApControl radio("DPass-Update","DPassUpdate-32");
static volatile bool connected;

static void handleBrowserUpdate() {
    browserOta.tick();
    if(connected)radio.touch();
    radio.poll(updateServer,browserOta.busy());
    if(radio.enabled())updateServer.handleClient();
}

class RadioEvents:public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *c) override { radio.command(c->getValue()); }
};

// Android and Windows speak the same protocol; no file bytes are written to flash.
static constexpr char RX_UUID[] = "9ad17663-0a6e-3ba6-8e46-b0897e153841";
static constexpr char TX_UUID[] = "9ad17663-0a6e-3ba6-8e46-b0897e153842";

struct Packet {
    uint32_t connection;
    uint16_t length;
    uint8_t data[512];
};

static QueueHandle_t pending;
static BLEServer *server;
static BLECharacteristic *tx;
static volatile uint32_t connectionId;
static volatile bool advertiseAgain;
static ReplyCache replies;

class ServerEvents : public BLEServerCallbacks {
    void onConnect(BLEServer *) override { ++connectionId; connected = true; }
    void onDisconnect(BLEServer *) override {
        connected = false;
        ++connectionId;
        advertiseAgain = true;
        xQueueReset(pending);
    }
};

class PacketEvents : public BLECharacteristicCallbacks {
    void onWrite(BLECharacteristic *characteristic) override {
        if (!connected) return;
        const std::string bytes = characteristic->getValue();
        if (bytes.empty() || bytes.size() > 512) return;
        Packet packet = {};
        packet.connection = connectionId;
        packet.length = bytes.size();
        memcpy(packet.data, bytes.data(), bytes.size());
        // Never mutate TX from the BLE callback concurrently with loop().
        // A dropped reliable packet is safely retried by Android.
        xQueueSend(pending, &packet, 0);
    }
};

static bool sameConnection(uint32_t id) { return connected && connectionId == id; }

static uint8_t readAck(uint32_t id) {
    AckMarker ack;
    const uint32_t start = millis();
    while (sameConnection(id) && millis() - start < 10000) {
        uint8_t byte;
        if (usb_serial_jtag_read_bytes(&byte, 1, pdMS_TO_TICKS(10)) == 1 && ack.feed(byte))
            return ack.status ? 1 : 0;
    }
    return 2; // Missing USB acknowledgement, not a PC rejection.
}

static bool readExact(uint8_t *bytes, size_t length, uint32_t id) {
    size_t count = 0;
    const uint32_t start = millis();
    while (count < length && sameConnection(id) && millis() - start < 10000) {
        int n = usb_serial_jtag_read_bytes(bytes + count, length - count, pdMS_TO_TICKS(10));
        if (n > 0) count += n;
    }
    return count == length;
}

void setup() {
    // IDF handles RX only. loop() is the sole TX writer; keep the TX ISR
    // disabled and never call usb_serial_jtag_write_bytes (it re-enables it).
    usb_serial_jtag_driver_config_t usb = {};
    usb.tx_buffer_size = 1024;
    usb.rx_buffer_size = 1024;
    ESP_ERROR_CHECK(usb_serial_jtag_driver_install(&usb));
    usb_serial_jtag_ll_disable_intr_mask(USB_SERIAL_JTAG_INTR_SERIAL_IN_EMPTY);
    pending = xQueueCreate(2, sizeof(Packet));
    if (!pending) abort();

    BLEDevice::init(DPassBle::name);
    BLEDevice::setMTU(247);
    server = BLEDevice::createServer();
    server->setCallbacks(new ServerEvents());
    BLEService *service = server->createService(DPassBle::serviceUuid);
    tx = service->createCharacteristic(TX_UUID, BLECharacteristic::PROPERTY_NOTIFY);
    tx->addDescriptor(new BLE2902());
    BLECharacteristic *rx = service->createCharacteristic(RX_UUID, BLECharacteristic::PROPERTY_WRITE);
    rx->setCallbacks(new PacketEvents());
    service->createCharacteristic(AP_CONTROL,BLECharacteristic::PROPERTY_WRITE)->setCallbacks(new RadioEvents());
    service->start();
    BLEAdvertising *advertising = BLEDevice::getAdvertising();
    BLEAdvertisementData identity;
    identity.addData(std::string(reinterpret_cast<const char*>(DPassBle::advertisement),
                                 sizeof(DPassBle::advertisement)));
    advertising->setScanResponse(false);
    advertising->setAdvertisementData(identity);

    browserOta.begin(updateServer,radio);
    updateServer.on("/", HTTP_GET, []() {
        updateServer.sendHeader("Location", "/update");
        updateServer.send(302, "text/plain", "");
    });
    radio.command("ON");
    radio.poll(updateServer,false);
    // Start after radio/AP initialization, with no dependency on scan responses.
    advertising->start();
}

void loop() {
    handleBrowserUpdate();
    // No BLE/USB traffic while flash is being updated.
    if (browserOta.busy()) { delay(2); return; }
    Packet packet;
    static uint32_t cacheConnection;
    if (cacheConnection != connectionId) { replies.reset(); cacheConnection = connectionId; }
    if (xQueueReceive(pending, &packet, pdMS_TO_TICKS(5)) == pdTRUE && sameConnection(packet.connection)) {
        if (cacheConnection != packet.connection) { replies.reset(); cacheConnection = packet.connection; }
        const bool reliable = packet.data[0] == 0x0a;
        if (reliable) {
            ReplyCache::Decision decision = replies.check(packet.data, packet.length);
            if (decision == ReplyCache::Replay) {
                tx->setValue(const_cast<uint8_t*>(replies.response()), replies.responseSize());
                tx->notify();
                return;
            }
            if (decision == ReplyCache::Reject) return;
        }
        const uint8_t* payload = packet.data + (reliable ? 5 : 0);
        const size_t payloadLength = packet.length - (reliable ? 5 : 0);
        // Do not mistake a previous, late ACK for this transaction's response.
        uint8_t stale[64];
        while (usb_serial_jtag_read_bytes(stale, sizeof(stale), 0) > 0) { }
        bool sent = queueUsbFrame(payload, payloadLength, [](const uint8_t* frame, size_t length) {
            return int(sendUsbPackets(frame, length, [](const uint8_t* bytes, size_t count) {
                const size_t n = usb_serial_jtag_ll_write_txfifo(bytes, count);
                if (n) usb_serial_jtag_ll_txfifo_flush();
                return n;
            }, [] { return millis(); }, [] { delay(1); }));
        });
        uint8_t reply[244] = {};
        const size_t statusOffset = reliable ? 5 : 0;
        if (reliable) memcpy(reply, packet.data, 5);
        reply[statusOffset] = sent ? readAck(packet.connection) : 3;
        size_t replyLength = statusOffset + 1;
        if (!reply[statusOffset] && payload[0] == 8) {
            if (readExact(reply + replyLength, 8, packet.connection)) replyLength += 8;
            else reply[statusOffset] = 2;
        } else if (!reply[statusOffset] && payload[0] == 7) {
            uint8_t length[2];
            if (readExact(length, 2, packet.connection)) {
                size_t count = length[0] | length[1] << 8;
                size_t requested = payloadLength == 3 ? (payload[1] | payload[2] << 8) : 0;
                if (count > 0 && count <= sizeof(reply) - replyLength && count <= requested &&
                    readExact(reply + replyLength, count, packet.connection)) replyLength += count;
                else reply[statusOffset] = 2;
            } else reply[statusOffset] = 2;
        }
        if (sameConnection(packet.connection)) {
            if (reliable) replies.remember(packet.data, packet.length, reply, replyLength);
            tx->setValue(reply, replyLength);
            tx->notify();
        }
    }
    if (!connected && advertiseAgain) {
        advertiseAgain = false;
        server->startAdvertising();
    }
}
