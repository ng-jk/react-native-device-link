import type { Bytes } from '../types';

const CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
const LOOKUP = new Uint8Array(256);
for (let i = 0; i < CHARS.length; i++) LOOKUP[CHARS.charCodeAt(i)] = i;

/** Byte at `i`, or 0 past the end (keeps strict index checks happy). */
const at = (bytes: ArrayLike<number>, i: number): number => bytes[i] ?? 0;

export function toBase64(bytes: Uint8Array): string {
  const parts: string[] = [];
  for (let i = 0; i < bytes.length; i += 3) {
    const n = (at(bytes, i) << 16) | (at(bytes, i + 1) << 8) | at(bytes, i + 2);
    parts.push(
      CHARS.charAt((n >> 18) & 63) +
        CHARS.charAt((n >> 12) & 63) +
        (i + 1 < bytes.length ? CHARS.charAt((n >> 6) & 63) : '=') +
        (i + 2 < bytes.length ? CHARS.charAt(n & 63) : '=')
    );
  }
  return parts.join('');
}

export function fromBase64(base64: string): Uint8Array {
  const clean = base64.replace(/[^A-Za-z0-9+/]/g, '');
  const length = Math.floor((clean.length * 3) / 4);
  const out = new Uint8Array(length);
  const sextet = (i: number) => (i < clean.length ? at(LOOKUP, clean.charCodeAt(i)) : 0);
  let o = 0;
  for (let i = 0; i < clean.length; i += 4) {
    const n = (sextet(i) << 18) | (sextet(i + 1) << 12) | (sextet(i + 2) << 6) | sextet(i + 3);
    if (o < length) out[o++] = (n >> 16) & 255;
    if (o < length) out[o++] = (n >> 8) & 255;
    if (o < length) out[o++] = n & 255;
  }
  return out;
}

export function utf8Encode(text: string): Uint8Array {
  const out: number[] = [];
  for (const char of text) {
    const cp = char.codePointAt(0) ?? 0;
    if (cp < 0x80) out.push(cp);
    else if (cp < 0x800) out.push(0xc0 | (cp >> 6), 0x80 | (cp & 63));
    else if (cp < 0x10000) out.push(0xe0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63));
    else
      out.push(
        0xf0 | (cp >> 18),
        0x80 | ((cp >> 12) & 63),
        0x80 | ((cp >> 6) & 63),
        0x80 | (cp & 63)
      );
  }
  return Uint8Array.from(out);
}

export function utf8Decode(bytes: Uint8Array): string {
  let out = '';
  for (let i = 0; i < bytes.length; ) {
    const b = at(bytes, i++);
    const next = () => at(bytes, i++) & 63;
    let cp: number;
    if (b < 0x80) cp = b;
    else if (b >> 5 === 0x06) cp = ((b & 31) << 6) | next();
    else if (b >> 4 === 0x0e) cp = ((b & 15) << 12) | (next() << 6) | next();
    else cp = ((b & 7) << 18) | (next() << 12) | (next() << 6) | next();
    out += String.fromCodePoint(cp);
  }
  return out;
}

/** Strings are UTF-8 encoded. Use a protocol builder (e.g. EscPos) for printer code pages. */
export function toBytes(data: Bytes): Uint8Array {
  if (data instanceof Uint8Array) return data;
  if (Array.isArray(data)) return Uint8Array.from(data);
  return utf8Encode(data);
}

export function concatBytes(...chunks: Uint8Array[]): Uint8Array {
  const out = new Uint8Array(chunks.reduce((n, c) => n + c.length, 0));
  let offset = 0;
  for (const c of chunks) {
    out.set(c, offset);
    offset += c.length;
  }
  return out;
}

export function newId(): string {
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

export const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
