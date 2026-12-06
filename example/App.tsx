import { StatusBar } from 'expo-status-bar';
import { useEffect, useRef, useState } from 'react';
import { Pressable, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import {
  Ble,
  CameraPreview,
  discoverServices,
  joinWifi,
  releaseWifi,
  ssdpSearch,
  Usb,
  type CameraTransport,
  DeviceLinkCamera,
  EscPos,
  printRaw,
  requestAndroidPermissions,
  TcpSocket,
  UdpSocket,
  UsbCamera,
  utf8Decode,
} from 'react-native-device-link';

// ESP32 test device (tools/esp32-testdevice): its own Wi-Fi AP, a BLE printer and a USB device.
const ESP_SSID = 'DeviceLink-Cam';
const ESP_PASS = 'devicelink';
const ESP_HOST = '192.168.4.1';
const BLE_NAME = 'DeviceLink-Printer';
const BLE_SERVICE = '18f0';
const BLE_WRITE = '2af1';
const BLE_NOTIFY = '2af0';

const receipt = () =>
  new EscPos().init().align('center').bold().line('DEVICE LINK').bold(false).line('test receipt').qr('hello').feed(2).cut().build();

const withTimeout = <T,>(p: Promise<T>, ms: number, what: string) =>
  Promise.race([p, new Promise<T>((_, rej) => setTimeout(() => rej(new Error(`${what} timed out`)), ms))]);

// 10.0.2.2 is the Mac itself as seen from the Android emulator (where the mock camera runs).
const DEFAULT_HOST = '10.0.2.2';

const TRANSPORTS: { id: CameraTransport; label: string; port: number }[] = [
  { id: 'uav-udp', label: 'A · UAV UDP', port: 8800 },
  { id: 'rtl-http', label: 'B · RTL', port: 8196 },
  { id: 'mtk-http', label: 'C · MTK', port: 8196 },
  { id: 'mrkv-tcp', label: 'D · MRKV', port: 40005 },
  { id: 'mjpeg-http', label: 'MJPEG', port: 8196 },
];

export default function App() {
  const [host, setHost] = useState(DEFAULT_HOST);
  const [transport, setTransport] = useState<CameraTransport>('uav-udp');
  const [status, setStatus] = useState('idle');
  const [frames, setFrames] = useState(0);
  const [usbCam, setUsbCam] = useState<string | null>(null);
  const [log, setLog] = useState<string[]>([]);
  const frameCount = useRef(0);

  const add = (line: string) => setLog((l) => [`${new Date().toLocaleTimeString()} ${line}`, ...l].slice(0, 60));

  useEffect(() => {
    if (!DeviceLinkCamera) return;
    const subs = [
      DeviceLinkCamera.addListener('onStatus', (s) => setStatus(`${s.state}${s.message ? ` · ${s.message}` : ''}`)),
      DeviceLinkCamera.addListener('onFrame', () => setFrames(++frameCount.current)),
      DeviceLinkCamera.addListener('onDeviceMessage', (m) =>
        add(`MSG type=${m.packetType} kind=${m.kind ?? '-'} first=${m.first} ${m.hex ?? ''}`)
      ),
      DeviceLinkCamera.addListener('onDebug', (d) => {
        if (d.level !== 'info') add(`${d.level.toUpperCase()} ${d.code}: ${d.message}`);
      }),
    ];
    return () => subs.forEach((s) => s.remove());
  }, []);

  const run = (label: string, fn: () => Promise<unknown>) => async () => {
    try {
      const result = await fn();
      add(`${label} ✓ ${result === undefined ? '' : JSON.stringify(result).slice(0, 160)}`);
    } catch (e) {
      add(`${label} ✗ ${(e as Error).message}`);
    }
  };

  const cam = () => {
    if (!DeviceLinkCamera) throw new Error('Camera module not available');
    return DeviceLinkCamera;
  };
  const port = TRANSPORTS.find((t) => t.id === transport)!.port;

  return (
    <View style={styles.root}>
      <StatusBar style="light" />
      <CameraPreview style={styles.preview} />
      <Text style={styles.status}>
        {status} · frames to JS: {frames}
      </Text>
      <ScrollView style={styles.panel} contentContainerStyle={{ paddingBottom: 40 }}>
        <TextInput style={styles.input} value={host} onChangeText={setHost} autoCapitalize="none" />
        <Row>
          {TRANSPORTS.map((t) => (
            <Btn key={t.id} label={t.label} active={t.id === transport} onPress={() => setTransport(t.id)} />
          ))}
        </Row>
        <Row>
          <Btn label="Permissions" onPress={run('permissions', () => requestAndroidPermissions())} />
          <Btn label="Wi-Fi info" onPress={run('wifi', () => cam().getActiveWifiAsync())} />
          <Btn label="Connect" onPress={run('connect', () => cam().connectAsync({ host, transport }))} />
        </Row>
        <Row>
          <Btn label="Start stream" onPress={run('start', () => cam().startStreamAsync({ host, port, transport }))} />
          <Btn label="Stop" onPress={run('stop', () => cam().stopStreamAsync())} />
          <Btn label="Snapshot" onPress={run('snapshot', () => cam().captureLatestFrameAsync())} />
        </Row>
        <Row>
          <Btn label="Light 1" onPress={run('light 1', () => cam().sendCommandAsync(1))} />
          <Btn label="Light 2" onPress={run('light 2', () => cam().sendCommandAsync(2))} />
          <Btn label="Light 3" onPress={run('light 3', () => cam().sendCommandAsync(3))} />
        </Row>
        <Row>
          <Btn label="Record" onPress={run('record', () => cam().startRecordingAsync({ fps: 15 }))} />
          <Btn label="Stop rec" onPress={run('stop rec', () => cam().stopRecordingAsync())} />
          <Btn label="Scan 1-20000" onPress={run('scan', () => cam().scanPortsAsync({ host, startPort: 1, endPort: 20000 }))} />
        </Row>
        <Text style={styles.h}>MTK (transport C)</Text>
        <Row>
          <Btn label="Status" onPress={run('mtk status', () => cam().sendMtkCommandAsync('get-status'))} />
          <Btn label="Capture" onPress={run('mtk capture', () => cam().sendMtkCommandAsync('capture'))} />
          <Btn label="Multi ×3" onPress={run('mtk multi', () => cam().sendMtkCommandAsync('mode-multi', 3))} />
          <Btn label="Stills" onPress={run('mtk stills', () => cam().downloadMtkStillsAsync({ host }))} />
        </Row>
        <Text style={styles.h}>USB camera (UVC, transport F){UsbCamera.isSupported ? '' : ' · Android only'}</Text>
        <Row>
          <Btn
            label="List USB cams"
            onPress={run('usb cams', async () => {
              const cams = await UsbCamera.list();
              setUsbCam(cams[0]?.name ?? null);
              return cams.map((c) => `${c.name} ${c.productName ?? ''} ${c.vendorId.toString(16)}:${c.productId.toString(16)}`);
            })}
          />
          <Btn
            label="Open"
            onPress={run('usb open', async () => {
              const name = usbCam ?? (await UsbCamera.list())[0]?.name;
              if (!name) throw new Error('No USB camera attached');
              setUsbCam(name);
              const info = await UsbCamera.open(name);
              return (info.formats ?? []).map((f) => `${f.format} ${f.width}x${f.height}@${f.fps[0] ?? '?'}`);
            })}
          />
          <Btn label="Stream 640×480" onPress={run('usb stream', () => UsbCamera.startStream({ width: 640, height: 480 }))} />
          <Btn label="Stream 1280×720" onPress={run('usb stream', () => UsbCamera.startStream({ width: 1280, height: 720 }))} />
          <Btn label="YUYV" onPress={run('usb yuyv', () => UsbCamera.startStream({ format: 'yuyv', width: 640, height: 480 }))} />
        </Row>
        <Row>
          <Btn label="Stop" onPress={run('usb stop', () => UsbCamera.stopStream())} />
          <Btn label="Snapshot" onPress={run('usb snapshot', () => UsbCamera.snapshot())} />
          <Btn label="Close" onPress={run('usb close', () => UsbCamera.close())} />
        </Row>
        <Text style={styles.h}>Generic transports</Text>
        <Row>
          <Btn
            label="TCP echo :7000"
            onPress={run('tcp', async () => {
              const s = await TcpSocket.connect(host, 7000);
              const reply = s.read({ until: (b) => b.includes(0x0a) });
              await s.write('hello device-link\n');
              const text = utf8Decode(await reply);
              s.close();
              return text.trim();
            })}
          />
          <Btn
            label="UDP echo :7001"
            onPress={run('udp', async () => {
              const s = await UdpSocket.bind();
              const got = new Promise<string>((res, rej) => {
                const t = setTimeout(() => rej(new Error('no UDP reply')), 3000);
                s.onMessage((m) => {
                  clearTimeout(t);
                  res(utf8Decode(m.data));
                });
              });
              await s.send('ping', host, 7001);
              const text = await got;
              s.close();
              return text;
            })}
          />
          <Btn
            label="Print :9100"
            onPress={run('print', () =>
              printRaw(host, receipt())
            )}
          />
        </Row>
        <Text style={styles.h}>Discovery</Text>
        <Row>
          <Btn label="mDNS printers" onPress={run('mdns printers', () => discoverServices('_pdl-datastream._tcp', 4000))} />
          <Btn label="mDNS http" onPress={run('mdns http', () => discoverServices('_http._tcp', 4000))} />
          <Btn
            label="SSDP"
            onPress={run('ssdp', async () => (await ssdpSearch({ timeoutMs: 3000 })).map((r) => `${r.host} ${r.server ?? ''} ${r.st ?? ''}`))}
          />
        </Row>
        <Text style={styles.h}>Bluetooth LE (ESP32 printer)</Text>
        <Row>
          <Btn
            label="BLE scan"
            onPress={run('ble scan', async () => {
              const seen = new Map<string, string>();
              const stop = Ble.startScan((d) => seen.set(d.id, `${d.name ?? '?'} ${d.rssi}`));
              await new Promise((r) => setTimeout(r, 5000));
              stop();
              return [...seen.values()].sort((a, b) => Number(b.startsWith(BLE_NAME)) - Number(a.startsWith(BLE_NAME))).slice(0, 8);
            })}
          />
          <Btn
            label="BLE print"
            onPress={run('ble print', async () => {
              const device = await withTimeout(
                new Promise<string>((res) => {
                  const stop = Ble.startScan((d) => {
                    if (d.name === BLE_NAME) {
                      stop();
                      res(d.id);
                    }
                  });
                }),
                10000,
                'BLE scan'
              );
              const conn = await Ble.connect(device);
              try {
                const reply = new Promise<string>((res) => {
                  void conn.subscribe(BLE_SERVICE, BLE_NOTIFY, (d) => res(utf8Decode(d)));
                });
                await new Promise((r) => setTimeout(r, 300));
                await conn.write(BLE_SERVICE, BLE_WRITE, receipt(), { withResponse: true });
                return `mtu=${conn.mtu} printer says: ${await withTimeout(reply, 5000, 'BLE reply')}`;
              } finally {
                conn.disconnect();
              }
            })}
          />
        </Row>
        <Text style={styles.h}>Camera Wi-Fi (ESP32 hotspot)</Text>
        <Row>
          <Btn
            label="Join ESP32 Wi-Fi"
            onPress={run('join wifi', async () => {
              await joinWifi(ESP_SSID, ESP_PASS);
              setHost(ESP_HOST);
              setTransport('mjpeg-http');
              return `joined ${ESP_SSID}, host set to ${ESP_HOST}`;
            })}
          />
          <Btn label="Release Wi-Fi" onPress={run('release wifi', async () => releaseWifi())} />
        </Row>
        <Text style={styles.h}>USB (OTG)</Text>
        <Row>
          <Btn label="USB list" onPress={run('usb list', async () => Usb.list())} />
          <Btn
            label="USB print"
            onPress={run('usb print', async () => {
              const dev = Usb.list()[0];
              if (!dev) throw new Error('no USB device');
              if (!(await Usb.requestPermission(dev.name))) throw new Error('permission denied');
              const conn = await Usb.open(dev.name);
              try {
                const reply = new Promise<string>((res) => conn.onData((d) => res(utf8Decode(d))));
                await conn.write(receipt());
                return `${dev.productName ?? dev.name} says: ${await withTimeout(reply, 3000, 'USB reply')}`;
              } finally {
                conn.close();
              }
            })}
          />
        </Row>
        {log.map((l, i) => (
          <Text key={i} style={styles.log}>
            {l}
          </Text>
        ))}
      </ScrollView>
    </View>
  );
}

function Row({ children }: { children: React.ReactNode }) {
  return <View style={styles.row}>{children}</View>;
}

function Btn({ label, onPress, active }: { label: string; onPress: () => void; active?: boolean }) {
  return (
    <Pressable onPress={onPress} style={[styles.btn, active && styles.btnActive]}>
      <Text style={styles.btnText}>{label}</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: '#111', paddingTop: 40 },
  preview: { width: '100%', aspectRatio: 16 / 9, backgroundColor: '#000' },
  status: { color: '#9cf', padding: 8, fontSize: 12 },
  panel: { flex: 1, paddingHorizontal: 8 },
  input: { backgroundColor: '#222', color: '#fff', padding: 8, borderRadius: 6, marginBottom: 6 },
  row: { flexDirection: 'row', flexWrap: 'wrap', gap: 6, marginBottom: 6 },
  btn: { backgroundColor: '#333', paddingVertical: 8, paddingHorizontal: 10, borderRadius: 6 },
  btnActive: { backgroundColor: '#2a6' },
  btnText: { color: '#fff', fontSize: 12 },
  h: { color: '#aaa', marginTop: 8, marginBottom: 4, fontSize: 12, fontWeight: '600' },
  log: { color: '#ccc', fontSize: 11, fontFamily: 'monospace' },
});
