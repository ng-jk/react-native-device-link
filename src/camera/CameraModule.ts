import { NativeModule, requireOptionalNativeModule } from 'expo';

import type {
  ActiveWifiInfo,
  CameraConnectOptions,
  CameraEvents,
  CameraStatus,
  CameraStreamOptions,
  CaptureFrameResult,
  MtkCommand,
  MtkStillsOptions,
  MtkStillsResult,
  PortScanOptions,
  PortScanResult,
  RecordingOptions,
  RecordingResult,
} from './types';

declare class DeviceLinkCameraNative extends NativeModule<CameraEvents> {
  connectAsync(options: CameraConnectOptions): Promise<CameraStatus>;
  startStreamAsync(options: CameraStreamOptions): Promise<CameraStatus>;
  stopStreamAsync(): Promise<CameraStatus>;
  disconnectAsync(): Promise<CameraStatus>;
  getStatusAsync(): Promise<CameraStatus>;
  getActiveWifiAsync(): Promise<ActiveWifiInfo>;
  /** Lights: 1 = white, 2 = off/polarized (device dependent), 3 = UV. */
  sendCommandAsync(command: number, channel?: number): Promise<void>;
  captureLatestFrameAsync(): Promise<CaptureFrameResult>;
  startRecordingAsync(options: RecordingOptions): Promise<RecordingResult>;
  stopRecordingAsync(): Promise<RecordingResult>;
  scanPortsAsync(options: PortScanOptions): Promise<PortScanResult>;
  /** MTK (transport C) only. Resolves with the bytes sent, as hex. */
  sendMtkCommandAsync(name: MtkCommand, value?: number | null): Promise<string>;
  downloadMtkStillsAsync(options: MtkStillsOptions): Promise<MtkStillsResult>;
}

/** Null where the camera module is not available yet (currently iOS). */
const DeviceLinkCamera = requireOptionalNativeModule<DeviceLinkCameraNative>('DeviceLinkCamera');

export function getCameraModule(): DeviceLinkCameraNative {
  if (!DeviceLinkCamera) throw new Error('The DeviceLink camera module is not available on this platform yet');
  return DeviceLinkCamera;
}

export default DeviceLinkCamera;
