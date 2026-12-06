// react-native-device-link test device for an ESP32-S3.
//
// One board stands in for three kinds of hardware at once:
//   Wi-Fi  Own access point "DeviceLink-Cam" / "devicelink" at 192.168.4.1, like a camera hotspot.
//          HTTP MJPEG on 8196 (transport "mjpeg-http"), raw printer on 9100,
//          TCP echo on 7000, UDP echo on 7001, mDNS "devicelink-cam.local".
//   BLE    Printer "DeviceLink-Printer": service 18F0, write 2AF1, notify 2AF0.
//          After a write burst it notifies "printed <n> bytes".
//   USB    Vendor-class device (bulk IN/OUT) on the native USB port. Whatever is
//          written is answered with "printed <n> bytes".
// Logs go to UART0 (the "COM"/UART USB port if the board has one).
//
// Build (from the repo root):
//   arduino-cli compile -b esp32:esp32:esp32s3:USBMode=default,CDCOnBoot=default,PartitionScheme=huge_app tools/esp32-testdevice
// Flash: hold BOOT, tap RESET, release BOOT, then
//   arduino-cli upload  -b esp32:esp32:esp32s3:USBMode=default,CDCOnBoot=default,PartitionScheme=huge_app -p <port> tools/esp32-testdevice
// Later re-flashes without buttons: send "!bootloader\n" to TCP 7000 or over USB.

#include <Arduino.h>
#include <BLE.h>
#include <ESPmDNS.h>
#include <USB.h>
#include <USBVendor.h>
#include <WiFi.h>
#include <esp32-hal-tinyusb.h>

#include "frames.h"

static const char *AP_SSID = "DeviceLink-Cam";
static const char *AP_PASS = "devicelink";

// ------------------------------------------------------------------ helpers
static void enterBootloader() {
  Serial0.println("rebooting into the USB bootloader");
  delay(100);
  usb_persist_restart(RESTART_BOOTLOADER);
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
    c.stop();
    if (line.startsWith("!bootloader")) enterBootloader();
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

static void serviceUsb() {
  uint8_t buf[256];
  int n = (int)tud_vendor_n_available(0);
  if (n > 0) {
    n = (int)tud_vendor_n_read(0, buf, min(n, (int)sizeof(buf)));
    if (n >= 11 && memcmp(buf, "!bootloader", 11) == 0) enterBootloader();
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

// ------------------------------------------------------------------ main
void setup() {
  Serial0.begin(115200);

  USB.VID(0x303A);
  USB.PID(0x8DEC);
  USB.productName("DeviceLink Test Printer");
  USB.manufacturerName("react-native-device-link");
  vendor.begin();
  USB.begin();

  WiFi.mode(WIFI_AP);
  WiFi.softAP(AP_SSID, AP_PASS);
  Serial0.printf("AP %s at %s\n", AP_SSID, WiFi.softAPIP().toString().c_str());
  mjpegServer.begin();
  printerServer.begin();
  echoServer.begin();
  udpEcho.begin(7001);
  if (MDNS.begin("devicelink-cam")) {
    MDNS.addService("http", "tcp", 8196);
    MDNS.addService("pdl-datastream", "tcp", 9100);
  }

  setupBle();
}

void loop() {
  serviceMjpeg();
  servicePrinter();
  serviceEcho();
  serviceBle();
  serviceUsb();
  delay(1);
}
