// react-native-device-link test device for an ESP32-S3.
//
// One board stands in for three kinds of hardware at once:
//   Wi-Fi  Own access point "DeviceLink-Cam" / "devicelink" at 192.168.4.1, like a camera hotspot.
//          HTTP MJPEG on 8196 (transport "mjpeg-http"), raw printer on 9100,
//          TCP echo on 7000, UDP echo on 7001, mDNS "devicelink-cam.local".
//   BLE    Printer "DeviceLink-Printer": service 18F0, write 2AF1, notify 2AF0.
//          After a write burst it notifies "printed <n> bytes".
//   USB    Composite device on the native USB port:
//          - Vendor-class printer (bulk IN/OUT). Whatever is written is answered
//            with "printed <n> bytes".
//          - UVC camera "DeviceLink Test Camera" (isochronous): MJPEG and YUY2 160x120
//            (colour bars) at 10 fps, for transport F (UsbCamera).
//   Camera On ESP32-S3 camera boards (ESP32-S3-EYE / Freenove wiring and a few others,
//          tried in turn; needs PSRAM=opi) the MJPEG streams on USB and Wi-Fi are the
//          sensor's live 640x480 picture. Without a sensor they send the stored frames
//          from frames.h at 640x360.
// Logs go to UART0 (the "COM"/UART USB port if the board has one).
//
// Build (from the repo root). min_spiffs gives two app slots, for Wi-Fi updates:
//   arduino-cli compile -b esp32:esp32:esp32s3:USBMode=default,CDCOnBoot=default,PartitionScheme=min_spiffs,PSRAM=opi tools/esp32-testdevice
// First flash: hold BOOT, tap RESET, release BOOT, then
//   arduino-cli upload  -b esp32:esp32:esp32s3:USBMode=default,CDCOnBoot=default,PartitionScheme=min_spiffs,PSRAM=opi -p <port> tools/esp32-testdevice
// Later updates without buttons:
//   - Wi-Fi: join the board's network, send "<size of the .bin>\n" and then the .bin to TCP 7002.
//   - Or send "!bootloader\n" to TCP 7000 or over USB and flash over USB.
// Debugging: a crash or hang restarts the board into safe mode (Wi-Fi "DeviceLink-Safe",
// console on TCP 7000 with the crash trail). In normal mode "!crumbs" on TCP 7000 prints
// the trail and the USB state, and "!reset" restarts the whole chip.

#include <Arduino.h>
#include <BLE.h>
#include <ESPmDNS.h>
#include <USB.h>
#include <USBVendor.h>
#include <WiFi.h>
#include <esp32-hal-tinyusb.h>
#include <HWCDC.h>
#include <esp_system.h>
#include <esp_task_wdt.h>
#include <stdarg.h>
#include <Update.h>
#include "hal/wdt_hal.h"
#include "soc/rtc_cntl_reg.h"
#include "soc/system_reg.h"
#include "soc/usb_serial_jtag_reg.h"

#include "esp_camera.h"
#include "frames.h"

static const char *AP_SSID = "DeviceLink-Cam";
static const char *AP_PASS = "devicelink";

// ------------------------------------------------------------------ helpers
// Crash trail and safe mode. The board's only USB port is taken over by TinyUSB, so a
// firmware that crashes during USB setup would be unreachable. Short notes ("crumbs")
// go to RTC memory, which survives a crash reset. After a panic or watchdog reset the
// board boots into safe mode instead (no BLE or TinyUSB); see safeMode() for how to
// reach it and read the crumbs.
RTC_NOINIT_ATTR static uint32_t crumbMagic;
RTC_NOINIT_ATTR static uint32_t crumbLen;
RTC_NOINIT_ATTR static char crumbs[1024];

static void crumb(const char *fmt, ...) {
  char line[64];
  va_list args;
  va_start(args, fmt);
  int n = vsnprintf(line, sizeof(line) - 1, fmt, args);
  va_end(args);
  if (n <= 0) return;
  n = min(n, (int)sizeof(line) - 2);
  line[n++] = '\n';
  if (crumbLen > sizeof(crumbs) || crumbLen + n > sizeof(crumbs)) {
    // Keep the newest half.
    uint32_t keep = min(crumbLen, (uint32_t)sizeof(crumbs)) / 2;
    memmove(crumbs, crumbs + sizeof(crumbs) / 2, keep);
    crumbLen = keep;
  }
  memcpy(crumbs + crumbLen, line, n);
  crumbLen += n;
}

// Restarts the whole chip, RTC domain included, like the reset button. esp_restart()
// keeps the RTC registers, and with them the USB pin routing that safe mode changes,
// so after it the host may never see the board again until it is unplugged.
static void fullReset() {
  wdt_hal_context_t rtc = RWDT_HAL_CONTEXT_DEFAULT();
  wdt_hal_write_protect_disable(&rtc);
  wdt_hal_config_stage(&rtc, WDT_STAGE0, 20000, WDT_STAGE_ACTION_RESET_RTC);
  wdt_hal_enable(&rtc);
  wdt_hal_write_protect_enable(&rtc);
  for (;;) delay(10);
}

// Records the panic location in the crumbs; the safe-mode console prints it after the reset.
static void onPanic(arduino_panic_info_t *info, void *) {
  crumb("PANIC core%d %s pc=%p", info->core, info->reason ? info->reason : "?", info->pc);
  char line[64];
  int n = 0;
  for (unsigned i = 0; i < info->backtrace_len && i < 24; i++) {
    n += snprintf(line + n, sizeof(line) - n, "%08x ", info->backtrace[i]);
    if (n > 44 || i + 1 == info->backtrace_len || i == 23) { crumb("bt %s", line); n = 0; }
  }
}

// Over-the-air update on TCP 7002, in normal and safe mode: send the decimal size of
// the .bin, a newline, then the image. The board replies OK or an error and restarts.
WiFiServer otaServer(7002);

