// Expo config plugin: adds the Info.plist keys, iOS entitlements and Android
// manifest flags the native transports need. Usage in app.json:
//   "plugins": [["react-native-device-link", { "multicast": true, "hotspot": true }]]
const {
  withInfoPlist,
  withEntitlementsPlist,
  withAndroidManifest,
  createRunOncePlugin,
} = require('@expo/config-plugins');
const pkg = require('./package.json');

const DEFAULT_BONJOUR_SERVICES = [
  '_ipp._tcp',
  '_ipps._tcp',
  '_pdl-datastream._tcp',
  '_printer._tcp',
  '_rtsp._tcp',
  '_http._tcp',
  '_ptp._tcp',
];

function withDeviceLink(config, props = {}) {
  const {
    bonjourServices = DEFAULT_BONJOUR_SERVICES,
    localNetworkUsage = 'This app connects to printers and cameras on your local network.',
    bluetoothUsage = 'This app connects to printers and cameras over Bluetooth.',
    // iOS: UDP broadcast/multicast (SSDP, WS-Discovery, raw UDP discovery).
    // Needs Apple's approval: https://developer.apple.com/contact/request/networking-multicast
    multicast = false,
    // iOS: joining a device's own Wi-Fi hotspot (NEHotspotConfiguration).
    hotspot = false,
    // Android: allow plain HTTP to local devices (ONVIF, IPP, camera HTTP APIs).
    cleartextTraffic = true,
  } = props;

  config = withInfoPlist(config, (c) => {
    const plist = c.modResults;
    plist.NSLocalNetworkUsageDescription ??= localNetworkUsage;
    plist.NSBluetoothAlwaysUsageDescription ??= bluetoothUsage;
    const existing = Array.isArray(plist.NSBonjourServices) ? plist.NSBonjourServices : [];
    plist.NSBonjourServices = [...new Set([...existing, ...bonjourServices])];
    return c;
  });

  config = withEntitlementsPlist(config, (c) => {
    if (multicast) c.modResults['com.apple.developer.networking.multicast'] = true;
    if (hotspot) c.modResults['com.apple.developer.networking.HotspotConfiguration'] = true;
    return c;
  });

  config = withAndroidManifest(config, (c) => {
    const app = c.modResults.manifest.application?.[0];
    if (app && cleartextTraffic) app.$['android:usesCleartextTraffic'] = 'true';
    return c;
  });

  return config;
}

module.exports = createRunOncePlugin(withDeviceLink, pkg.name, pkg.version);
