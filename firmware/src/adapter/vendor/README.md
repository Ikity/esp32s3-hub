# USB Ethernet dependencies

Only the `adapter` build uses these sources. The other four modes link the
Arduino framework's stock IP stack.

* `ip4.c.inc`, `ip4_napt.c.inc`, `icmp.c.inc`: Espressif esp-lwIP
  [a45be9e](https://github.com/espressif/esp-lwip/tree/a45be9e438f6cf9c54ec150581819c3b95d5af6b/src/core/ipv4),
  the submodule pinned by ESP-IDF v4.4.7. The wrappers enable IPv4 forwarding
  and NAPT after loading the stock `netif` definition. Instead of adding a byte
  to the structure used by prebuilt Wi-Fi drivers, the inside interface is
  identified by a pointer. NAPT is restricted to that USB link. The local
  changes also check packet boundaries and allocation failures.
* `ecm_rndis_device.c`: [TinyUSB 0.16.0 RNDIS device driver](https://github.com/hathach/tinyusb/tree/0.16.0/src/class/net).
  `rndis_reports.c`, `rndis_protocol.h`, `ndis.h` come from
  [the matching networking library](https://github.com/hathach/tinyusb/tree/0.16.0/lib/networking).
  The local driver uses the SDK headers, bounds incoming control/data
  lengths, and schedules the next queued Ethernet frame on TX completion.

License and copyright notices are retained in the individual source files.
Do not upgrade the Arduino/IDF or TinyUSB ABI without checking these wrappers.