static void receiveOta(WiFiClient &client) {
  client.setTimeout(10);
  String header = client.readStringUntil('\n');
  size_t size = header.toInt();
  if (size == 0 || !Update.begin(size)) { client.printf("ERR begin %s\n", Update.errorString()); client.stop(); return; }
  uint8_t buffer[1024];
  size_t done = 0;
  uint32_t last = millis();
  while (done < size && millis() - last < 10000) {
    esp_task_wdt_reset();
    int n = client.read(buffer, min(sizeof(buffer), size - done));
    if (n > 0) { Update.write(buffer, n); done += n; last = millis(); } else delay(2);
  }
  if (done != size || !Update.end(true)) {
    client.printf("ERR %u/%u %s\n", (unsigned)done, (unsigned)size, Update.errorString());
    Update.abort();
    client.stop();
    return;
  }
  client.println("OK, restarting");
  client.flush();
  delay(200);
  client.stop();
  crumbLen = 0;
  fullReset();
}

static void serviceOta() {
  WiFiClient client = otaServer.accept();
  if (client) receiveOta(client);
}

// After TinyUSB has run, the USB pins stay routed to the OTG controller even across a
// crash reset. Hand them back to the serial/JTAG unit (as the core does before its
// USB bootloader restart) and pull the lines low so the host enumerates again.
static void routeUsbToSerialJtag() {
  REG_CLR_BIT(SYSTEM_PERIP_CLK_EN0_REG, SYSTEM_USB_CLK_EN);
  REG_SET_BIT(SYSTEM_PERIP_RST_EN0_REG, SYSTEM_USB_RST);
  CLEAR_PERI_REG_MASK(RTC_CNTL_USB_CONF_REG, RTC_CNTL_SW_HW_USB_PHY_SEL | RTC_CNTL_SW_USB_PHY_SEL | RTC_CNTL_USB_PAD_ENABLE);
  CLEAR_PERI_REG_MASK(USB_SERIAL_JTAG_CONF0_REG, USB_SERIAL_JTAG_PHY_SEL);
  CLEAR_PERI_REG_MASK(USB_SERIAL_JTAG_CONF0_REG, USB_SERIAL_JTAG_USB_PAD_ENABLE);
  pinMode(19, OUTPUT_OPEN_DRAIN);
  pinMode(20, OUTPUT_OPEN_DRAIN);
  digitalWrite(19, LOW);
  digitalWrite(20, LOW);
  delay(100);
  SET_PERI_REG_MASK(USB_SERIAL_JTAG_CONF0_REG, USB_SERIAL_JTAG_USB_PAD_ENABLE);
}

static void forceDownloadBoot() {
  REG_WRITE(RTC_CNTL_OPTION1_REG, RTC_CNTL_FORCE_DOWNLOAD_BOOT);
  esp_restart();
}

// Safe mode is reachable two ways: the USB serial/JTAG port, and a Wi-Fi network
// "DeviceLink-Safe" (password "devicelink") with a TCP console at 192.168.4.1:7000.
// Commands on either: !normal (boot normally), !bootloader (USB download mode).
// New firmware can be sent to TCP 7002 (see receiveOta).
static void safeMode(esp_reset_reason_t reason) {
  routeUsbToSerialJtag();
  HWCDC jtag;
  jtag.begin(115200);
  WiFi.mode(WIFI_AP);
  WiFi.softAP("DeviceLink-Safe", AP_PASS);
  WiFiServer console(7000);
  console.begin();
  otaServer.begin();
  WiFiClient client;
  String jtagInput, tcpInput;
  auto handle = [](String &line) {
    if (line.startsWith("!normal")) { crumbLen = 0; delay(50); fullReset(); }
    if (line.startsWith("!bootloader")) { delay(50); forceDownloadBoot(); }
    line = "";
  };
  for (;;) {
    String banner = String("\n=== SAFE MODE: reset reason ") + (int)reason + ". Crumbs before the crash: ===\n";
    jtag.print(banner);
    jtag.write((const uint8_t *)crumbs, min(crumbLen, (uint32_t)sizeof(crumbs)));
    jtag.println("=== send !normal or !bootloader ===");
    if (!client || !client.connected()) client = console.accept();
    if (client && client.connected()) {
      client.print(banner);
      client.write((const uint8_t *)crumbs, min(crumbLen, (uint32_t)sizeof(crumbs)));
      client.println("=== send !normal or !bootloader ===");
    }
    for (uint32_t until = millis() + 3000; millis() < until; delay(10)) {
      serviceOta();
      while (jtag.available()) {
        char c = jtag.read();
        if (c == '\n') handle(jtagInput); else jtagInput += c;
      }
      while (client && client.available()) {
        char c = client.read();
        if (c == '\n') handle(tcpInput); else tcpInput += c;
      }
    }
  }
}

static void enterBootloader() {
  Serial0.println("rebooting into the USB bootloader");
  delay(100);
  usb_persist_restart(RESTART_BOOTLOADER);
}

// ------------------------------------------------------------------ real camera
// ESP32-S3 camera boards wire the sensor (OV2640, OV3660, ...) to different pins, so the
// known layouts are tried in turn. When one works, the USB and Wi-Fi cameras send its
// JPEG frames; otherwise they fall back to the stored frames in frames.h.
struct CameraLayout {
  const char *name;
  int xclk, sda, scl, d7, d6, d5, d4, d3, d2, d1, d0, vsync, href, pclk;
};
static const CameraLayout CAMERA_LAYOUTS[] = {
  {"ESP32-S3-EYE / Freenove", 15, 4, 5, 16, 17, 18, 12, 10, 8, 9, 11, 6, 7, 13},
  {"ESP32-S3-CAM-LCD", 40, 17, 18, 39, 41, 42, 12, 3, 14, 47, 13, 21, 38, 11},
  {"XIAO ESP32S3 Sense", 10, 40, 39, 48, 11, 12, 14, 16, 18, 17, 15, 38, 47, 13},
  {"DFRobot FireBeetle 2", 45, 1, 2, 48, 46, 8, 7, 4, 41, 40, 39, 6, 42, 5},
};

