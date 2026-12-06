#!/usr/bin/env node
// Mock devices for testing react-native-device-link without hardware.
// Run on the Mac:   node tools/mock-devices.mjs
// From the Android emulator the Mac is 10.0.2.2. For the MRKV button (the camera
// connects *to* the phone on 40004) also run:   adb forward tcp:40004 tcp:40004
//
// Ports:
//   UDP 8800         A  UAV reliable UDP (JPEG fragments, status + button messages)
//   TCP 15006        B  RTL handshake + light commands      (video on HTTP 8196)
//   HTTP 8196        B/C/MJPEG  multipart MJPEG stream
//   TCP 8150         C  MTK 9-byte commands and replies
//   TCP 15002        C  MTK hardware button ("1" / "0")
//   HTTP 18196       C  MTK stills (GET /HOT/<n>, headers Index / Total)
//   TCP 40006/40005  D  MRKV model query and MJPEG block stream
//   TCP 7000 / UDP 7001 echo, TCP 9100 receipt printer

import dgram from 'node:dgram';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const frameDir = path.join(here, 'frames');
const frames = fs
  .readdirSync(frameDir)
  .filter((f) => f.endsWith('.jpg'))
  .sort()
  .map((f) => fs.readFileSync(path.join(frameDir, f)));
if (!frames.length) throw new Error('No frames: run `swift tools/make-frames.swift tools/frames 30` first');

const FPS = 10;
const hex = (buf) => [...buf].map((b) => b.toString(16).padStart(2, '0').toUpperCase()).join(' ');
const log = (tag, ...args) => console.log(new Date().toISOString().slice(11, 23), tag.padEnd(6), ...args);
let frameIndex = 0;
setInterval(() => (frameIndex = (frameIndex + 1) % frames.length), 1000 / FPS);
const currentFrame = () => frames[frameIndex];

// ---------------------------------------------------------------- A: UAV UDP 8800
{
  const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
  let client = null;
  let seq = 0n;
  let ctlSeq = 1;
  let lastCommandSeq = 0;
  let stats = { keepalives: 0, fragAcks: 0, ctlAcks: 0 };

  sock.on('message', (msg, rinfo) => {
    if (!client || client.address !== rinfo.address || client.port !== rinfo.port) {
      client = { address: rinfo.address, port: rinfo.port };
      log('UAV', `client ${rinfo.address}:${rinfo.port}`);
    }
    if (msg[0] !== 0xef) return log('UAV', 'unknown packet', hex(msg.subarray(0, 16)));
    const type = msg[1];
    if (type === 0x00) stats.keepalives++;
    else if (type === 0x02) {
      stats.fragAcks++;
      const commandSeq = msg.readInt32LE(12);
      if (commandSeq && commandSeq !== lastCommandSeq) {
        lastCommandSeq = commandSeq;
        log('UAV', `LIGHT command seq=${commandSeq} payload=${hex(msg.subarray(16, 24))}`);
      }
    } else if (type === 0x08 || type === 0x04) {
      stats.ctlAcks++;
      log('UAV', `control ACK type=${type} seq=${msg.readUInt32LE(4)}`);
    }
  });

  // Frames: 56-byte header + up to 1024 bytes of JPEG per fragment.
  setInterval(() => {
    if (!client) return;
    const jpeg = currentFrame();
    const count = Math.ceil(jpeg.length / 1024);
    seq++;
    for (let i = 0; i < count; i++) {
      const payload = jpeg.subarray(i * 1024, Math.min(jpeg.length, (i + 1) * 1024));
      const pkt = Buffer.alloc(56 + payload.length);
      pkt[0] = 0x93;
      pkt[1] = 1;
      pkt.writeUInt16LE(pkt.length, 2);
      pkt.writeBigInt64LE(seq, 8);
      pkt.writeInt32LE(i, 32);
      pkt.writeInt32LE(count, 36);
      pkt.writeInt32LE(jpeg.length, 40);
      pkt.writeUInt16LE(640, 44);
      pkt.writeUInt16LE(360, 46);
      pkt[48] = 50;
      payload.copy(pkt, 56);
      sock.send(pkt, client.port, client.address);
    }
  }, 1000 / FPS);

  const control = (type, payload) => {
    if (!client) return;
    const pkt = Buffer.alloc(12 + payload.length);
    pkt[0] = 0x93;
    pkt[1] = type;
    pkt.writeUInt16LE(pkt.length, 2);
    pkt.writeUInt32LE(ctlSeq++, 4);
    pkt.writeUInt16LE(payload.length, 8);
    Buffer.from(payload).copy(pkt, 12);
    sock.send(pkt, client.port, client.address);
    log('UAV', `sent control type=${type} payload=${hex(Buffer.from(payload))}`);
  };
  setInterval(() => control(8, [80, 0, 0]), 5000); // battery 80 %
  setInterval(() => control(4, [1]), 9000); // hardware button
  setInterval(() => {
    if (client) log('UAV', `keepalives=${stats.keepalives} fragAcks=${stats.fragAcks} ctlAcks=${stats.ctlAcks}`);
  }, 10000);

  sock.bind(8800, () => log('UAV', 'listening on UDP 8800'));
}

