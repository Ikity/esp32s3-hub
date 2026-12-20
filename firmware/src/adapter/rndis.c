#include "vendor/ecm_rndis_device.c"
#include "device/usbd_pvt.h"

// The Arduino core's prebuilt TinyUSB accepts additional device drivers.
usbd_class_driver_t const *usbd_app_driver_get_cb(uint8_t *count) {
    static const usbd_class_driver_t driver = {
        .init=netd_init,.reset=netd_reset,.open=netd_open,
        .control_xfer_cb=netd_control_xfer_cb,.xfer_cb=netd_xfer_cb
    };
    *count=1;
    return &driver;
}
