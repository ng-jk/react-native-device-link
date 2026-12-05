import Native from './DeviceLinkModule';

/**
 * Joins a device's own Wi-Fi access point (e.g. a camera's hotspot) and, on Android,
 * routes this app's traffic through it even though it has no internet.
 * Android 10+ shows a system dialog; iOS needs the Hotspot Configuration entitlement.
 * While joined on Android, the Metro dev server is unreachable: call releaseWifi() when done.
 */
export function joinWifi(ssid: string, password?: string): Promise<void> {
  return Native.wifiJoin(ssid, password ?? null);
}

export function releaseWifi(): void {
  Native.wifiRelease();
}

/** Android only: called if the joined network goes away. */
export function onWifiLost(listener: (ssid: string) => void): () => void {
  const sub = Native.addListener('onWifiLost', (e) => listener(e.ssid));
  return () => sub.remove();
}
