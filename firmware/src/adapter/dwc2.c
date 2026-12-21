// TinyUSB 0.17.0 DWC2 device controller for ESP32-S3 (MIT).
// https://github.com/hathach/tinyusb/tree/0.17.0/src/portable/synopsys/dwc2
// Select it only for the adapter, instead of Arduino's legacy dcd_esp32sx.
#include "tusb_option.h"
#ifndef TUP_USBIP_DWC2
#define TUP_USBIP_DWC2
#endif
#ifndef TUP_USBIP_DWC2_ESP32
#define TUP_USBIP_DWC2_ESP32
#endif
#include "vendor/dwc2/dcd_dwc2.c"
