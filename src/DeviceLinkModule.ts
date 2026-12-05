import { NativeModule, requireNativeModule } from 'expo';

import type {
  BleService,
  NativeEvents,
  TcpNativeOptions,
  UdpNativeOptions,
  UsbDevice,
} from './types';

/**
 * The raw native surface. Only the parts JavaScript cannot do live here:
 * sockets, OS discovery, Bluetooth, USB and Wi-Fi control. Binary payloads are base64.
 * Prefer the typed wrappers exported from the package root.
 */
declare class DeviceLinkNative extends NativeModule<NativeEvents> {
  // TCP (optionally TLS)
  tcpConnect(id: string, host: string, port: number, options: TcpNativeOptions): Promise<void>;
  tcpWrite(id: string, data: string): Promise<void>;
  tcpClose(id: string): void;

  // UDP (unicast, broadcast, multicast). Resolves with the bound local port.
  udpBind(id: string, options: UdpNativeOptions): Promise<number>;
  udpSend(id: string, host: string, port: number, data: string): Promise<void>;
  udpClose(id: string): void;

  // mDNS / Bonjour / DNS-SD
  mdnsStart(browseId: string, type: string): Promise<void>;
  mdnsStop(browseId: string): void;

  // Bluetooth Low Energy
  bleStartScan(serviceUuids: string[]): void;
  bleStopScan(): void;
  bleConnect(deviceId: string): Promise<{ mtu: number; services: BleService[] }>;
  bleWrite(
    deviceId: string,
    service: string,
    characteristic: string,
    data: string,
    withResponse: boolean
  ): Promise<void>;
  bleSetNotify(deviceId: string, service: string, characteristic: string, enable: boolean): Promise<void>;
  bleDisconnect(deviceId: string): void;

  // USB host (Android only; iOS rejects)
  usbList(): UsbDevice[];
  usbRequestPermission(name: string): Promise<boolean>;
  usbOpen(id: string, name: string): Promise<void>;
  usbWrite(id: string, data: string): Promise<void>;
  usbClose(id: string): void;

  // Wi-Fi: join a device's own access point and route app traffic through it
  wifiJoin(ssid: string, password: string | null): Promise<void>;
  wifiRelease(): void;
}

export default requireNativeModule<DeviceLinkNative>('DeviceLink');