// The capture task copies each frame into one of these PSRAM buffers. Readers (USB and
// Wi-Fi) take the latest one with frameAcquire() and give it back with frameRelease();
// the task only ever writes a buffer that is neither the latest nor in use.
#define CAM_BUFS 4
#define CAM_BUF_SIZE (160 * 1024)
#define CAM_WIDTH 640
#define CAM_HEIGHT 480
static uint8_t *camBuf[CAM_BUFS];
static size_t camLen[CAM_BUFS];
static uint8_t camRef[CAM_BUFS];
static int camLatest = -1;
static portMUX_TYPE camMux = portMUX_INITIALIZER_UNLOCKED;
static bool cameraOn = false;
static const char *cameraName = nullptr;
static uint16_t cameraPid = 0;
static volatile uint32_t camFrames = 0, camTooBig = 0;

static int frameAcquire() {
  portENTER_CRITICAL(&camMux);
  int i = camLatest;
  if (i >= 0) camRef[i]++;
  portEXIT_CRITICAL(&camMux);
  return i;
}

static void frameRelease(int i) {
  if (i < 0) return;
  portENTER_CRITICAL(&camMux);
  if (camRef[i] > 0) camRef[i]--;
  portEXIT_CRITICAL(&camMux);
}

static void cameraTask(void *) {
  for (;;) {
    camera_fb_t *fb = esp_camera_fb_get();
    if (fb == nullptr) { delay(20); continue; }
    if (fb->len > CAM_BUF_SIZE) {
      camTooBig++;
    } else {
      int w = -1;
      portENTER_CRITICAL(&camMux);
      for (int k = 0; k < CAM_BUFS; k++) if (k != camLatest && camRef[k] == 0) { w = k; break; }
      portEXIT_CRITICAL(&camMux);
      if (w >= 0) {
        memcpy(camBuf[w], fb->buf, fb->len);
        camLen[w] = fb->len;
        portENTER_CRITICAL(&camMux);
        camLatest = w;
        portEXIT_CRITICAL(&camMux);
        camFrames++;
      }
    }
    esp_camera_fb_return(fb);
    delay(1);
  }
}

static void setupCamera() {
  if (!psramFound()) { crumb("camera: no PSRAM"); return; }
  for (const CameraLayout &l : CAMERA_LAYOUTS) {
    camera_config_t c = {};
    c.pin_pwdn = -1; c.pin_reset = -1; c.pin_xclk = l.xclk;
    c.pin_sccb_sda = l.sda; c.pin_sccb_scl = l.scl;
    c.pin_d7 = l.d7; c.pin_d6 = l.d6; c.pin_d5 = l.d5; c.pin_d4 = l.d4;
    c.pin_d3 = l.d3; c.pin_d2 = l.d2; c.pin_d1 = l.d1; c.pin_d0 = l.d0;
    c.pin_vsync = l.vsync; c.pin_href = l.href; c.pin_pclk = l.pclk;
    c.xclk_freq_hz = 20000000;
    c.ledc_timer = LEDC_TIMER_0; c.ledc_channel = LEDC_CHANNEL_0;
    c.pixel_format = PIXFORMAT_JPEG;
    c.frame_size = FRAMESIZE_VGA;
    c.jpeg_quality = 14;
    c.fb_count = 2;
    c.fb_location = CAMERA_FB_IN_PSRAM;
    c.grab_mode = CAMERA_GRAB_LATEST;
    esp_err_t err = esp_camera_init(&c);
    if (err != ESP_OK) { crumb("camera: %s no (%d)", l.name, err); esp_camera_deinit(); continue; }
    sensor_t *sensor = esp_camera_sensor_get();
    cameraPid = sensor ? sensor->id.PID : 0;
    cameraName = l.name;
    crumb("camera: %s, sensor %04x", l.name, cameraPid);
    break;
  }
  if (cameraName == nullptr) return;
  for (int k = 0; k < CAM_BUFS; k++) {
    camBuf[k] = (uint8_t *)ps_malloc(CAM_BUF_SIZE);
    if (camBuf[k] == nullptr) { crumb("camera: no buffer memory"); return; }
  }
  cameraOn = true;
  xTaskCreatePinnedToCore(cameraTask, "camera", 4096, nullptr, 2, nullptr, 0);
}

// ------------------------------------------------------------------ Wi-Fi services
WiFiServer mjpegServer(8196);
WiFiServer printerServer(9100);
WiFiServer echoServer(7000);
WiFiUDP udpEcho;

struct MjpegClient {
  WiFiClient client;
  uint32_t nextFrameAt = 0;
  size_t frame = 0;
};
static MjpegClient mjpegClients[3];

static void serviceMjpeg() {
  WiFiClient incoming = mjpegServer.accept();
  if (incoming) {
    // Read and discard the request headers.
    uint32_t until = millis() + 500;
    while (incoming.connected() && millis() < until) {
      String line = incoming.readStringUntil('\n');
      if (line.length() <= 1) break;
    }
    incoming.print("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\nCache-Control: no-cache\r\n\r\n");
    for (auto &slot : mjpegClients) {
      if (!slot.client.connected()) {
        slot.client = incoming;
        slot.nextFrameAt = millis();
        Serial0.printf("MJPEG client %s\n", incoming.remoteIP().toString().c_str());
        break;
      }
    }
  }
  for (auto &slot : mjpegClients) {
    if (!slot.client.connected() || millis() < slot.nextFrameAt) continue;
    if (cameraOn) {
      int i = frameAcquire();
      if (i < 0) continue;
      slot.client.printf("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %u\r\n\r\n", (unsigned)camLen[i]);
      slot.client.write(camBuf[i], camLen[i]);
      slot.client.print("\r\n");
      frameRelease(i);
      slot.nextFrameAt = millis() + 100;  // up to 10 fps
      continue;
    }
    const size_t i = slot.frame++ % FRAME_COUNT;
    slot.client.printf("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %u\r\n\r\n", (unsigned)FRAME_SIZES[i]);
    slot.client.write(FRAMES[i], FRAME_SIZES[i]);
    slot.client.print("\r\n");
    slot.nextFrameAt = millis() + 200;  // 5 fps
  }
}

