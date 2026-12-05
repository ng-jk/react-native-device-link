import type { EventSubscription } from 'expo-modules-core';

import Native from '../DeviceLinkModule';
import type { Bytes } from '../types';
import { fromBase64, newId, toBase64, toBytes } from '../utils/bytes';

export type UdpBindOptions = {
  /** Local port; 0 (default) picks a free one. */
  port?: number;
  /** Allow sending to broadcast addresses. iOS needs the multicast entitlement. */
  broadcast?: boolean;
  reuseAddress?: boolean;
  /** Join this multicast group (e.g. 239.255.255.250 for SSDP). iOS needs the multicast entitlement. */
  multicastGroup?: string;
};

export type UdpMessage = { data: Uint8Array; host: string; port: number };

export class UdpSocket {
  readonly id = newId();
  /** The local port the socket is bound to. */
  port = 0;
  private listeners = new Set<(message: UdpMessage) => void>();
  private subscription?: EventSubscription;
  private isClosed = false;

  private constructor() {}

  static async bind(options: UdpBindOptions = {}): Promise<UdpSocket> {
    const socket = new UdpSocket();
    socket.subscription = Native.addListener('onUdpMessage', (e) => {
      if (e.id !== socket.id) return;
      const message = { data: fromBase64(e.data), host: e.host, port: e.port };
      socket.listeners.forEach((l) => l(message));
    });
    try {
      socket.port = await Native.udpBind(socket.id, {
        port: options.port ?? 0,
        broadcast: options.broadcast ?? false,
        reuseAddress: options.reuseAddress ?? true,
        multicastGroup: options.multicastGroup ?? null,
      });
    } catch (error) {
      socket.subscription.remove();
      throw error;
    }
    return socket;
  }

  onMessage(listener: (message: UdpMessage) => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  async send(data: Bytes, host: string, port: number): Promise<void> {
    if (this.isClosed) throw new Error('UDP socket is closed');
    await Native.udpSend(this.id, host, port, toBase64(toBytes(data)));
  }

  close(): void {
    if (this.isClosed) return;
    this.isClosed = true;
    this.subscription?.remove();
    this.listeners.clear();
    Native.udpClose(this.id);
  }
}
