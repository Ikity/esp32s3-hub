#!/usr/bin/env bash
# Offline APK build with the Termux Kotlin compiler and Android SDK tools.
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd)"
vendor="$root/../firmware/src/adapter/vendor"
mkdir -p "$root/assets"
{
  head -n 40 "$vendor/ip4.c.inc"
  head -n 27 "$vendor/ecm_rndis_device.c"
  head -n 29 "$vendor/rndis_reports.c"
  head -n 38 "$vendor/rndis_protocol.h"
  head -n 37 "$vendor/ndis.h"
  echo 'TinyUSB 0.17.0 — https://github.com/hathach/tinyusb/tree/0.17.0/src/portable/synopsys/dwc2'
  head -n 29 "$vendor/dwc2/dcd_dwc2.c"
  head -n 26 "$vendor/dwc2/dwc2_esp32.h"
  head -n 32 "$vendor/dwc2/dwc2_type.h"
  cat "$vendor/dwc2/ST-LICENSE.txt"
} > "$root/assets/adapter-notices.txt"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME}}"
platform="$sdk/platforms/android-36/android.jar"
stdlib="${PREFIX:-/data/data/com.termux/files/usr}/opt/kotlin/lib"
out="$root/build-termux"
mkdir -p "$out/dex"
mkdir -p "$out/res"
mkdir -p "$out/java"
mkdir -p "$root/../dist"
mkdir -p "$root/assets/clients"
rm -f "$root/assets/clients/DPass.exe" "$root/assets/clients/DPass.exe.size" \
  "$root/assets/clients/dpass-linux-amd64" "$root/assets/clients/dpass-linux-amd64.size"
for client in esp32s3hub-client.exe esp32s3hub-client-linux-amd64; do
  cp "$root/../dist/$client" "$root/assets/clients/$client"
  wc -c < "$root/assets/clients/$client" > "$root/assets/clients/$client.size"
done
build="$root/../firmware/.pio/build"
mkdir -p "$root/assets/firmware"
cd "$root/assets/firmware"
for legacy in dpass hid wifi storage adapter; do
  rm -f "$legacy.bin" "$legacy.sha256"
done
image(){
  local env="$1" target="$2" name="$3" bin="$build/$1/firmware.bin"
  cmp "$build/esp32s3/partitions.bin" "$build/$env/partitions.bin"
  test "$(wc -c < "$bin")" -ge 24
  test "$(wc -c < "$bin")" -le 1310720
  cp "$bin" "$target.bin"
  sha256sum "$target.bin" | cut -d' ' -f1 > "$target.sha256"
  cp "$bin" "$root/../dist/ESP32S3-$name-OTA.bin"
}
image esp32s3 ESP32S3-WiFi-OTA WiFi
image storage ESP32S3-Storage-OTA Storage
image ble ESP32S3-USB63-OTA USB63
image hid ESP32S3-HID-OTA HID
image adapter ESP32S3-Adapter-OTA Adapter
cd "$root"
javac -source 8 -target 8 -classpath "$platform" -d "$out/java" \
  java/com/elysium/keyboardcontroller/MainActivity.java \
  java/dev/dpass/DPassDiscovery.java java/dev/dpass/PasswordToggle.java java/dev/dpass/ota/FirmwareSwitcher.java

kotlinc java/dev/dpass/*.kt \
  -classpath "$platform:$out/java" -d "$out/app.jar"
jar uf "$out/app.jar" -C "$out/java" .
d8 --min-api 26 --lib "$platform" --output "$out/dex" \
  "$out/app.jar" "$stdlib/kotlin-stdlib.jar" \
  "$stdlib/kotlin-stdlib-jdk7.jar" "$stdlib/kotlin-stdlib-jdk8.jar"
aapt2 compile --dir res -o "$out/res"
aapt2 link -o "$out/base.apk" "$out"/res/*.flat \
  -A assets \
  --manifest AndroidManifest.xml -I "$platform" \
  --min-sdk-version 26 --target-sdk-version 32
jar uf "$out/base.apk" -C "$out/dex" classes.dex
zipalign -f 4 "$out/base.apk" "$out/aligned.apk"

key="$out/debug.keystore"
if [ ! -f "$key" ]; then
  keytool -genkeypair -keystore "$key" -storepass android -keypass android \
    -alias androiddebugkey -dname "CN=DPass debug" -keyalg RSA -validity 3650
fi
apksigner sign --ks "$key" --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android \
  --out ../dist/ESP32S3-Hub.apk "$out/aligned.apk"
apksigner verify --verbose ../dist/ESP32S3-Hub.apk