// ---------------------------------------------------------------- HTTP MJPEG 8196
http
  .createServer((req, res) => {
    log('MJPEG', `${req.method} ${req.url} from ${req.socket.remoteAddress}`);
    res.writeHead(200, { 'Content-Type': 'multipart/x-mixed-replace; boundary=frame', 'Cache-Control': 'no-cache' });
    const timer = setInterval(() => {
      const jpeg = currentFrame();
      res.write(`--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.length}\r\n\r\n`);
      res.write(jpeg);
      res.write('\r\n');
    }, 1000 / FPS);
    req.on('close', () => clearInterval(timer));
  })
  .listen(8196, () => log('MJPEG', 'listening on HTTP 8196'));

// ---------------------------------------------------------------- B: RTL control 15006
net
  .createServer((s) => {
    log('RTL', `client ${s.remoteAddress}`);
    s.write('hot!@#$%^');
    s.on('data', (d) => log('RTL', `received "${d.toString('ascii')}"`));
    s.on('error', () => {});
  })
  .listen(15006, () => log('RTL', 'listening on TCP 15006'));

// ---------------------------------------------------------------- C: MTK 8150 / 15002 / 18196
const mtkChecksum = (b) => (((b.slice(0, 8).reduce((a, x) => a + x, 0) * 2 + 168) * 88 - 44) & 0xff);
const mtkReply = (bytes) => Buffer.from([...bytes, mtkChecksum(bytes)]);
net
  .createServer((s) => {
    log('MTK', `command client ${s.remoteAddress}`);
    let buf = Buffer.alloc(0);
    s.on('data', (d) => {
      buf = Buffer.concat([buf, d]);
      while (buf.length >= 9) {
        const pkt = buf.subarray(0, 9);
        buf = buf.subarray(9);
        const ok = pkt[8] === mtkChecksum([...pkt]) ? 'checksum ok' : `checksum ${pkt[8].toString(16)} != ${mtkChecksum([...pkt]).toString(16)}`;
        log('MTK', `command ${hex(pkt)} (${ok})`);
        if (pkt[0] === 0xbb && pkt[1] === 0x22 && pkt[2] === 0x06) s.write(mtkReply([0xaa, 0x55, 0x06, 0x00, 77, 1, 36, 0xff]));
        if (pkt[0] === 0xaa && pkt[1] === 0x77) s.write(Buffer.from([0xbb, 0x77, 0x01, 0x03, 0xff, 0xff, 0xff, 0xff, 0xff]));
        if (pkt[0] === 0xaa && pkt[1] === 0x99 && pkt[2] === 0x60) s.write(Buffer.from([0xbb, 0x99, 0x60, 0x10, 0x20, 0xff, 0xff, 0x30, 0xff]));
      }
    });
    s.on('error', () => {});
  })
  .listen(8150, () => log('MTK', 'listening on TCP 8150'));

net
  .createServer((s) => {
    log('MTK', `button client ${s.remoteAddress}`);
    const timer = setInterval(() => {
      s.write('1');
      setTimeout(() => s.writable && s.write('0'), 300);
      log('MTK', 'button press sent');
    }, 8000);
    s.on('close', () => clearInterval(timer));
    s.on('error', () => {});
  })
  .listen(15002, () => log('MTK', 'listening on TCP 15002'));

http
  .createServer((req, res) => {
    const m = /^\/HOT\/(\d+)/.exec(req.url ?? '');
    if (!m) return res.writeHead(404).end();
    const n = Number(m[1]);
    const total = 3;
    if (n < 1 || n > total) return res.writeHead(404).end();
    log('MTK', `still ${n}/${total}`);
    res.writeHead(200, { 'Content-Type': 'image/jpeg', Index: String(n), Total: String(total) });
    res.end(frames[(n * 7) % frames.length]);
  })
  .listen(18196, () => log('MTK', 'listening on HTTP 18196'));

