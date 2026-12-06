export type CameraState = 'idle' | 'connecting' | 'connected' | 'streaming' | 'error';

export type CameraStatus = {
  state: CameraState;
  transport?: CameraTransport;
  /** USB device name (`/dev/bus/usb/...`) while a USB camera is open. */
  usbDevice?: string;
  host?: string;
  port?: number;
  ssid?: string;
  message?: string;
};

export type ActiveWifiInfo = {
  /** The phone's own IPv4 address on Wi-Fi. Useful to detect a camera by subnet. */
  localIp?: string;
  network?: string;
};

/**
 * Camera stream transports:
 * - `uav-udp`: reliable UDP on port 8800, JPEG fragments with ACKs (transport A)
 * - `rtl-http`: TCP 15006 handshake + HTTP MJPEG (transport B)
 * - `mtk-http`: HTTP MJPEG + TCP 8150 commands + TCP 15002 button + HTTP 18196 stills (transport C)
 * - `mrkv-tcp`: TCP 40005 MJPEG blocks or raw H.264, button on TCP 40004 (transport D)
 * - `mjpeg-http`: any plain HTTP MJPEG stream
 * - `uvc-usb`: USB Video Class camera over USB OTG (transport F, Android only).
 *   Use `openUsbCameraAsync` / `startUsbStreamAsync` instead of connect/startStream.
 */
export type CameraTransport = 'uav-udp' | 'rtl-http' | 'mtk-http' | 'mrkv-tcp' | 'mjpeg-http' | 'uvc-usb';

export type CameraConnectOptions = {
  /** Join this Wi-Fi first (Android 10+ shows a system dialog). Omit to use the current Wi-Fi. */
  ssid?: string;
  passphrase?: string;
  host: string;
  port?: number;
  transport?: CameraTransport;
};

export type CameraStreamOptions = {
  host: string;
  port?: number;
  controlPort?: number;
  transport?: CameraTransport;
  /** Request path for `mjpeg-http`. Defaults to "/". */
  path?: string;
};

export type PortScanOptions = {
  host: string;
  startPort?: number;
  endPort?: number;
  /** Connect timeout per port. Defaults to 400 ms. */
  timeoutMs?: number;
  /** Ports tried at once. Defaults to 128. */
  concurrency?: number;
};

export type PortScanResult = {
  host: string;
  openPorts: number[];
  scanned: number;
  cancelled: boolean;
  durationMs: number;
};

export type RecordingOptions = { width?: number; height?: number; fps?: number };
export type RecordingResult = { uri?: string };
export type CaptureFrameResult = { uri?: string; width?: number; height?: number };

export type MtkCommand =
  | 'capture'
  | 'mode-single'
  | 'mode-three-light'
  | 'mode-multi'
  | 'light-white'
  | 'light-polarized'
  | 'light-uv'
  | 'get-status'
  | 'get-capture-mode'
  | 'get-white-balance'
  | 'set-white-balance';

export type MtkStillsOptions = { host?: string; port?: number; startIndex?: number; maxImages?: number };
export type MtkStillsResult = {
  images: { uri: string; index: number | null; total: number | null; bytes: number }[];
};

/** A USB Video Class camera attached over USB OTG (transport F). */
export type UsbCameraInfo = {
  /** Pass this to `openUsbCameraAsync`. */
  name: string;
  vendorId: number;
  productId: number;
  productName?: string | null;
  manufacturerName?: string | null;
  hasPermission: boolean;
  /** Present once the camera is open (`openUsbCameraAsync` result). */
  formats?: UsbCameraFormat[];
};

export type UsbCameraFormat = {
  /** `mjpeg` is passed through; `yuyv` (YUY2) is converted to JPEG on the phone. */
  format: 'mjpeg' | 'yuyv';
  width: number;
  height: number;
  /** Frame rates the camera offers at this size, highest first. */
  fps: number[];
};

export type UsbCameraStreamOptions = {
  /** Defaults to MJPEG when the camera has it (less USB bandwidth, no conversion). */
  format?: 'mjpeg' | 'yuyv';
  /** The closest size the camera offers is used. Defaults to about 640x480. */
  width?: number;
  height?: number;
  /** The closest rate the camera offers is used. Defaults to the camera's default. */
  fps?: number;
};

export type FrameEvent = {
  /** JPEG, base64. Throttled to about 12 per second; the preview view gets every frame natively. */
  base64: string;
  timestamp: number;
  bytes: number;
  width?: number;
  height?: number;
};

/**
 * A message from the camera hardware.
 * `packetType`: 8 = UAV status, 4 = UAV button, 40004 = MRKV button (`first` 1 = capture),
 * 8150 = MTK command reply, 15002 = MTK button (`first` 1 = down, 0 = up).
 */
export type DeviceMessageEvent = {
  timestamp: number;
  sequence: number;
  packetType?: number;
  first: number;
  second: number;
  third: number;
  kind?: string;
  hex?: string;
  battery?: number;
  lightMode?: number;
  temperature?: number;
  mode?: number;
  count?: number;
  values?: number[];
};

export type DebugEvent = {
  timestamp: number;
  level: 'info' | 'warn' | 'error';
  code: string;
  message: string;
  details?: Record<string, string | number | boolean | null>;
};

export type CameraEvents = {
  onFrame(event: FrameEvent): void;
  onStatus(event: CameraStatus): void;
  onDebug(event: DebugEvent): void;
  onDeviceMessage(event: DeviceMessageEvent): void;
};
