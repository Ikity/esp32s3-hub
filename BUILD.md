## Сборка

* `bash desktop/build.sh` — Go 1.25+, проверка и кросс-компиляция без CGO.
  Для других архитектур замените `GOARCH`. Используется `go.bug.st/serial`.
* `pio run -d firmware` — пять сред `esp32s3`, `storage`, `ble`, `hid`, `adapter`,
  PlatformIO, Arduino ESP32. Для `storage`, `hid`, `esp32s3` и `adapter` загружается NimBLE-Arduino 2.3.6.
  Проверено с платформой espressif32 7.1.3. В текущем Termux с glibc toolchain:
  `env -u LD_PRELOAD PLATFORMIO_SYSTEM_TYPE=linux_aarch64 python -m platformio run -d firmware -j 5`.
* `bash android/build.sh` — после сборки клиентов ПК и пяти прошивок. Termux, JDK, Kotlin,
  SDK 36 (`ANDROID_HOME`), aapt2, d8, zipalign, apksigner. Сохраните
  `android/build-termux/debug.keystore` для последующих обновлений APK.
  Все пять app-образов и их SHA-256 упаковываются из PlatformIO.
  Соседние проекты для сборки не нужны.
* `python3 tests/check_bundle.py --zip` — проверка образов внутри APK,
  совпадения разметки и клиентов, создание архива в `dist/`.
* `c++ -std=c++11 tests/ap_timer.cpp -o /tmp/ap_timer && /tmp/ap_timer` —
  проверка границы 5 минут, длительной активности и переполнения `millis()`.
* `c++ -std=c++11 tests/adapter.cpp -o /tmp/adapter_test && /tmp/adapter_test` —
  проверка DHCP Discover/Request, DNS/шлюза, отклонения неверного адреса
  и сборки частей BLE-запроса при минимальном MTU.
* `tests/socks.cpp` (C++11) — сборка расширенных настроек и разбор SOCKS5.
  `python tests/proxy/run.py /путь/к/lwip` с исходниками lwIP
  `STABLE-2_1_3_RELEASE` проверяет IPv4/TCP, обратную подмену адресов,
  DNS, оба варианта входа и отказ прокси с разрешённым и запрещённым
  прямым подключением. Стенд не обращается к внешним серверам.
* `tests/adapter_health.cpp` — проверка таймера диагностики USB.
  Для симуляции отказов на настоящем коде RNDIS нужны заголовки TinyUSB
  из установленного фреймворка Arduino:

```sh
sdk=$HOME/.platformio/packages/framework-arduinoespressif32/tools/sdk/esp32s3/include/arduino_tinyusb/tinyusb/src
cc -std=gnu11 -ffunction-sections -Wl,--gc-sections -Itests/usb -I"$sdk" \
  tests/usb/rndis_recovery.c -o "${TMPDIR:-/tmp}/rndis-recovery"
"${TMPDIR:-/tmp}/rndis-recovery"
```

Проверка образа с помощью Kotlin, dosfstools и mtools:

```sh
tmp=$(mktemp -d)
kotlinc android/java/dev/dpass/PhoneDisk.kt tests/DiskTest.kt -d "$tmp/test.jar"
kotlin -classpath "$tmp/test.jar" dev.dpass.DiskTestKt "$tmp/disk.img" "$tmp/reference"
fsck.fat -vn "$tmp/disk.img"
mcopy -i "$tmp/disk.img" '::/Test folder/nested/DPass.exe' "$tmp/copy"
cmp "$tmp/reference" "$tmp/copy"
```

`go test` в `desktop` проверяет через виртуальный порт ошибку CRC,
дублирование запросов, приём LocalSend и скачивание 512 КиБ с побайтным
сравнением, запрет выхода из общей папки, пустой файл и старый BLE-протокол.
На железе повторите серию 64 КиБ → 512 КиБ → 1 КиБ → 2 МиБ, затем файл
более 16 МиБ по Wi-Fi и сверяйте SHA-256 с обеих сторон.
