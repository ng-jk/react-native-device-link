// Registers the sketch's UVC class driver with TinyUSB. See the UVC section of esp32-testdevice.ino.
#include "tusb.h"
#include "device/usbd_pvt.h"

const void *uvcDriverHandle();

extern "C" usbd_class_driver_t const *usbd_app_driver_get_cb(uint8_t *count) {
  *count = 1;
  return static_cast<usbd_class_driver_t const *>(uvcDriverHandle());
}
