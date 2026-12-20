#pragma once

#include <cstdint>

namespace DPassBle {
constexpr char serviceUuid[] = "9ad17663-0a6e-3ba6-8e46-b0897e153840";
constexpr char name[] = "DPass-S3";
// Exactly 31 bytes: Flags (3), complete 128-bit UUID (18), full name (10).
// UUIDs in BLE advertising are little-endian. No TX power, appearance or
// connection-interval fields: automatic packing can truncate the name/UUID.
constexpr uint8_t advertisement[] = {
    2, 0x01, 0x06,
    17, 0x07, 0x40, 0x38, 0x15, 0x7e, 0x89, 0xb0, 0x46, 0x8e,
              0xa6, 0x3b, 0x6e, 0x0a, 0x63, 0x76, 0xd1, 0x9a,
    9, 0x09, 'D', 'P', 'a', 's', 's', '-', 'S', '3'
};
static_assert(sizeof(advertisement) == 31, "Legacy BLE advertising must fit 31 bytes");
}
