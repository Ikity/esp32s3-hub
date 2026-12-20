#!/usr/bin/env bash
# Offline APK build with the Termux Kotlin compiler and Android SDK tools.
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd)"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME}}"
platform="$sdk/platforms/android-36/android.jar"
stdlib="${PREFIX:-/data/data/com.termux/files/usr}/opt/kotlin/lib"
out="$root/build-termux"
mkdir -p "$out/dex"
mkdir -p "$out/res"
mkdir -p "$out/java"
mkdir -p "$root/../dist"
mkdir -p "$root/assets/clients"
for client in DPass.exe dpass-linux-amd64; do
  cp "$root/../dist/$client" "$root/assets/clients/$client"
  wc -c < "$root/assets/clients/$client" > "$root/assets/clients/$client.size"
done
cmp "$root/../firmware/.pio/build/esp32s3/partitions.bin" "$root/../firmware/.pio/build/storage/partitions.bin"
cp "$root/../firmware/.pio/build/esp32s3/firmware.bin" "$root/assets/firmware/wifi.bin"
cp "$root/../firmware/.pio/build/storage/firmware.bin" "$root/assets/firmware/storage.bin"
cp "$root/assets/firmware/wifi.bin" "$root/../dist/DPass-WiFi-OTA.bin"
cp "$root/assets/firmware/storage.bin" "$root/../dist/DPass-Storage-OTA.bin"
cd "$root/assets/firmware"
sha256sum wifi.bin | cut -d' ' -f1 > wifi.sha256
sha256sum storage.bin | cut -d' ' -f1 > storage.sha256
for target in wifi hid dpass storage; do
  test "$(wc -c < "$target.bin")" -ge 24
  test "$(wc -c < "$target.bin")" -le 1310720
  test "$(sha256sum "$target.bin" | cut -d' ' -f1)" = "$(cat "$target.sha256")"
done
cd "$root"
javac -source 8 -target 8 -classpath "$platform" -d "$out/java" \
  java/com/elysium/keyboardcontroller/MainActivity.java \
  java/dev/dpass/DPassDiscovery.java java/dev/dpass/ota/FirmwareSwitcher.java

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
  --out ../dist/DPass-Hub.apk "$out/aligned.apk"
apksigner verify --verbose ../dist/DPass-Hub.apk