static void servicePrinter() {
  WiFiClient c = printerServer.accept();
  if (!c) return;
  size_t total = 0;
  uint32_t idleUntil = millis() + 2000;
  while (c.connected() || c.available()) {
    int n = c.available();
    if (n > 0) {
      uint8_t buf[256];
      total += c.read(buf, min(n, (int)sizeof(buf)));
      idleUntil = millis() + 2000;
    } else if (millis() > idleUntil) {
      break;
    } else {
      delay(2);
    }
  }
  c.stop();
  Serial0.printf("Wi-Fi printer received %u bytes\n", (unsigned)total);
}

static void serviceEcho() {
  WiFiClient c = echoServer.accept();
  if (c) {
    uint32_t until = millis() + 3000;
    String line;
    while (c.connected() && millis() < until) {
      while (c.available()) {
        char ch = c.read();
        line += ch;
        c.write(ch);
      }
      if (line.endsWith("\n")) break;
      delay(2);
    }
    if (line.startsWith("!crumbs")) {
      // Debug trail (see crumb()) and USB state, for when the USB port is not reachable.
      c.printf("\nmounted=%d suspended=%d heap=%u\n", tud_mounted(), tud_suspended(), (unsigned)ESP.getFreeHeap());
      c.print(cameraStatus());
      c.write((const uint8_t *)crumbs, min(crumbLen, (uint32_t)sizeof(crumbs)));
      c.flush();
    }
    c.stop();
    if (line.startsWith("!bootloader")) enterBootloader();
    if (line.startsWith("!reset")) fullReset();
  }
  int size = udpEcho.parsePacket();
  if (size > 0) {
    uint8_t buf[512];
    int n = udpEcho.read(buf, sizeof(buf));
    udpEcho.beginPacket(udpEcho.remoteIP(), udpEcho.remotePort());
    udpEcho.print("echo:");
    udpEcho.write(buf, n);
    udpEcho.endPacket();
  }
}

// ------------------------------------------------------------------ BLE printer
BLECharacteristic bleStatus;
static volatile size_t bleReceived = 0;
static volatile uint32_t bleLastWrite = 0;

static void setupBle() {
  if (!BLE.begin("DeviceLink-Printer")) {
    Serial0.println("BLE init failed");
    return;
  }
  BLEServer server = BLE.createServer();
  server.onConnect([](BLEServer, const BLEConnInfo &conn) {
    Serial0.printf("BLE connected %s mtu=%d\n", conn.getAddress().toString().c_str(), conn.getMTU());
  });
  server.onDisconnect([](BLEServer, const BLEConnInfo &, uint8_t reason) {
    Serial0.printf("BLE disconnected 0x%02x\n", reason);
    BLE.startAdvertising();
  });
  BLEService svc = server.createService(BLEUUID((uint16_t)0x18F0));
  BLECharacteristic data = svc.createCharacteristic(BLEUUID((uint16_t)0x2AF1), BLEProperty::Write | BLEProperty::WriteNR, BLEPermission::WriteOpen);
  data.onWrite([](BLECharacteristic &chr, const BLEConnInfo &) {
    size_t len = 0;
    chr.getValue(&len);
    bleReceived += len;
    bleLastWrite = millis();
  });
  bleStatus = svc.createCharacteristic(BLEUUID((uint16_t)0x2AF0), BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadOpen);
  bleStatus.setValue(String("ready"));
  server.start();
  BLEAdvertising adv = BLE.getAdvertising();
  adv.addServiceUUID(BLEUUID((uint16_t)0x18F0));
  adv.start();
  Serial0.println("BLE printer advertising");
}

static void serviceBle() {
  if (bleLastWrite && millis() - bleLastWrite > 300) {
    String msg = String("printed ") + (unsigned)bleReceived + " bytes";
    Serial0.printf("BLE %s\n", msg.c_str());
    bleStatus.setValue(msg);
    bleStatus.notify();
    bleReceived = 0;
    bleLastWrite = 0;
  }
}

// ------------------------------------------------------------------ USB vendor device
// Arduino-ESP32 4.0's USBVendor defines tud_vendor_rx_cb with the old one-argument
// signature, so TinyUSB never calls it and vendor.available() stays 0 while TinyUSB's
// 64-byte RX FIFO fills up and the host's writes stall. Read TinyUSB's FIFO directly.
extern "C" uint32_t tud_vendor_n_available(uint8_t idx);
extern "C" uint32_t tud_vendor_n_read(uint8_t idx, void *buffer, uint32_t bufsize);

USBVendor vendor(64);
static size_t usbReceived = 0;
static uint32_t usbLastRx = 0;

static void vendorWriteAll(const uint8_t *data, size_t len) {
  uint32_t until = millis() + 3000;
  while (len > 0 && millis() < until) {
    size_t n = vendor.write(data, len);
    data += n; len -= n;
    if (n == 0) { vendor.flush(); delay(1); }
  }
  vendor.flush();
}

static String cameraStatus() {
  char line[120];
  snprintf(line, sizeof(line), "camera=%s sensor=%04x frames=%u toobig=%u psram=%u\n",
           cameraName ? cameraName : "none", cameraPid, (unsigned)camFrames, (unsigned)camTooBig, (unsigned)ESP.getFreePsram());
  return String(line);
}

