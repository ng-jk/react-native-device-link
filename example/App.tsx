import { StatusBar } from 'expo-status-bar';
import { useEffect, useRef, useState } from 'react';
import { Pressable, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import {
  CameraPreview,
  type CameraTransport,
  DeviceLinkCamera,
  EscPos,
  printRaw,
  requestAndroidPermissions,
  TcpSocket,
  UdpSocket,
  utf8Decode,
} from 'react-native-device-link';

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
              printRaw(host, new EscPos().init().align('center').bold().line('DEVICE LINK').bold(false).line('test receipt').qr('hello').feed(2).cut().build())
            )}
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
