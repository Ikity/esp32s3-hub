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

// Run on the USB task. Re-enable the FIFO-empty interrupt only for a
// still-enabled transfer with bytes left to load. Do not rewind the buffer,
// flush an endpoint or spin waiting for the host.
uint32_t adapter_bulk_probe(uint8_t n) {
    if (!n || n >= DWC2_EP_MAX) return 0;
    dwc2_regs_t *usb = DWC2_REG(0);
    dwc2_epin_t *ep = &usb->epin[n];
    uint32_t ctl = ep->diepctl, remaining = ep->dieptsiz & DIEPTSIZ_XFRSIZ;
    uint32_t bit = 1u << n;
    bool masked = !(usb->diepempmsk & bit);
    if (masked && remaining && (ctl & DIEPCTL_EPENA) && !(ctl & DIEPCTL_STALL))
        usb->diepempmsk |= bit;
    return remaining | ((ctl & DIEPCTL_EPENA) ? 1u<<24 : 0) |
           ((ctl & DIEPCTL_NAKSTS) ? 1u<<25 : 0) | (masked ? 1u<<26 : 0);
}
