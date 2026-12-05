import { TcpSocket } from '../transports/TcpSocket';
import type { Bytes } from '../types';
import { concatBytes, toBytes } from '../utils/bytes';

const ESC = 0x1b;
const GS = 0x1d;

/**
 * ESC/POS command builder for receipt printers (Epson, Star in ESC/POS mode, most generic
 * 58/80mm printers). Pure JavaScript: send the result over TCP 9100, BLE or USB.
 */
export class EscPos {
  private chunks: Uint8Array[] = [];

  /** Text encoder; the default maps characters to Latin-1 (code page 0/16) and others to '?'. */
  constructor(private encode: (text: string) => Uint8Array = latin1) {}

  init() {
    return this.push(ESC, 0x40);
  }

  text(text: string) {
    this.chunks.push(this.encode(text));
    return this;
  }

  line(text = '') {
    return this.text(`${text}\n`);
  }

  align(alignment: 'left' | 'center' | 'right') {
    return this.push(ESC, 0x61, { left: 0, center: 1, right: 2 }[alignment]);
  }

  bold(on = true) {
    return this.push(ESC, 0x45, on ? 1 : 0);
  }

  underline(on = true) {
    return this.push(ESC, 0x2d, on ? 1 : 0);
  }

  /** Character size multiplier, 1-8 for width and height. */
  size(width = 1, height = width) {
    const w = Math.min(8, Math.max(1, width)) - 1;
    const h = Math.min(8, Math.max(1, height)) - 1;
    return this.push(GS, 0x21, (w << 4) | h);
  }

  feed(lines = 1) {
    return this.push(ESC, 0x64, Math.min(255, lines));
  }

  cut(partial = false) {
    return this.push(GS, 0x56, partial ? 0x42 : 0x41, 0);
  }

  /** QR code (model 2). moduleSize 1-16. */
  qr(data: string, moduleSize = 6) {
    const bytes = toBytes(data);
    const len = bytes.length + 3;
    this.push(GS, 0x28, 0x6b, 4, 0, 0x31, 0x41, 0x32, 0x00);
    this.push(GS, 0x28, 0x6b, 3, 0, 0x31, 0x43, Math.min(16, Math.max(1, moduleSize)));
    this.push(GS, 0x28, 0x6b, 3, 0, 0x31, 0x45, 0x31);
    this.push(GS, 0x28, 0x6b, len & 0xff, len >> 8, 0x31, 0x50, 0x30);
    this.chunks.push(bytes);
    return this.push(GS, 0x28, 0x6b, 3, 0, 0x31, 0x51, 0x30);
  }

  openCashDrawer() {
    return this.push(ESC, 0x70, 0, 25, 250);
  }

  raw(data: Bytes) {
    this.chunks.push(toBytes(data));
    return this;
  }

  build(): Uint8Array {
    return concatBytes(...this.chunks);
  }

  private push(...bytes: number[]) {
    this.chunks.push(Uint8Array.from(bytes));
    return this;
  }
}

function latin1(text: string): Uint8Array {
  return Uint8Array.from(text, (ch) => {
    const code = ch.charCodeAt(0);
    return code < 256 ? code : 0x3f;
  });
}

/** Sends raw bytes to a network printer (RAW / JetDirect / AppSocket, port 9100). */
export async function printRaw(
  host: string,
  data: Bytes,
  options: { port?: number; timeoutMs?: number } = {}
): Promise<void> {
  const socket = await TcpSocket.connect(host, options.port ?? 9100, { timeoutMs: options.timeoutMs });
  try {
    await socket.write(data);
  } finally {
    socket.close();
  }
}
