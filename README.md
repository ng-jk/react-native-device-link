# react-native-device-link

An Expo Module that connects React Native apps to local devices such as printers and cameras.

> **Alpha.** The Android side has been tested on a real phone. iOS code exists but nobody has run it yet.
> See [Status](#status) for exactly what is confirmed.

## Status

Tested on 2026-12-06 with `0.1.0-alpha.2`.

**New in `0.1.0-alpha.2`:** USB (UVC) webcams on Android (`UsbCamera`, transport F), tested with
live video from a real camera sensor. USB devices that include a camera now ask for the Android
`CAMERA` permission before the USB dialog, which Android requires.

**Test rig**
- Phone: OPPO Reno5 F (Android 13, ColorOS 13, MediaTek), over Wi-Fi and USB OTG.
- Emulator: Android 17 (API 37) on an Apple Silicon Mac.
- Test devices:
  - An ESP32-S3-CAM board (OV3660 camera) running [`tools/esp32-testdevice`](tools/esp32-testdevice). It acts as a camera hotspot, a BLE printer, and a USB printer that is also a USB (UVC) camera. On a board with a camera sensor both cameras send live video; otherwise stored test frames.
  - A Node mock, [`tools/mock-devices.mjs`](tools/mock-devices.mjs), that impersonates every camera transport and a printer.

Legend:
- ✅ **Confirmed**: works on a real Android phone.
- 🟢 **Working**: works on the emulator and against mocks, not yet on real hardware.
- 🟡 **On track**: being built now.
- ⚪ **Pending**: not started, or written but never run.

| Feature | Android | iOS |
|---|---|---|
| TCP socket (write, read, close) | ✅ | ⚪ written, untested |
| UDP socket (unicast echo) | ✅ | ⚪ written, untested |
| UDP broadcast / multicast | 🟢 SSDP on home Wi-Fi | ⚪ needs Apple multicast entitlement |
| mDNS browse + resolve (`discoverServices`) | ✅ home Wi-Fi and the camera's AP | ⚪ written, untested |
| SSDP search (`ssdpSearch`) | ✅ | ⚪ needs multicast entitlement |
| Raw printer over TCP 9100 (`printRaw` + `EscPos`) | ✅ | ⚪ |
| BLE scan / connect / write / notify | ✅ ESP32 BLE printer, write with response, notify reply | ⚪ written, untested |
| USB printer (bulk OUT + IN reply, permission) | ✅ ESP32 vendor device over OTG | ❌ not possible (MFi only) |
| Join device Wi-Fi AP (`joinWifi` / `releaseWifi`) | ✅ ESP32 hotspot, then stream/print/mDNS over it | ⚪ written, untested |
| `RtspView` | 🟢 ExoPlayer, not tried with a real RTSP camera | ⚪ placeholder only |
| **Wi-Fi camera module** (`DeviceLinkCamera`, Android only) | | |
| A: `uav-udp` reliable UDP MJPEG | ✅ against mock | ⚪ no iOS module yet |
| B: `rtl-http` handshake + MJPEG | ✅ against mock | ⚪ |
| C: `mtk-http` MJPEG + commands + button + stills | ✅ against mock | ⚪ |
| D: `mrkv-tcp` MJPEG / H.264 + button | ✅ against mock | ⚪ |
| Generic `mjpeg-http` | ✅ ESP32 camera hotspot | ⚪ |
| Snapshot and MP4 recording | ✅ | ⚪ |
| USB (UVC) cameras (`UsbCamera`, transport F) | ✅ ESP32-S3 camera board (OV3660) as a UVC camera over OTG: live MJPEG 640×480 at ~10 fps, YUY2, isochronous, snapshot, while printing over the same cable | ❌ iPhone: no API · ⚪ iPadOS 17+: not implemented, needs a real iPad |
| JS adapters: ZPL / TSPL, IPP, ONVIF, WS-Discovery, PTP/IP | ⚪ | ⚪ |
| Image to printer raster (dithering) | ⚪ | ⚪ |
| Bluetooth Classic SPP (old receipt printers) | ⚪ | ❌ not possible (MFi only) |

"Against mock" means the transport was checked on a real phone against a
mock that talks the same protocol, not against the actual camera model.

### Known device quirks

- **ColorOS (OPPO / OnePlus / realme):**
  - `adb shell pm grant` is silently ignored, so permissions must be allowed on screen.
  - `joinWifi` first shows an app chooser; pick "Settings".
  - USB OTG switches itself off after about 10 minutes idle. Turn it back on in Settings → Additional Settings, then replug the device.
  - Android asks for USB permission again after every replug.
- **Android `joinWifi`** binds the whole app to the device network. Metro reloads and the internet are unreachable until `releaseWifi()`.
- **ESP32 Arduino core 4.0.0:** `USBVendor` never receives data, so the host's bulk writes stall. This is a core bug, not the library's. [`tools/esp32-testdevice`](tools/esp32-testdevice) shows the workaround.

### Help wanted: test reports and patches from other devices

So far only one phone and simulated devices have been tested. Reports and patches are very welcome, especially for:

- **iOS / iPadOS:** everything in the iOS column.
- **Other Android brands:** Samsung, Pixel, Xiaomi and so on, especially for `joinWifi`, BLE and USB permissions.
- **Real printers:** Epson, Star, Xprinter and other ESC/POS printers, over Wi-Fi, BLE or USB.
- **Real Wi-Fi cameras** behind transports A–D, and RTSP cameras.
- **USB cameras (UVC):** real webcams on any Android phone.

Please [open an issue](https://github.com/ng-jk/react-native-device-link/issues) with:
- the device model and OS version;
- the feature you tried;
- what happened, with logs if you have them.

You can also send a PR. The [example app](example) has a button for each feature.

## Design

The native layer is kept small. It covers only what JavaScript cannot do:

| Native (Kotlin / Swift) | Android | iOS |
|---|---|---|
| TCP sockets (+ TLS, self-signed allowed) | `java.net.Socket` | `Network.framework` |
| UDP sockets (unicast, broadcast, multicast) | `DatagramSocket` + `MulticastLock` | BSD sockets |
| mDNS / Bonjour browse + resolve | `NsdManager` | `NWBrowser` |
| Bluetooth LE (scan, connect, write, notify) | `BluetoothGatt` | `CoreBluetooth` |
| USB host bulk transfer | `UsbManager` | not possible (MFi only) |
| USB UVC cameras (webcams over OTG) | `UsbManager` + usbfs isochronous streaming (`uvc_stream.c`) | not supported, see below |
| Join a device's Wi-Fi AP | `WifiNetworkSpecifier` + `bindProcessToNetwork` | `NEHotspotConfiguration` |
| `<RtspView>` native video | Media3 ExoPlayer | **placeholder**, see below |

Everything else is plain TypeScript on top of those: ESC/POS builder, SSDP discovery,
and (to add) ZPL, IPP, ONVIF, WS-Discovery and PTP/IP.

## Install (in an Expo / prebuild app)

```bash
npx expo install react-native-device-link
```

`app.json`:

```json
{
  "expo": {
    "plugins": [
      ["react-native-device-link", { "multicast": false, "hotspot": false }]
    ]
  }
}
```

Plugin options:

| Option | Default | Effect |
|---|---|---|
| `bonjourServices` | IPP, IPPS, raw printer, LPD, RTSP, HTTP, PTP | iOS `NSBonjourServices`. Every type you browse must be listed |
| `localNetworkUsage` / `bluetoothUsage` | generic text | iOS permission prompt text |
| `multicast` | `false` | iOS multicast entitlement (needed for UDP broadcast/multicast, SSDP). [Request it from Apple](https://developer.apple.com/contact/request/networking-multicast) first |
| `hotspot` | `false` | iOS Hotspot Configuration entitlement, for `joinWifi` |
| `cleartextTraffic` | `true` | Android: allow `http://` to local devices |

Then run `npx expo prebuild` and build a dev client. This does not work in Expo Go.

Android permissions come from the library's manifest: network, Wi-Fi, Bluetooth, and `CAMERA`
(Android only lets apps that hold it use USB cameras; the camera feature is marked optional, so
the app still installs on devices without a camera). An app that never uses USB cameras can drop
it in its own `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.CAMERA" tools:node="remove" />
```

## Usage

```ts
import {
  requestAndroidPermissions,
  discoverServices, ServiceTypes, ssdpSearch,
  TcpSocket, UdpSocket, EscPos, printRaw,
  Ble, Usb, joinWifi, releaseWifi, RtspView,
  DeviceLinkCamera, CameraPreview, // Wi-Fi camera module (Android)
} from 'react-native-device-link';

await requestAndroidPermissions(['ble', 'wifi']);

// Find network printers, then print a receipt over RAW 9100
const printers = await discoverServices(ServiceTypes.rawPrinter);
const receipt = new EscPos().init().align('center').bold().line('HELLO').bold(false)
  .line('Total: 12.50').qr('https://example.com').feed(3).cut().build();
await printRaw(printers[0].host!, receipt);

// Raw TCP request/response
const sock = await TcpSocket.connect('192.168.1.50', 9100);
const reply = sock.read({ until: (b) => b.length >= 1, timeoutMs: 2000 });
await sock.write([0x10, 0x04, 0x01]); // ESC/POS realtime status
console.log(await reply);
sock.close();

// UPnP cameras (iOS needs the multicast entitlement)
const devices = await ssdpSearch({ timeoutMs: 3000 });

// BLE printer
const stop = Ble.startScan((d) => console.log(d));
const conn = await Ble.connect(deviceId);
await conn.write('18f0', '2af1', receipt); // chunked by MTU automatically

// USB printer (Android)
const [dev] = Usb.list();
if (dev && (await Usb.requestPermission(dev.name))) {
  const usb = await Usb.open(dev.name);
  await usb.write(receipt);
  usb.close();
}

// Wi-Fi cameras (Android): DeviceLinkCamera + <CameraPreview>, options in src/camera/types.ts
// transports: 'uav-udp' | 'rtl-http' | 'mtk-http' | 'mrkv-tcp' | 'mjpeg-http'

// USB webcam (UVC) over OTG (Android)
import { UsbCamera, CameraPreview, DeviceLinkCamera } from 'react-native-device-link';
const [cam] = await UsbCamera.list();
const info = await UsbCamera.open(cam.name); // CAMERA + USB permission dialogs, then formats
await UsbCamera.startStream({ width: 1280, height: 720 }); // MJPEG preferred, YUY2 fallback
<CameraPreview style={{ width: 320, height: 180 }} />    // or DeviceLinkCamera.addListener('onFrame', ...)
const { uri } = await UsbCamera.snapshot();               // JPEG in the app cache
await UsbCamera.close();

// Camera on its own hotspot, then live video
await joinWifi('CAMERA-1234', 'password');
<RtspView style={{ width: 320, height: 180 }} url="rtsp://192.168.1.1:554/live" />
releaseWifi();
```

## Behavior notes

- **Binary data** crosses the bridge as base64. The JS wrappers take `Uint8Array | number[] | string`.
- **Explicit `close()` / `disconnect()`** does not fire `onClose` / `onDisconnect`. Those fire only when the device or network ends the connection.
- **Android `joinWifi`** binds the whole app process to the device network, so Metro (dev reload) and internet are unreachable until `releaseWifi()`.
- **iOS `joinWifi`** can report success even when the join failed. Confirm by connecting to the device.
- **iOS Local Network permission** has no request API. The prompt appears on first socket or browse. Until it is allowed, mDNS waits and TCP connects fail.
- **BLE** operations per device are queued in JS. Writes without response are flow-controlled natively.

## USB cameras (UVC)

| Platform | UVC cameras |
|---|---|
| Android 7+ with USB host (OTG) | **Supported.** MJPEG and YUY2 formats, isochronous and bulk endpoints |
| iOS (iPhone) | **Not supported.** iPhone has no API for USB cameras |
| iPadOS 17+ | Not implemented yet. iPadOS exposes UVC cameras as AVFoundation external cameras; adding it needs a real iPad to test on |

How it works on Android: Kotlin parses the camera's descriptors, negotiates the format
(UVC probe/commit) and picks the alternate setting. Streaming runs in a small C file
(`android/src/main/cpp/uvc_stream.c`, about 250 lines, no third-party code) that submits
isochronous URBs on the `UsbDeviceConnection` file descriptor, because the Java USB API has
no isochronous transfers. Frames leave as JPEG (YUY2 is converted on the phone; MJPEG frames
get the standard Huffman tables inserted when the camera omits them), so they share
`onFrame`, `<CameraPreview>`, snapshots and recording with the Wi-Fi cameras.

Permissions: Android 9+ only lets an app use a USB device with a video interface if it
holds the `CAMERA` runtime permission, and otherwise refuses USB access without showing a
dialog. The library declares `CAMERA` (with the camera feature marked optional) and asks for
it before the USB dialog. This also applies to the generic USB transport when the device is
a composite with a camera interface.

Limits:

- One USB camera at a time, and it replaces any Wi-Fi camera stream.
- Formats other than MJPEG and YUY2 (H.264, NV12) are not offered.
- Camera controls (exposure, focus, white balance) are not exposed yet.
- The phone must supply enough power over OTG; some phones (ColorOS) also switch OTG off after a few idle minutes.
- The Android Camera2 "external camera" path is not used: few phones ship that HAL, and where they do the system camera service owns the device.

## Layout

```
src/                     TypeScript API (transports, discovery, protocols)
android/.../devicelink/
  DeviceLinkModule.kt   module definition
  TcpManager.kt UdpManager.kt MdnsManager.kt BleManager.kt
  UsbTransport.kt WifiController.kt RtspView.kt
  DeviceLinkCameraModule.kt   Wi-Fi cameras (A-D) and USB UVC cameras (F)
  UvcCamera.kt                UVC descriptors, probe/commit, frame conversion
android/src/main/cpp/
  uvc_stream.c          isochronous/bulk UVC streaming over usbfs
ios/
  DeviceLinkModule.swift
  TcpManager.swift UdpManager.swift MdnsManager.swift BleManager.swift
  WifiController.swift RtspView.swift
app.plugin.js            Expo config plugin (Info.plist, entitlements, manifest)
example/                 Expo test app with a button per feature
tools/mock-devices.mjs   Node mock of every camera transport, printer and SSDP
tools/esp32-testdevice/  ESP32-S3 firmware: camera hotspot + BLE printer + USB printer and UVC camera
```
