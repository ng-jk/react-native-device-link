import { PermissionsAndroid, Platform, type Permission } from 'react-native';

export type DeviceLinkFeature = 'ble' | 'wifi';

/**
 * Android runtime permissions (no native code needed). iOS asks on first use:
 * Local Network when the first socket/browse starts, Bluetooth when BLE is first used.
 */
export async function requestAndroidPermissions(
  features: DeviceLinkFeature[] = ['ble', 'wifi']
): Promise<boolean> {
  if (Platform.OS !== 'android') return true;
  const api = typeof Platform.Version === 'number' ? Platform.Version : parseInt(String(Platform.Version), 10);
  const P = PermissionsAndroid.PERMISSIONS;
  const wanted = new Set<Permission>();
  if (features.includes('ble')) {
    if (api >= 31) {
      wanted.add(P.BLUETOOTH_SCAN);
      wanted.add(P.BLUETOOTH_CONNECT);
    } else {
      wanted.add(P.ACCESS_FINE_LOCATION);
    }
  }
  if (features.includes('wifi')) {
    wanted.add(api >= 33 ? P.NEARBY_WIFI_DEVICES : P.ACCESS_FINE_LOCATION);
  }
  if (wanted.size === 0) return true;
  const result = await PermissionsAndroid.requestMultiple([...wanted]);
  return Object.values(result).every((r) => r === PermissionsAndroid.RESULTS.GRANTED);
}
