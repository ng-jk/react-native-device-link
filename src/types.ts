export type Bytes = Uint8Array | number[] | string;

export type TcpNativeOptions = {
  tls: boolean;
  allowSelfSigned: boolean;
  timeoutMs: number;
};

export type UdpNativeOptions = {
  port: number;
  broadcast: boolean;
  reuseAddress: boolean;
  multicastGroup: string | null;
};

export type MdnsService = {
  name: string;
  type: string;
  /** IPv4 address (or hostname) of the device, null if it could not be resolved. */
  host: string | null;
  port: number | null;
  txt: Record<string, string>;
};

export type BleDevice = {
  /** MAC address on Android, CoreBluetooth UUID on iOS. */
  id: string;
  name: string | null;
  rssi: number;
};

export type BleCharacteristic = {
  uuid: string;
  properties: ('read' | 'write' | 'writeWithoutResponse' | 'notify' | 'indicate')[];
};

export type BleService = {
  uuid: string;
  characteristics: BleCharacteristic[];
};

export type UsbDevice = {
  /** Android device path, e.g. /dev/bus/usb/001/002. Use it to open the device. */
  name: string;
  vendorId: number;
  productId: number;
  productName: string | null;
  manufacturerName: string | null;
  deviceClass: number;
  hasPermission: boolean;
};

/** Events emitted by the native module. All binary data is base64. */
export type NativeEvents = {
  onTcpData(event: { id: string; data: string }): void;
  onTcpClose(event: { id: string; error: string | null }): void;
  onUdpMessage(event: { id: string; data: string; host: string; port: number }): void;
  onServiceFound(event: MdnsService & { browseId: string }): void;
  onServiceLost(event: { browseId: string; name: string; type: string }): void;
  onBleDevice(event: BleDevice): void;
  onBleNotify(event: { deviceId: string; service: string; characteristic: string; data: string }): void;
  onBleDisconnect(event: { deviceId: string; error: string | null }): void;
  onUsbData(event: { id: string; data: string }): void;
  onWifiLost(event: { ssid: string }): void;
};
