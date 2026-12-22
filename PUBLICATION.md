# ESP32S3 Hub

ESP32S3 Hub is the new display name of DPass Hub. Android package identity
and USB/BLE protocol identifiers remain unchanged for compatibility.
Desktop clients are named `esp32s3hub-client.exe` and
`esp32s3hub-client-linux-amd64`.

## Contributors / implementation credit

* **OpenAI ChatGPT (AI assistant): 95%** of implementation work, as estimated
  and requested by the project owner. This is not a measured statistic or
  GitHub's automatic commit-based contribution percentage.
* **Ikity:** project direction, requirements and hardware testing.

## Shared AP profile

Version 0.6.7 introduces default AP prefix `esp32s3` and common AP/OTA password
`esp32s3Hub-32`. Settings can write a custom prefix and password to shared NVS
on the ESP32-S3. Changes take effect after RESET and survive switching among
all five updated firmware modes. RESET does not erase the profile.
Keep a record of the password. NVS is not encrypted by this firmware.

For the first upgrade from older firmware, select the legacy DPass option
in the OTA confirmation dialog. Existing firmware still uses its old network
and OTA credentials until it is updated.

## Current limitation

The English/Russian interface selection and a complete translation of all
forms and messages are not yet implemented. The current build is a preview,
not the requested completed bilingual release.
