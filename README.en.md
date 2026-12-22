# ESP32S3 Hub

[Русский](README.md) · **English** · [Download 0.6.10 preview][release]

ESP32S3 Hub turns an ESP32-S3 board into a USB device for your computer. Use your Android phone as a keyboard and mouse, transfer files, mount a virtual USB drive, or connect your PC to the internet over Wi-Fi.

The board plugs into the computer over USB. Your phone controls it over Bluetooth and Wi-Fi. **One mode runs at a time.** Install the first firmware over USB, then switch modes from the app. The button names below match the Russian interface.

## Install from scratch

For a new or erased board, you need an ESP32-S3 with at least 4 MB of flash and native USB, a USB data cable, a computer, and a phone running Android 8 or later. If Hub already runs on the board, skip to [switching modes](#switch-modes-and-update).

### 1. Download two files

| Device | Download | Purpose |
|---|---|---|
| Computer | [ESP32S3-WiFi-FULL-0.6.10.bin][full] | Complete image including the bootloader and partition table |
| Phone | [ESP32S3-Hub-0.6.10.apk][apk] | Android app with all five firmware images |

**Flash `FULL` at `0x0` for the first installation.** The `-OTA.bin` files only update a working installation. Flashing `FULL` replaces the board settings, including the saved password.

### 2. Enter download mode

1. Connect the board to the computer. If it has two connectors, use **USB / OTG**, not **UART**. Hub needs the ESP32-S3's native USB connection.
2. Hold **BOOT**, press and release **RESET** (or **EN**), then release **BOOT**.
3. Find the port in **Device Manager → Ports (COM & LPT)** on Windows. On Linux, run `ls /dev/ttyACM* /dev/ttyUSB*`. Replace `COM5` or `/dev/ttyACM0` below with your port.

### 3. Flash the board

If you already use an ESP32 flashing tool, select **ESP32-S3**, add the **single** `FULL` file at **`0x0`**, and start writing. If prompted, use **DIO · 80 MHz · 4 MB**. No separate erase is required.

For a command-line installation, install [Python 3.10+](https://www.python.org/downloads/). Open a terminal **in the folder containing the downloaded `.bin`** and run the commands for your system.

**Windows · PowerShell**

```powershell
py -m pip install "esptool>=5,<6"
py -m esptool --chip esp32s3 --port COM5 write-flash 0x0 ESP32S3-WiFi-FULL-0.6.10.bin
```

**Linux**

```sh
python3 -m venv .venv
.venv/bin/python -m pip install 'esptool>=5,<6'
.venv/bin/python -m esptool --chip esp32s3 --port /dev/ttyACM0 write-flash 0x0 ESP32S3-WiFi-FULL-0.6.10.bin
```

Wait for `Hash of data verified`. Press **RESET** without holding BOOT. The board starts in **Wi-Fi** mode.

### 4. Connect your phone and verify the installation

1. Open the APK on your phone. If asked, allow installation from this source and install **ESP32S3 Hub**.
2. Enable Bluetooth and Wi-Fi. Open Hub and allow access to nearby devices. Older Android versions may require location access for Bluetooth scanning.
3. Tap **Видимая** (Visible). In Wi-Fi mode, the board's access point stays off after every reset until you enable it over Bluetooth.
4. In Android Wi-Fi settings, join **`esp32s3-Link`** with password **`12345687`**. Choose **Stay connected** if Android reports no internet access.
5. Open `http://192.168.4.1/update` on the phone. Sign in with `admin` and `12345687`. If the update page loads, the board is ready. You do not need to upload anything.

## Switch modes and update

1. Finish any file transfers. If a virtual drive is mounted, eject it on the computer and disconnect it in Hub.
2. Join the board's **current** network. For USB Ethernet, first tap **Сеть → Включить OTA** (Network → Enable OTA). Hub reuses an existing connection to the board.
3. Open **Настройки → Обновить прошивку (OTA)** (Settings → Update firmware), choose the **target** mode, and tap **Установить** (Install). Keep the board powered until it restarts.
4. Open the matching tab. If the new mode needs Wi-Fi, join its network from the table below.

Changing tabs does not flash firmware. Hub uses the images bundled in the installed APK. To update, install the new APK first, then select the same mode via OTA. For manual uploads at `/update`, use only a `-OTA.bin` file, never `FULL`.

## Using the five modes

| Task | Firmware | Default network | PC client |
|---|---|---|---|
| Transfer files over Wi-Fi | ESP32S3 Wi-Fi | `esp32s3-Link` | Required |
| Transfer files up to 16 MiB over Bluetooth | ESP32S3 BLE · USB63 | `esp32s3-Update` for OTA | Required |
| Use the phone as a keyboard and mouse | HID | `esp32s3-HID` | No |
| Mount phone files as a USB drive | USB Storage | `esp32s3-USB` | No |
| Connect the PC to the internet | USB Ethernet | `esp32s3-Net` for OTA | No |

### Wi-Fi and Bluetooth file transfers

1. Download the [Windows x64][win] or [Linux x64][linux] client. Run `esp32s3hub-client.exe` on Windows. On Linux, run `chmod +x esp32s3hub-client-linux-amd64`, then `./esp32s3hub-client-linux-amd64`.
2. In the browser panel, select the board's port and an incoming folder. To download files from the PC, specify a separate shared folder. Start the bridge and leave the client running.
3. **Wi-Fi:** set a PC access password in the client and enter it in the phone's **Wi-Fi** tab. This password is separate from the network password. Join `esp32s3-Link` to send files to the PC or download from the shared folder.
4. **BLE:** in the **BLE** tab, choose a file and tap **Отправить на ПК** (Send to PC). To download, enter a path relative to the shared folder. No Wi-Fi connection is needed for Bluetooth transfers.

### Keyboard and mouse

Install HID, join `esp32s3-HID`, and open **HID**. Test by opening a text editor on the PC and typing from your phone. Use the touchpad to move the pointer.

### Virtual USB drive

Join `esp32s3-USB`, open **USB**, and select files or **Диск с клиентами Windows и Linux** (Windows and Linux client drive). A USB drive appears on the PC, so you can copy the client without internet access. Keep Wi-Fi connected while mounted. Decline any prompt to format the drive.

### USB internet access

1. Install USB Ethernet and open **Сеть** (Network). Enter the name and password of your **2.4 GHz router or phone hotspot**, not `esp32s3-Net`.
2. Tap **Подключить напрямую** (Connect directly) and accept pairing with `DP-NET`. Leave IP and DNS on automatic on the PC. The operating system needs USB RNDIS support.
3. For an optional proxy, enable **Через SOCKS5** (Via SOCKS5) and enter its address and port. The proxy handles TCP and DNS, but not other UDP traffic or QUIC. Leave it off for direct internet access.

## Passwords and troubleshooting

- **Change the password.** Connect to the board, open **Настройки** (Settings), and enter the current password, new prefix, and new password. Tap **Записать на плату по Wi-Fi** (Write to board over Wi-Fi), wait for confirmation, then press RESET. All board networks and web OTA share one password. It survives resets and OTA updates.
- **No port.** Check the cable and connector, then repeat the BOOT sequence. Close the PC client and serial monitor if the port is busy. The port number may change after RESET.
- **Network not visible.** Tap **Видимая** near the board. The access point may turn off after inactivity. For USB Ethernet use **Сеть → Включить OTA**.
- **Wrong password or HTTP 401.** Use the password saved on the board if you changed the profile. Forget the old network on the phone and reconnect. When migrating from DPass 0.6.6 or earlier, select **Сейчас старая прошивка DPass** (Legacy DPass firmware) in the OTA dialog.

## Project

[Release and checksums][release] · [Release history](RELEASE_NOTES.md) · [Build and tests](BUILD.md)

Ikity defined the project and tested the hardware. The owner estimates that OpenAI ChatGPT implemented 95% of the project. This is the owner's estimate, not a GitHub statistic.

[release]: https://github.com/Ikity/esp32s3-hub/releases/tag/v0.6.10-preview
[full]: https://github.com/Ikity/esp32s3-hub/releases/download/v0.6.10-preview/ESP32S3-WiFi-FULL-0.6.10.bin
[apk]: https://github.com/Ikity/esp32s3-hub/releases/download/v0.6.10-preview/ESP32S3-Hub-0.6.10.apk
[win]: https://github.com/Ikity/esp32s3-hub/releases/download/v0.6.10-preview/esp32s3hub-client.exe
[linux]: https://github.com/Ikity/esp32s3-hub/releases/download/v0.6.10-preview/esp32s3hub-client-linux-amd64