// Debug commands over the USB printer interface, for when the board is on a computer:
// "!crumbs" sends the crash trail and camera status, "!jpeg" sends "JPEG <size>\n" and one
// camera frame.
static bool usbCommand(const uint8_t *buf, int n) {
  if (n >= 7 && memcmp(buf, "!crumbs", 7) == 0) {
    String status = cameraStatus();
    vendorWriteAll((const uint8_t *)status.c_str(), status.length());
    vendorWriteAll((const uint8_t *)crumbs, min(crumbLen, (uint32_t)sizeof(crumbs)));
    return true;
  }
  if (n >= 5 && memcmp(buf, "!jpeg", 5) == 0) {
    int i = frameAcquire();
    char header[24];
    int len = snprintf(header, sizeof(header), "JPEG %u\n", i >= 0 ? (unsigned)camLen[i] : 0u);
    vendorWriteAll((const uint8_t *)header, len);
    if (i >= 0) vendorWriteAll(camBuf[i], camLen[i]);
    frameRelease(i);
    return true;
  }
  return false;
}

static void serviceUsb() {
  uint8_t buf[256];
  int n = (int)tud_vendor_n_available(0);
  if (n > 0) {
    n = (int)tud_vendor_n_read(0, buf, min(n, (int)sizeof(buf)));
    if (n >= 11 && memcmp(buf, "!bootloader", 11) == 0) enterBootloader();
    if (usbCommand(buf, n)) return;
    usbReceived += n;
    usbLastRx = millis();
  }
  if (usbLastRx && millis() - usbLastRx > 150) {
    char msg[40];
    int len = snprintf(msg, sizeof(msg), "printed %u bytes", (unsigned)usbReceived);
    vendor.write((const uint8_t *)msg, len);
    vendor.flush();
    Serial0.printf("USB %s\n", msg);
    usbReceived = 0;
    usbLastRx = 0;
  }
}

// ------------------------------------------------------------------ USB UVC camera
// A second USB function next to the vendor printer: a USB Video Class camera that
// streams over an isochronous endpoint, like a real webcam. TinyUSB's built-in video
// class in this core has a 64-byte streaming buffer, so this is a small class driver
// of its own, registered through usbd_app_driver_get_cb.
//   Format 1: MJPEG at 10 fps: the live camera at 640x480 when the board has one (see
//             setupCamera), else the four 640x360 frames from frames.h. The stored frames' Huffman
//             tables (DHT) are stripped, as most webcams do, so hosts must add them.
//   Format 2: YUY2 160x120 at 10 fps, moving colour bars.
#include "tusb.h"
#include "device/usbd_pvt.h"

// The S3's USB FIFO RAM is only 1 KB for all endpoints, so a full 1023-byte
// isochronous packet does not fit next to EP0 and the vendor endpoint. 512 B/ms
// is still enough for both formats at 10 fps.
#define UVC_ISO_SIZE 512
#define UVC_PROBE_LEN 34   // UVC 1.1 probe/commit
#define UVC_INTERVAL 1000000UL  // 100 ns units: 10 fps
#define YUY2_W 160
#define YUY2_H 120

static const uint16_t UVC_DESC_LEN = 8 + 9 + 40 + 9 + 113 + 9 + 7;
static uint8_t uvcEpIn = 0;
static uint8_t uvcVsItf = 0;
static uint8_t uvcAlt = 0;
static uint8_t uvcEpDesc[7];
static uint8_t uvcProbe[UVC_PROBE_LEN];
static uint8_t uvcCommit[UVC_PROBE_LEN];
static uint8_t uvcFormat = 1;  // committed format index
static CFG_TUD_MEM_ALIGN uint8_t uvcPacket[1024];
// The MJPEG frames are sent straight from flash without their DHT segments (UVC
// cameras usually omit them), as a list of spans; nothing is copied to RAM. Internal
// RAM is tight: BLE fails to start if the camera holds ~85 KB of buffers.
struct Span { uint32_t offset, length; };
#define MAX_SPANS 8
static Span mjpegSpans[FRAME_COUNT][MAX_SPANS];
static uint8_t mjpegSpanCount[FRAME_COUNT];
static size_t mjpegSizes[FRAME_COUNT];
static size_t mjpegMax = 0;
static uint16_t uvcMjpegW = 640, uvcMjpegH = 360;
static int uvcCamFrame = -1;  // camera buffer being sent, or -1
// Frame being sent
static bool uvcBusy = false;
static size_t uvcIndex = 0, uvcSize = 0, uvcOffset = 0;
static uint8_t uvcFid = 0;
static uint32_t uvcNextFrameAt = 0, uvcFrameNo = 0, uvcSent = 0;

static void put16(uint8_t *p, uint16_t v) { p[0] = v; p[1] = v >> 8; }
static void put32(uint8_t *p, uint32_t v) { for (int i = 0; i < 4; i++) p[i] = v >> (8 * i); }

