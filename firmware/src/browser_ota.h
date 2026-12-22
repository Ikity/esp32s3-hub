#pragma once

#include <Arduino.h>
#include <WebServer.h>
#include <Update.h>
#include <esp_ota_ops.h>
#include <esp_app_format.h>
#include "ap_control.h"

// App-only OTA; keep this file identical in the DPass and HID projects.
class BrowserOta {
public:
    void begin(WebServer& server, ApControl& radio, void (*beforeWrite)() = nullptr) {
        detach = beforeWrite;
        http = &server;
        http->on("/ap-profile",HTTP_POST,[this,&radio](){
            if(!authorize())return;
            if(busy()){http->send(409,"text/plain","Busy");return;}
            radio.touch();
            if(!HubAP::save(http->arg("prefix"),http->arg("password"))){
                http->send(400,"text/plain","Invalid profile or NVS write failed");return;
            }
            http->send(200,"text/plain","Saved; restart the board to apply");
        });
        http->on("/update", HTTP_GET, [this,&radio]() {
            if (!authorize()) return;
            radio.touch();
            http->sendHeader("Cache-Control", "no-store");
            http->send(200, "text/html; charset=utf-8", R"HTML(<!doctype html>
<html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>ESP32-S3 OTA</title><h2>Обновление ESP32-S3</h2>
<p>Выберите OTA .bin для ESP32-S3. Не используйте полный образ флеша.
Не отключайте питание. Точка выключается через 5 минут простоя.</p>
<input id="file" type="file" accept=".bin"><button id="go">Обновить</button><pre id="status"></pre>
<script>
const file=document.getElementById('file'),go=document.getElementById('go'),status=document.getElementById('status');
go.onclick=()=>{const f=file.files[0];if(!f)return;go.disabled=true;
const data=new FormData();data.append('firmware',f);
const x=new XMLHttpRequest();x.open('POST','/update?size='+f.size);
x.upload.onprogress=e=>{if(e.lengthComputable)status.textContent='Загрузка: '+Math.round(e.loaded/e.total*100)+'%';};
x.onload=()=>{status.textContent=x.responseText;go.disabled=false;};
x.onerror=()=>{status.textContent='Связь потеряна. Проверьте питание и 5-минутное окно DPass.';go.disabled=false;};
x.send(data);};
</script></html>)HTML");
        });
        http->on("/update", HTTP_POST, [this,&radio]() {
            if (!authorize()) return;
            radio.touch();
            const bool ok = complete && error.isEmpty();
            http->sendHeader("Connection", "close");
            http->send(ok ? 200 : 400, "text/plain; charset=utf-8",
                       ok ? "Прошивка записана. Перезагрузка..." : "Ошибка: " + error);
            if (ok) { reboot = true; rebootAt = millis(); }
        }, [this]() { upload(); });
    }

    bool busy() const { return writing || reboot; }
    void tick() { if (reboot && uint32_t(millis() - rebootAt) >= 1000) ESP.restart(); }
    void stop() { if (writing) Update.abort(); writing = false; }

private:
    WebServer* http = nullptr;
    void (*detach)() = nullptr;
    uint32_t rebootAt = 0;
    size_t expected = 0, received = 0;
    bool writing = false, complete = false, reboot = false;
    String error;

    bool authorize() {
        if (!http->authenticate("admin", HubAP::password())) {
            http->requestAuthentication();
            return false;
        }
        return true;
    }

    void fail(const String& reason) {
        if (writing) Update.abort();
        writing = false;
        complete = false;
        error = reason;
    }

    void upload() {
        HTTPUpload& part = http->upload();
        // Check before every flash operation, not just at the end of the POST.
        if (!http->authenticate("admin", HubAP::password())) return;
        if (part.status == UPLOAD_FILE_START) {
            if (reboot) return;
            stop();
            error = "";
            complete = false;
            received = 0;
            const String size = http->arg("size");
            expected = 0;
            for (size_t i = 0; i < size.length(); ++i) {
                if (size[i] < '0' || size[i] > '9' || expected > 0x400000) {
                    fail("Invalid image size"); return;
                }
                expected = expected * 10 + size[i] - '0';
            }
            const esp_partition_t* slot = esp_ota_get_next_update_partition(nullptr);
            if (!slot || expected < sizeof(esp_image_header_t) || expected > slot->size) {
                fail("Image does not fit OTA slot"); return;
            }
            if (!part.filename.endsWith(".bin")) { fail("Select firmware.bin"); return; }
            // Delay Update.begin until the first chunk's image header is checked.
        } else if (part.status == UPLOAD_FILE_WRITE && error.isEmpty() && !reboot) {
            if (!received) {
                esp_image_header_t header = {};
                if (part.currentSize < sizeof(header)) { fail("Missing image header"); return; }
                memcpy(&header, part.buf, sizeof(header));
                if (header.magic != ESP_IMAGE_HEADER_MAGIC || header.chip_id != ESP_CHIP_ID_ESP32S3) {
                    fail("Not an ESP32-S3 application image"); return;
                }
                if (detach) detach();
                if (!Update.begin(expected, U_FLASH)) { fail(Update.errorString()); return; }
                writing = true;
            }
            if (!writing || received + part.currentSize > expected) { fail("Invalid image length"); return; }
            if (Update.write(part.buf, part.currentSize) != part.currentSize) { fail(Update.errorString()); return; }
            received += part.currentSize;
        } else if (part.status == UPLOAD_FILE_END && error.isEmpty() && !reboot) {
            if (!writing || received != expected) { fail("Incomplete image"); return; }
            if (!Update.end()) { fail(Update.errorString()); return; }
            writing = false;
            complete = true;
        } else if (part.status == UPLOAD_FILE_ABORTED) {
            fail("Upload aborted; old firmware retained");
        }
    }
};
