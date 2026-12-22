"""Verify the shipped APK, all five OTA images and the desktop clients.

Run after android/build.sh. With --zip, also assemble a checked release.
"""
import hashlib
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DIST = ROOT / "dist"
BUILD = ROOT / "firmware/.pio/build"
IMAGES = [
    ("adapter", "adapter", "Adapter"),
    ("storage", "storage", "Storage"),
    ("wifi", "esp32s3", "WiFi"),
    ("dpass", "ble", "USB63"),
    ("hid", "hid", "HID"),
]


def verify():
    # A successful link alone doesn't prove the SDK's legacy USB controller
    # was replaced. Check the objects providing the actual entry points.
    link_map = (BUILD / "adapter/firmware.map").read_text()
    assert "dcd_esp32sx.c.obj" not in link_map
    for symbol in ("dcd_init", "dcd_edpt_xfer", "dcd_int_handler"):
        assert re.search(r"\.text\." + symbol + r"\s+0x\w+\s+0x\w+\s+\S*adapter/dwc2\.c\.o", link_map), symbol
    files = {name: DIST / name for name in ("ESP32S3-Hub.apk", "esp32s3hub-client.exe", "esp32s3hub-client-linux-amd64")}
    files["README.md"] = ROOT / "README.md"
    files["adapter-notices.txt"] = ROOT / "android/assets/adapter-notices.txt"
    partitions = (BUILD / "esp32s3/partitions.bin").read_bytes()
    with zipfile.ZipFile(files["ESP32S3-Hub.apk"]) as apk:
        for mode, env, label in IMAGES:
            src = "assets/firmware/" + mode
            name = "DPass-" + label + "-OTA.bin"
            files[name] = DIST / name
            data = apk.read(src + ".bin")
            assert (BUILD / env / "partitions.bin").read_bytes() == partitions, env
            assert data == (BUILD / env / "firmware.bin").read_bytes() == files[name].read_bytes(), env
            assert 24 < len(data) <= 0x140000 and data[0] == 233 and data[12:14] == b"\x09\x00", env
            assert data[23] == 1 and hashlib.sha256(data[:-32]).digest() == data[-32:], env
            assert hashlib.sha256(data).hexdigest() == apk.read(src + ".sha256").decode().strip(), env
            assert b"9ad17663-0a6e-3ba6-8e46-b0897e153851" in data, env
            assert b"<title>ESP32-S3 OTA</title>" in data, env
            for marker in (b"/ap-profile", b"esp32s3Hub-32", b"hub-ap"):
                assert marker in data, (env, marker)
            print(f"{mode}: {len(data)} bytes OK")
        for name in ("esp32s3hub-client.exe", "esp32s3hub-client-linux-amd64"):
            assert files[name].read_bytes() == apk.read("assets/clients/" + name)
            assert files[name].stat().st_size == int(apk.read("assets/clients/" + name + ".size"))
    return files


def pack(files):
    manifest = (ROOT / "android/AndroidManifest.xml").read_text()
    version = re.search(r'android:versionName="([\d.]+)"', manifest)[1]
    archive = DIST / f"ESP32S3-Hub-{version}.zip"
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as out:
        for name, file in files.items():
            out.write(file, name)
        out.writestr("SHA256SUMS", "".join(
            hashlib.sha256(file.read_bytes()).hexdigest() + "  " + name + "\n"
            for name, file in files.items()))
    with zipfile.ZipFile(archive) as check:
        assert check.testzip() is None
    print(archive)


if __name__ == "__main__":
    verified = verify()
    if "--zip" in sys.argv:
        pack(verified)