static uint16_t uvcLoadDescriptor(uint8_t *dst, uint8_t *itf) {
  crumb("uvc desc itf=%u", *itf);
  uint8_t str = tinyusb_add_string_descriptor("DeviceLink Test Camera");
  uint8_t ep = tinyusb_get_free_in_endpoint();
  TU_VERIFY(ep != 0);
  uvcEpIn = 0x80 | ep;
  uint8_t vc = *itf, vs = *itf + 1;
  uvcVsItf = vs;
  uint8_t *p = dst;
  auto add = [&](std::initializer_list<uint8_t> bytes) { for (uint8_t b : bytes) *p++ = b; };
  // Interface association: video interface collection
  add({8, 0x0B, vc, 2, 0x0E, 0x03, 0x00, str});
  // VideoControl interface, header, camera terminal (1) -> output terminal (2)
  add({9, 0x04, vc, 0, 0, 0x0E, 0x01, 0x00, str});
  add({13, 0x24, 0x01, 0x10, 0x01, 40, 0, 0x00, 0x6C, 0xDC, 0x02, 1, vs});  // UVC 1.10, 48 MHz
  add({18, 0x24, 0x02, 1, 0x01, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 3, 0, 0, 0});
  add({9, 0x24, 0x03, 2, 0x01, 0x01, 0, 1, 0});
  // VideoStreaming interface, alt 0 (no bandwidth)
  add({9, 0x04, vs, 0, 0, 0x0E, 0x02, 0x00, 0});
  add({15, 0x24, 0x01, 2, 113, 0, uvcEpIn, 0, 2, 0, 0, 0, 1, 0, 0});
  // Format 1: MJPEG, one frame: the camera's size, or 640x360 for the stored frames
  add({11, 0x24, 0x06, 1, 1, 0x01, 1, 0, 0, 0, 0});
  uint8_t *f = p;
  add({30, 0x24, 0x07, 1, 0, 0, 0, 0, 0});
  put16(f + 5, uvcMjpegW); put16(f + 7, uvcMjpegH);
  p = f + 9;
  for (int i = 0; i < 21; i++) *p++ = 0;
  put32(f + 9, uvcMjpegW * uvcMjpegH * 2 * 10); put32(f + 13, uvcMjpegW * uvcMjpegH * 2 * 10);
  put32(f + 17, 64 * 1024); put32(f + 21, UVC_INTERVAL); f[25] = 1; put32(f + 26, UVC_INTERVAL);
  // Format 2: uncompressed YUY2, one frame 160x120
  add({27, 0x24, 0x04, 2, 1, 'Y', 'U', 'Y', '2', 0x00, 0x00, 0x10, 0x00, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71, 16, 1, 0, 0, 0, 0});
  f = p;
  add({30, 0x24, 0x05, 1, 0, 0, 0, 0, 0});
  put16(f + 5, YUY2_W); put16(f + 7, YUY2_H);
  p = f + 9;
  for (int i = 0; i < 21; i++) *p++ = 0;
  put32(f + 9, YUY2_W * YUY2_H * 16 * 10); put32(f + 13, YUY2_W * YUY2_H * 16 * 10);
  put32(f + 17, YUY2_W * YUY2_H * 2); put32(f + 21, UVC_INTERVAL); f[25] = 1; put32(f + 26, UVC_INTERVAL);
  // VideoStreaming alt 1: isochronous IN
  add({9, 0x04, vs, 1, 1, 0x0E, 0x02, 0x00, 0});
  add({7, 0x05, uvcEpIn, 0x05, UVC_ISO_SIZE & 0xFF, UVC_ISO_SIZE >> 8, 1});
  memcpy(uvcEpDesc, p - 7, 7);
  *itf += 2;
  uint16_t len = p - dst;
  crumb("uvc desc len=%u ep=%02x", len, uvcEpIn);
  if (len != UVC_DESC_LEN) Serial0.printf("UVC descriptor length %u, expected %u\n", len, UVC_DESC_LEN);
  return len;
}

static void uvcFillProbe(uint8_t *probe) {
  uint8_t format = (probe[2] == 2) ? 2 : 1;
  memset(probe, 0, UVC_PROBE_LEN);
  put16(probe, 1);  // bmHint: frame interval
  probe[2] = format;
  probe[3] = 1;
  put32(probe + 4, UVC_INTERVAL);
  put32(probe + 18, format == 1 ? (uint32_t)mjpegMax : YUY2_W * YUY2_H * 2);
  put32(probe + 22, UVC_ISO_SIZE);
  put32(probe + 26, 48000000);
  probe[30] = 0x03;  // bmFramingInfo: FID and EOF used
  probe[31] = probe[32] = probe[33] = 1;
}

// Eight vertical colour bars scrolling sideways, plus a white line moving down,
// generated byte by byte so no frame buffer is needed.
static uint8_t uvcYuy2At(size_t i, uint32_t n) {
  static const uint8_t bars[8][3] = {{235, 128, 128}, {210, 16, 146}, {170, 166, 16}, {145, 54, 34},
                                     {106, 202, 222}, {81, 90, 240}, {41, 240, 110}, {16, 128, 128}};
  int y = i / (YUY2_W * 2);
  int x = (i % (YUY2_W * 2)) / 4 * 2;
  const uint8_t *c = bars[((x + n * 4) / 20) % 8];
  switch (i % 4) {
    case 1: return c[1];
    case 3: return c[2];
    default: return (y == (int)(n % YUY2_H)) ? 255 : c[0];
  }
}

// Copies len bytes of the current frame, starting at offset, into dst.
static void uvcCopy(uint8_t *dst, size_t offset, size_t len) {
  if (uvcFormat != 1) {
    for (size_t i = 0; i < len; i++) dst[i] = uvcYuy2At(offset + i, uvcIndex);
    return;
  }
  if (uvcCamFrame >= 0) {
    memcpy(dst, camBuf[uvcCamFrame] + offset, len);
    return;
  }
  const uint8_t *src = FRAMES[uvcIndex % FRAME_COUNT];
  const Span *spans = mjpegSpans[uvcIndex % FRAME_COUNT];
  size_t base = 0;
  for (int k = 0; k < mjpegSpanCount[uvcIndex % FRAME_COUNT] && len > 0; k++) {
    if (offset >= base && offset < base + spans[k].length) {
      size_t from = offset - base;
      size_t n = min(len, (size_t)spans[k].length - from);
      memcpy(dst, src + spans[k].offset + from, n);
      dst += n; offset += n; len -= n;
    }
    base += spans[k].length;
  }
}

static void uvcEndFrame() {
  uvcBusy = false;
  frameRelease(uvcCamFrame);
  uvcCamFrame = -1;
}

