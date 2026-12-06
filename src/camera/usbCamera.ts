import { Platform } from 'react-native';

import DeviceLinkCamera, { getCameraModule } from './CameraModule';
import type { CameraStatus, CaptureFrameResult, UsbCameraInfo, UsbCameraStreamOptions } from './types';

/**
 * USB Video Class (UVC) cameras over USB OTG: transport F.
 *
 * Android only. iOS has no API for USB cameras on iPhone; iPadOS 17+ has one
 * (AVFoundation external cameras), which this library does not use yet.
 * Frames go to the same `onFrame` event and `<CameraPreview>` as the Wi-Fi cameras.
 */
export const UsbCamera = {
  isSupported: Platform.OS === 'android' && DeviceLinkCamera != null,

  /** Attached UVC cameras. Empty where USB cameras are not supported. */
  list(): Promise<UsbCameraInfo[]> {
    return UsbCamera.isSupported ? getCameraModule().listUsbCamerasAsync() : Promise.resolve([]);
  },

  /** Shows the USB permission dialog if needed, opens the camera and resolves with its formats. */
  open(name: string): Promise<UsbCameraInfo> {
    return getCameraModule().openUsbCameraAsync(name);
  },

  startStream(options?: UsbCameraStreamOptions): Promise<CameraStatus> {
    return getCameraModule().startUsbStreamAsync(options);
  },

  stopStream(): Promise<CameraStatus> {
    return getCameraModule().stopStreamAsync();
  },

  /** Saves the latest frame as a JPEG in the app cache. */
  snapshot(): Promise<CaptureFrameResult> {
    return getCameraModule().captureLatestFrameAsync();
  },

  /** Stops streaming and releases the camera. */
  close(): Promise<CameraStatus> {
    return getCameraModule().disconnectAsync();
  },
};
