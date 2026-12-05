# react-native-device-link

An Expo Module that connects React Native apps to local devices such as printers and cameras.

The native layer is kept small. It covers only what JavaScript cannot do:

| Native (Kotlin / Swift) | Android | iOS |
|---|---|---|
| TCP sockets (+ TLS, self-signed allowed) | `java.net.Socket` | `Network.framework` |
| UDP sockets (unicast, broadcast, multicast) | `DatagramSocket` + `MulticastLock` | BSD sockets |
| mDNS / Bonjour browse + resolve | `NsdManager` | `NWBrowser` |
| Bluetooth LE (scan, connect, write, notify) | `BluetoothGatt` | `CoreBluetooth` |
| USB host bulk transfer | `UsbManager` | not possible (MFi only) |
| Join a device's Wi-Fi AP | `WifiNetworkSpecifier` + `bindProcessToNetwork` | `NEHotspotConfiguration` |
| `<RtspView>` native video | Media3 ExoPlayer | **placeholder**, see below |

Everything else is plain TypeScript on top of those: ESC/POS builder, SSDP discovery,
and (to add) ZPL, IPP, ONVIF, WS-Discovery and PTP/IP.

## Install (in an Expo / prebuild app)

```bash
npx expo install ./path/to/react_native_connector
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

## Usage

```ts
import {
  requestAndroidPermissions,
  discoverServices, ServiceTypes, ssdpSearch,
  TcpSocket, UdpSocket, EscPos, printRaw,
  Ble, Usb, joinWifi, releaseWifi, RtspView,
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

## Still to do

- [ ] iOS `RtspView`: add MobileVLCKit (simplest) or FFmpeg + VideoToolbox into `ios/RtspView.swift`
- [ ] JS protocol adapters: ZPL / TSPL (labels), IPP (office printers via `fetch`), ONVIF (SOAP via `fetch`), WS-Discovery (UDP 3702), PTP/IP (TCP 15740)
- [ ] Image to printer raster (dithering), possibly native for speed
- [ ] Optional: Bluetooth Classic SPP on Android for older receipt printers
- [ ] Example app and tests

## Layout

```
src/                     TypeScript API (transports, discovery, protocols)
android/.../devicelink/
  DeviceLinkModule.kt   module definition
  TcpManager.kt UdpManager.kt MdnsManager.kt BleManager.kt
  UsbTransport.kt WifiController.kt RtspView.kt
ios/
  DeviceLinkModule.swift
  TcpManager.swift UdpManager.swift MdnsManager.swift BleManager.swift
  WifiController.swift RtspView.swift
app.plugin.js            Expo config plugin (Info.plist, entitlements, manifest)
```