// Queues the next isochronous packet: a slice of the current frame, or an empty packet
// while waiting for the next frame time.
static void uvcSendNext(uint8_t rhport) {
  if (uvcAlt == 0) return;
  uint16_t len = 0;
  static bool first = true;
  if (first) { first = false; crumb("uvc first packet"); }
  if (!uvcBusy && (int32_t)(millis() - uvcNextFrameAt) >= 0) {
    uvcNextFrameAt = millis() + UVC_INTERVAL / 10000;
    uvcIndex = uvcFrameNo;
    uvcSize = uvcFormat == 1 ? mjpegSizes[uvcIndex % FRAME_COUNT] : YUY2_W * YUY2_H * 2;
    if (uvcFormat == 1 && cameraOn) {
      uvcCamFrame = frameAcquire();
      uvcSize = uvcCamFrame >= 0 ? camLen[uvcCamFrame] : 0;
    }
    uvcBusy = uvcSize > 0;
    uvcOffset = 0;
    uvcFrameNo++;
  }
  if (uvcBusy) {
    size_t chunk = min((size_t)(UVC_ISO_SIZE - 2), uvcSize - uvcOffset);
    uvcCopy(uvcPacket + 2, uvcOffset, chunk);
    uvcOffset += chunk;
    bool last = uvcOffset >= uvcSize;
    uvcPacket[0] = 2;
    uvcPacket[1] = 0x80 | uvcFid | (last ? 0x02 : 0);
    len = chunk + 2;
    if (last) { uvcEndFrame(); uvcFid ^= 1; uvcSent++; }
  }
  usbd_edpt_xfer(rhport, uvcEpIn, uvcPacket, len, false);
}

static void uvcDriverInit(void) {}
static bool uvcDriverDeinit(void) { return true; }
static void uvcDriverReset(uint8_t) { uvcAlt = 0; uvcEndFrame(); }

static uint16_t uvcDriverOpen(uint8_t rhport, tusb_desc_interface_t const *itf, uint16_t maxLen) {
  if (itf->bInterfaceClass != 0x0E || itf->bInterfaceSubClass != 0x01) return 0;
  crumb("uvc open itf=%u max=%u", itf->bInterfaceNumber, maxLen);
  const uint8_t *start = (const uint8_t *)itf, *p = start, *end = start + maxLen;
  uint8_t vc = itf->bInterfaceNumber;
  while (p < end && p[0] >= 2) {
    if (p != start && p[1] == TUSB_DESC_INTERFACE_ASSOCIATION) break;
    if (p[1] == TUSB_DESC_INTERFACE && p[2] != vc && p[2] != vc + 1) break;
    if (p[1] == TUSB_DESC_ENDPOINT) crumb("uvc iso alloc %02x", p[2]);
    if (p[1] == TUSB_DESC_ENDPOINT && !usbd_edpt_iso_alloc(rhport, p[2], UVC_ISO_SIZE)) {
      crumb("uvc iso alloc FAILED");
      Serial0.println("UVC: no FIFO room for the isochronous endpoint");
      return 0;
    }
    p += p[0];
  }
  uvcFillProbe(uvcProbe);
  memcpy(uvcCommit, uvcProbe, UVC_PROBE_LEN);
  crumb("uvc open len=%u", (unsigned)(p - start));
  return p - start;
}

static bool uvcDriverControl(uint8_t rhport, uint8_t stage, tusb_control_request_t const *req) {
  if (req->bmRequestType_bit.recipient != TUSB_REQ_RCPT_INTERFACE) return false;
  uint8_t itf = tu_u16_low(req->wIndex);
  if (stage == CONTROL_STAGE_SETUP) crumb("uvc ctl t=%02x r=%02x v=%04x i=%u", req->bmRequestType, req->bRequest, req->wValue, itf);
  if (req->bmRequestType_bit.type == TUSB_REQ_TYPE_STANDARD) {
    if (itf != uvcVsItf) return req->bRequest == TUSB_REQ_SET_INTERFACE ? (stage != CONTROL_STAGE_SETUP || tud_control_status(rhport, req)) : false;
    if (req->bRequest == TUSB_REQ_GET_INTERFACE) {
      return stage != CONTROL_STAGE_SETUP || tud_control_xfer(rhport, req, &uvcAlt, 1);
    }
    if (req->bRequest != TUSB_REQ_SET_INTERFACE) return false;
    if (stage != CONTROL_STAGE_SETUP) return true;
    uvcAlt = tu_u16_low(req->wValue);
    uvcEndFrame();
    if (uvcAlt == 1) {
      if (!usbd_edpt_iso_activate(rhport, (tusb_desc_endpoint_t const *)uvcEpDesc)) return false;
      uvcNextFrameAt = millis();
      uvcSendNext(rhport);
      Serial0.printf("UVC streaming format %u\n", uvcFormat);
    } else {
      Serial0.printf("UVC stopped after %lu frames\n", (unsigned long)uvcSent);
    }
    return tud_control_status(rhport, req);
  }
  if (req->bmRequestType_bit.type != TUSB_REQ_TYPE_CLASS || itf != uvcVsItf) return false;
  uint8_t selector = tu_u16_high(req->wValue);
  if (selector != 1 && selector != 2) return false;  // only probe (1) and commit (2)
  uint8_t *target = selector == 1 ? uvcProbe : uvcCommit;
  static uint8_t reply[UVC_PROBE_LEN];
  static uint8_t lenReply[2] = {UVC_PROBE_LEN, 0};
  static uint8_t info = 0x03;
  if (stage == CONTROL_STAGE_SETUP) {
    uint16_t n = min(req->wLength, (uint16_t)UVC_PROBE_LEN);
    switch (req->bRequest) {
      case 0x01:  // SET_CUR
        memset(target, 0, UVC_PROBE_LEN);
        return tud_control_xfer(rhport, req, target, n);
      case 0x81:  // GET_CUR
        memcpy(reply, target, UVC_PROBE_LEN);
        return tud_control_xfer(rhport, req, reply, n);
      case 0x82: case 0x83: case 0x87:  // GET_MIN / GET_MAX / GET_DEF
        memset(reply, 0, UVC_PROBE_LEN);
        reply[2] = uvcProbe[2] ? uvcProbe[2] : 1;
        uvcFillProbe(reply);
        return tud_control_xfer(rhport, req, reply, n);
      case 0x85: return tud_control_xfer(rhport, req, lenReply, min(req->wLength, (uint16_t)2));
      case 0x86: return tud_control_xfer(rhport, req, &info, 1);
      default: return false;
    }
  }
  if (stage == CONTROL_STAGE_DATA && req->bRequest == 0x01) {
    uvcFillProbe(target);  // accept the format index, fix up everything else
    if (selector == 2) {
      uvcFormat = target[2];
      Serial0.printf("UVC commit: format %u\n", uvcFormat);
    }
  }
  return true;
}

