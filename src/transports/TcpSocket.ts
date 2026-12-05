import type { EventSubscription } from 'expo-modules-core';

import Native from '../DeviceLinkModule';
import type { Bytes } from '../types';
import { concatBytes, fromBase64, newId, toBase64, toBytes } from '../utils/bytes';

export type TcpConnectOptions = {
  /** Wrap the connection in TLS (e.g. IPPS on 631, HTTPS cameras). */
  tls?: boolean;
  /** Accept self-signed certificates. Most local devices use one. */
  allowSelfSigned?: boolean;
  timeoutMs?: number;
};

export class TcpSocket {
  readonly id = newId();
  private dataListeners = new Set<(data: Uint8Array) => void>();
  private closeListeners = new Set<(error?: Error) => void>();
  private subscriptions: EventSubscription[] = [];
  private isClosed = false;

  private constructor(
    readonly host: string,
    readonly port: number
  ) {}

  static async connect(host: string, port: number, options: TcpConnectOptions = {}): Promise<TcpSocket> {
    const socket = new TcpSocket(host, port);
    // Subscribe before connecting so no early data is lost.
    socket.subscriptions.push(
      Native.addListener('onTcpData', (e) => {
        if (e.id !== socket.id) return;
        const bytes = fromBase64(e.data);
        socket.dataListeners.forEach((l) => l(bytes));
      }),
      Native.addListener('onTcpClose', (e) => {
        if (e.id === socket.id) socket.finish(e.error ? new Error(e.error) : undefined);
      })
    );
    try {
      await Native.tcpConnect(socket.id, host, port, {
        tls: options.tls ?? false,
        allowSelfSigned: options.allowSelfSigned ?? false,
        timeoutMs: options.timeoutMs ?? 10_000,
      });
    } catch (error) {
      socket.finish();
      throw error;
    }
    return socket;
  }

  get closed(): boolean {
    return this.isClosed;
  }

  onData(listener: (data: Uint8Array) => void): () => void {
    this.dataListeners.add(listener);
    return () => this.dataListeners.delete(listener);
  }

  /** Called once when the remote side closes or the connection fails. Not called for close(). */
  onClose(listener: (error?: Error) => void): () => void {
    this.closeListeners.add(listener);
    return () => this.closeListeners.delete(listener);
  }

  async write(data: Bytes): Promise<void> {
    if (this.isClosed) throw new Error('TCP socket is closed');
    await Native.tcpWrite(this.id, toBase64(toBytes(data)));
  }

  /**
   * Collects incoming bytes until `until` returns true (or, without `until`, until the timeout).
   * Call it before write() so the reply is not missed:
   *   const reply = socket.read({ until: (b) => b.includes(0x0a) });
   *   await socket.write(request);
   *   const bytes = await reply;
   */
  read(options: { until?: (buffer: Uint8Array) => boolean; timeoutMs?: number } = {}): Promise<Uint8Array> {
    const { until, timeoutMs = 5_000 } = options;
    return new Promise((resolve, reject) => {
      let buffer: Uint8Array = new Uint8Array(0);
      const done = (error?: Error) => {
        clearTimeout(timer);
        offData();
        offClose();
        if (error) reject(error);
        else resolve(buffer);
      };
      const timer = setTimeout(
        () => (until ? done(new Error('TCP read timed out')) : done()),
        timeoutMs
      );
      const offData = this.onData((chunk) => {
        buffer = concatBytes(buffer, chunk);
        if (until?.(buffer)) done();
      });
      const offClose = this.onClose((error) => (error ? done(error) : done()));
    });
  }

  close(): void {
    if (this.isClosed) return;
    Native.tcpClose(this.id);
    this.isClosed = true;
    this.cleanup();
  }

  private finish(error?: Error) {
    if (this.isClosed) return;
    this.isClosed = true;
    this.closeListeners.forEach((l) => l(error));
    this.cleanup();
  }

  private cleanup() {
    this.subscriptions.forEach((s) => s.remove());
    this.subscriptions = [];
    this.dataListeners.clear();
    this.closeListeners.clear();
  }
}
