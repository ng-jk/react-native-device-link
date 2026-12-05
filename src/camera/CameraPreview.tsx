import { requireNativeView } from 'expo';
import type { ComponentType } from 'react';
import { Platform, View, type ViewProps } from 'react-native';

/**
 * Live camera preview. Frames are decoded and drawn natively, so it stays smooth
 * even though JS only gets a throttled copy through onFrame.
 */
export const CameraPreview: ComponentType<ViewProps> =
  Platform.OS === 'android' ? requireNativeView('DeviceLinkCamera') : (props: ViewProps) => <View {...props} />;