static bool uvcDriverXfer(uint8_t rhport, uint8_t ep, xfer_result_t, uint32_t) {
  if (ep == uvcEpIn) uvcSendNext(rhport);
  return true;
}

static const usbd_class_driver_t uvcDriver = {
  .name = "DeviceLinkUVC",
  .init = uvcDriverInit,
  .deinit = uvcDriverDeinit,
  .reset = uvcDriverReset,
  .open = uvcDriverOpen,
  .control_xfer_cb = uvcDriverControl,
  .xfer_cb = uvcDriverXfer,
  .xfer_isr = nullptr,
  .sof = nullptr,
};

// TinyUSB asks for application class drivers through usbd_app_driver_get_cb, defined
// in uvc_hook.cpp (Arduino's prototype generator garbles its return type here).
const void *uvcDriverHandle() { return &uvcDriver; }

// Maps each MJPEG frame without its DHT segments.
static void setupUvc() {
  for (size_t i = 0; i < FRAME_COUNT; i++) {
    const uint8_t *src = FRAMES[i];
    size_t size = FRAME_SIZES[i];
    Span *spans = mjpegSpans[i];
    int count = 0;
    auto add = [&](size_t offset, size_t length) {
      if (count > 0 && spans[count - 1].offset + spans[count - 1].length == offset) spans[count - 1].length += length;
      else if (count < MAX_SPANS) spans[count++] = {(uint32_t)offset, (uint32_t)length};
    };
    add(0, 2);  // SOI
    size_t at = 2;
    while (at + 4 <= size && src[at] == 0xFF && src[at + 1] != 0xDA) {
      size_t seg = 2 + ((src[at + 2] << 8) | src[at + 3]);
      if (src[at + 1] != 0xC4) add(at, seg);
      at += seg;
    }
    add(at, size - at);  // SOS, scan data, EOI
    size_t total = 0;
    for (int k = 0; k < count; k++) total += spans[k].length;
    mjpegSpanCount[i] = count;
    mjpegSizes[i] = total;
    mjpegMax = max(mjpegMax, total);
    Serial0.printf("UVC frame %u: %u bytes, %u without DHT in %d spans\n", (unsigned)i, (unsigned)size, (unsigned)total, count);
  }
  if (cameraOn) {
    uvcMjpegW = CAM_WIDTH;
    uvcMjpegH = CAM_HEIGHT;
    mjpegMax = CAM_BUF_SIZE;
  }
  tinyusb_enable_interface(USB_INTERFACE_CUSTOM, UVC_DESC_LEN, uvcLoadDescriptor);
}

// ------------------------------------------------------------------ main
void setup() {
  Serial0.begin(115200);
  esp_reset_reason_t reason = esp_reset_reason();
  if (crumbMagic != 0xC0FFEE42) { crumbMagic = 0xC0FFEE42; crumbLen = 0; }
  // ESP_RST_WDT is left out: fullReset() uses the RTC watchdog on purpose.
  if (reason == ESP_RST_PANIC || reason == ESP_RST_INT_WDT || reason == ESP_RST_TASK_WDT) safeMode(reason);
  crumbLen = 0;
  set_arduino_panic_handler(onPanic, nullptr);
  crumb("boot reason=%d", (int)reason);
  // A hang in setup or loop also ends in safe mode: the watchdog panics after 10 s.
  esp_task_wdt_config_t wdt = {.timeout_ms = 10000, .idle_core_mask = 0, .trigger_panic = true};
  if (esp_task_wdt_reconfigure(&wdt) != ESP_OK) esp_task_wdt_init(&wdt);
  esp_task_wdt_add(NULL);

  USB.VID(0x303A);
  USB.PID(0x8DEC);
  USB.productName("DeviceLink Test Printer");
  USB.manufacturerName("react-native-device-link");
  vendor.begin();
  crumb("camera");
  setupCamera();
  crumb("setupUvc");
  setupUvc();
  crumb("USB.begin");
  USB.begin();
  crumb("USB started");

  crumb("WiFi");
  WiFi.mode(WIFI_AP);
  WiFi.softAP(AP_SSID, AP_PASS);
  otaServer.begin();
  Serial0.printf("AP %s at %s\n", AP_SSID, WiFi.softAPIP().toString().c_str());
  mjpegServer.begin();
  printerServer.begin();
  echoServer.begin();
  udpEcho.begin(7001);
  if (MDNS.begin("devicelink-cam")) {
    MDNS.addService("http", "tcp", 8196);
    MDNS.addService("pdl-datastream", "tcp", 9100);
  }

  crumb("BLE heap=%u", (unsigned)ESP.getFreeHeap());
  setupBle();
  crumb("setup done heap=%u min=%u", (unsigned)ESP.getFreeHeap(), (unsigned)ESP.getMinFreeHeap());
}

void loop() {
  esp_task_wdt_reset();
  serviceMjpeg();
  servicePrinter();
  serviceEcho();
  serviceBle();
  serviceUsb();
  serviceOta();
  delay(1);
}