// ---------------------------------------------------------------- D: MRKV 40006 / 40005 / button 40004
net
  .createServer((s) => {
    s.once('data', (d) => {
      log('MRKV', `model query ${hex(d.subarray(0, 8))}…`);
      const reply = Buffer.alloc(60);
      reply.writeUInt16LE(0x000a, 0);
      reply.write('XM682J-MOCK', 4, 'ascii');
      s.end(reply);
    });
    s.on('error', () => {});
  })
  .listen(40006, () => log('MRKV', 'listening on TCP 40006'));

net
  .createServer((s) => {
    s.once('data', (d) => {
      log('MRKV', `start stream ${hex(d)}`);
      const timer = setInterval(() => {
        const jpeg = currentFrame();
        for (let off = 0, first = true; off < jpeg.length; off += 4084, first = false) {
          const chunk = jpeg.subarray(off, Math.min(jpeg.length, off + 4084));
          const block = Buffer.alloc(4096);
          block.writeInt32LE(jpeg.length, 4);
          block.writeUInt16LE(chunk.length, 8);
          block.writeUInt16LE(first ? 1 : 0, 10);
          chunk.copy(block, 12);
          if (!s.write(block)) break;
        }
      }, 1000 / FPS);
      s.on('close', () => clearInterval(timer));
    });
    s.on('error', () => {});
  })
  .listen(40005, () => log('MRKV', 'listening on TCP 40005'));

setInterval(() => {
  // The camera connects to the phone. Needs: adb forward tcp:40004 tcp:40004
  const c = net.connect(40004, '127.0.0.1', () => {
    const msg = Buffer.alloc(10);
    msg.writeUInt16LE(1, 8);
    c.end(msg);
    log('MRKV', 'button message sent to phone');
  });
  c.on('error', () => {});
}, 10000);

// ---------------------------------------------------------------- discovery: SSDP responder (UDP 1900)
// mDNS is advertised by macOS itself; run alongside:
//   dns-sd -R "DeviceLink Mock Printer" _pdl-datastream._tcp local 9100
//   dns-sd -R "DeviceLink Mock Camera" _http._tcp local 8196 path=/
{
  const ssdp = dgram.createSocket({ type: 'udp4', reuseAddr: true });
  ssdp.on('message', (msg, rinfo) => {
    const text = msg.toString('latin1');
    if (!text.startsWith('M-SEARCH')) return;
    const st = /^ST:\s*(.+)$/im.exec(text)?.[1]?.trim() ?? 'ssdp:all';
    const reply = [
      'HTTP/1.1 200 OK',
      'CACHE-CONTROL: max-age=1800',
      `ST: ${st === 'ssdp:all' ? 'urn:schemas-upnp-org:device:Basic:1' : st}`,
      'USN: uuid:devicelink-mock-camera::urn:schemas-upnp-org:device:Basic:1',
      'SERVER: DeviceLinkMock/1.0 UPnP/1.0',
      'LOCATION: http://0.0.0.0:8196/',
      'EXT:',
      '',
      '',
    ].join('\r\n');
    ssdp.send(reply, rinfo.port, rinfo.address);
    log('SSDP', `M-SEARCH from ${rinfo.address}:${rinfo.port} st=${st}`);
  });
  ssdp.bind(1900, () => {
    try {
      ssdp.addMembership('239.255.255.250');
    } catch (e) {
      log('SSDP', `multicast join failed: ${e.message}`);
    }
    log('SSDP', 'listening on UDP 1900');
  });
}

// ---------------------------------------------------------------- generic: echo + printer
net.createServer((s) => s.pipe(s)).listen(7000, () => log('ECHO', 'TCP echo on 7000'));
{
  const u = dgram.createSocket('udp4');
  u.on('message', (m, r) => u.send(Buffer.from(`echo:${m}`), r.port, r.address));
  u.bind(7001, () => log('ECHO', 'UDP echo on 7001'));
}
net
  .createServer((s) => {
    const chunks = [];
    s.on('data', (d) => chunks.push(d));
    s.on('end', () => {
      const all = Buffer.concat(chunks);
      const text = all.toString('latin1').replace(/[^\x20-\x7e\n]/g, '·');
      log('PRINT', `${all.length} bytes, starts ${hex(all.subarray(0, 4))}, ends ${hex(all.subarray(-4))}\n${text}`);
    });
    s.on('error', () => {});
  })
  .listen(9100, () => log('PRINT', 'ESC/POS printer on TCP 9100'));
