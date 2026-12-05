import { requireNativeView } from 'expo';
import type { ComponentType } from 'react';
import type { ViewProps } from 'react-native';

export type RtspViewProps = ViewProps & {
  /** e.g. rtsp://user:pass@192.168.1.10:554/stream1. null stops playback. */
  url: string | null;
  /** Interleave RTP over the RTSP TCP connection (more reliable on Wi-Fi). Default true. */
  forceTcp?: boolean;
  onPlayerError?: (event: { nativeEvent: { message: string } }) => void;
};

const NativeRtspView: ComponentType<RtspViewProps> = requireNativeView('DeviceLink');

/**
 * Native RTSP video view. Video is decoded and drawn natively; frames never cross into JS.
 * Android: Media3 ExoPlayer. iOS: placeholder until a decoder (VLCKit / FFmpeg) is added.
 */
export function RtspView({ forceTcp = true, ...rest }: RtspViewProps) {
  return <NativeRtspView forceTcp={forceTcp} {...rest} />;
}
